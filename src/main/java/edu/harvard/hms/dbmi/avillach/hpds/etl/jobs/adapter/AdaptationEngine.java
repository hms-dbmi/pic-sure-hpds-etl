package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.DataException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.InfrastructureException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AllConceptsManifestReader.ManifestRow;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AllConceptsManifestReader.PartitionSpec;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AllConceptsManifestReader.Plan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The adapter's three streaming passes over a manifest's files, writing to local scratch files:
 * <ol>
 *   <li>the global file, to learn which partitions each patient holds ({@link PatientConsentIndex});</li>
 *   <li>the global file again, routing each row (see below) into the partitions' files;</li>
 *   <li>each partition file, whose rows are checked against the index and appended.</li>
 * </ol>
 * Every file is read by its manifest version id and its MD5 is computed while streaming; a mismatch is a
 * {@link DataException} naming the partition. Nothing is held per row except what the routing needs: the
 * patient index, the id rows of patients in several studies, and counters (a patient count per partition lives in the index).
 *
 * <p><b>Global routing</b> (D1: study-scoped, D2: copy):
 * <ul>
 *   <li>{@code _consents} with text {@code S.cN} and no number: that partition only;</li>
 *   <li>{@code _studies_consents\S\...}: every partition of study S that the patient holds;</li>
 *   <li>{@code _source_subject_id}, {@code _source_sample_id}: an id row of a patient in one study goes to every
 *       partition the patient holds, as read (not de-duplicated, which keeps memory flat). For a patient in several
 *       studies the global file does not say which study an id row belongs to, so:
 *       <ul>
 *         <li>with the generator's identity report ({@code --identity-studies}) the row goes to the partitions of the
 *             studies the report lists for it, and only those; a row the report does not list is rejected
 *             ({@code ID_ROW_NOT_IN_IDENTITY_STUDIES}). The generator writes each such row once, and a repeat is a
 *             duplicate, merged;</li>
 *         <li>without it, {@code --multi-study-ids=copy} copies the row to every partition the patient holds, which is
 *             right only when the ids are patient-level: the older generator wrote a participant's ids once per study,
 *             so each distinct id row must occur exactly k times for a patient in k studies. Fewer means the ids are
 *             study-specific and the run stops ({@code ID_ROWS_NOT_PATIENT_LEVEL}); more are duplicates, merged.</li>
 *       </ul></li>
 *   <li>any other path: rejected {@code UNKNOWN_GLOBAL_PATH}; a patient with no consent in scope: dropped, counted.</li>
 * </ul>
 *
 * <p><b>Global mode</b> ({@code --global-mode}) decides where an accepted global row is written. {@code split}: to the study
 * partitions it is routed to (above). {@code global}: once, to the partition {@code global}, and not to any study partition.
 * {@code both}: to both. A row is accepted for the partition {@code global} exactly when the routing above would write it
 * to at least one study partition (a row of a patient with no consent in scope, of a study left out, or rejected, is in
 * neither); an id row of a patient in several studies is written there once. The study partitions then hold their own
 * data rows only in {@code global} mode. Rows written count once per file, so a row routed to n study partitions and the
 * global partition is n+1 written and n copies.
 *
 * <p><b>Stopgap drops</b> (both default to reject): {@code --foreign-study-rows=drop} counts a partition row under another
 * study's tree as dropped instead of rejected, and {@code --unmatched-consent-rows=drop} does the same for a global
 * {@code _consents} row naming no manifest partition. Neither ever writes the row; both only change how it is accounted
 * for, so they exist to let a run publish while the generator (which selects rows by participant, not by study) is fixed.
 */
final class AdaptationEngine {

    private static final Logger log = LoggerFactory.getLogger(AdaptationEngine.class);

    static final String DATA_ROW_WITHOUT_CONSENT = "DATA_ROW_WITHOUT_CONSENT";
    static final String STUDY_PARTITION_MISMATCH = "STUDY_PARTITION_MISMATCH";
    static final String CONSENT_NOT_IN_MANIFEST = "CONSENT_NOT_IN_MANIFEST";
    static final String UNKNOWN_GLOBAL_PATH = "UNKNOWN_GLOBAL_PATH";
    static final String ID_ROWS_NOT_PATIENT_LEVEL = "ID_ROWS_NOT_PATIENT_LEVEL";
    static final String MD5_MISMATCH = "MD5_MISMATCH";
    static final String MULTI_STUDY_PATIENTS = "MULTI_STUDY_PATIENTS";
    static final String ID_ROW_NOT_IN_IDENTITY_STUDIES = "ID_ROW_NOT_IN_IDENTITY_STUDIES";
    static final String IDENTITY_STUDIES_FORMAT = "IDENTITY_STUDIES_FORMAT";
    static final String IDENTITY_STUDIES_HEADER = "concept,hpds_id,value,study_count,study_ids";
    static final String GLOBAL = "global";

    /** Lines kept per rejects file; the counts are always complete. */
    static final long REJECT_LINES_CAP = 100_000;
    private static final int MAX_OPEN_FILES = 64;
    private static final int EXAMPLES = 10;

    private enum Kind { CONSENTS, STUDIES_CONSENTS, IDS, NON_CANONICAL, UNKNOWN }

    private interface Handler {
        void handle(CsvRecordReader.Record rec, boolean first) throws IOException;
    }

    private final VersionedObjectSource source;
    private final Plan plan;
    private final AdapterOptions options;
    private final String manifestUri;
    private final PartitionWriter out;
    private final PartitionWriter rejects;
    private final int inScope;

    final PatientConsentIndex index;
    final Tally global = new Tally(GLOBAL);
    final Tally[] parts;
    final long[] globalRows;
    final Map<String, String> md5Seen = new TreeMap<>();
    final List<String> warnings = new ArrayList<>();
    /** The first message per file and reject code, for the report (never a patient's values). */
    final Map<String, String> rejectExamples = new TreeMap<>();
    long timestampsConverted;
    long timestampsBlanked;
    long idRowsBuffered;
    long rejectLinesDropped;
    /** The identity report's version, set by the job before {@link #run()} when {@code --identity-studies} is given. */
    String identityStudiesVersionId;
    /** Computed while the report is read. */
    String identityStudiesMd5;
    long identityRowsRead;
    long identityRowsKept;
    /** Id rows of multi-study patients that were copied to every partition because there is no identity report. */
    long idRowsCopiedWithoutReport;
    /** Rows written to the partition {@code global}, and the patients that have a row in it. */
    long globalPartitionRows;
    private final BitSet globalPartitionPatients = new BitSet();

    private final AdapterRowCheck check = new AdapterRowCheck();
    private final Map<Integer, LinkedHashMap<String, IdRow>> multiStudyIds = new LinkedHashMap<>();
    /** Study set of each source-id row of a multi-study patient, by {@code concept, patient, value}; report given only. */
    private final Map<String, int[]> identityStudies = new HashMap<>();
    private final Map<String, int[]> studySets = new HashMap<>();

    /** A distinct id row of a multi-study patient: how often it was read, and the studies it is for (null: not known). */
    private static final class IdRow {
        int count;
        final int[] studies;

        IdRow(int[] studies) {
            this.studies = studies;
        }
    }

    AdaptationEngine(VersionedObjectSource source, Plan plan, AdapterOptions options, String manifestUri, Path partitionsDir,
                     Path rejectsDir) throws IOException {
        this.source = source;
        this.plan = plan;
        this.options = options;
        this.manifestUri = manifestUri;
        this.out = new PartitionWriter(partitionsDir, "-allConcepts.csv", MAX_OPEN_FILES);
        this.rejects = new PartitionWriter(rejectsDir, ".csv", 8);
        this.index = new PatientConsentIndex(plan.studyOfPartition());
        int n = plan.partitions.size();
        this.inScope = n;
        this.parts = new Tally[n];
        this.globalRows = new long[n];
        for (PartitionSpec p : plan.partitions) {
            parts[p.index()] = new Tally(p.name());
        }
    }

    /** Runs the three passes. Throws {@link DataException} on a file that is not what the manifest says. */
    void run() throws IOException {
        log.info("Pass 1/3: reading the consents of {}", plan.global.partition());
        scan(GLOBAL, plan.global, this::indexConsents);
        log.info("{} patient(s) hold a consent in scope; {} hold consents of several studies", index.patients(),
                index.multiStudyPatients());
        if (options.refuseMultiStudy() && index.multiStudyPatients() > 0) {
            throw new DataException(MULTI_STUDY_PATIENTS + ": " + index.multiStudyPatients() + " patient(s) hold consents of more than "
                    + "one study and --multi-study-ids=refuse");
        }
        if (identityStudiesUsed()) {
            log.info("Reading the identity report {}", options.identityStudies());
            readIdentityStudies();
        }
        log.info("Pass 2/3: routing the global rows");
        scan(GLOBAL, plan.global, this::routeGlobal);
        flushMultiStudyIds();
        for (PartitionSpec p : plan.partitions) {
            log.info("Pass 3/3: {} ({} of {})", p.name(), p.index() + 1, plan.partitions.size());
            scan(p.name(), p.row(), (rec, first) -> partitionRow(p, rec, first));
        }
        out.flush();
        rejects.flush();
    }

    // ------------------------------------------------------------------------------------------------ reading

    private void scan(String what, ManifestRow row, Handler handler) throws IOException {
        scan(what, AllConceptsManifestReader.resolve(manifestUri, row.s3Uri()), row.versionId(), row.md5(), handler);
    }

    /** Reads {@code versionId} of {@code uri}; when {@code expectedMd5} is not null the file must have it. */
    private void scan(String what, String uri, String versionId, String expectedMd5, Handler handler) throws IOException {
        MessageDigest md5;
        try {
            md5 = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
        try (InputStream raw = source.open(uri, versionId);
             DigestInputStream in = new DigestInputStream(raw, md5);
             CsvRecordReader reader = new CsvRecordReader(in)) {
            boolean first = true;
            while (true) {
                CsvRecordReader.Record rec;
                try {
                    rec = reader.next();
                } catch (CharacterCodingException e) {
                    throw new DataException("INVALID_UTF8: " + what + " (" + uri + ") is not valid UTF-8");
                } catch (IOException e) {
                    // the read itself failed (a dropped S3 connection): a read failure naming the object, not a scratch-disk one
                    throw new InfrastructureException("READ_FAILED: " + what + " (" + uri + ", version " + versionId
                            + ") could not be read to the end: " + e.getMessage(), e);
                }
                if (rec == null) {
                    break;
                }
                handler.handle(rec, first);
                first = false;
            }
        } catch (SdkException e) {
            throw new InfrastructureException("READ_FAILED: " + what + " (" + uri + ", version " + versionId + "): " + e.getMessage(), e);
        }
        String actual = HexFormat.of().formatHex(md5.digest());
        md5Seen.put(what, actual);
        if (expectedMd5 != null && !actual.equalsIgnoreCase(expectedMd5)) {
            throw new DataException(MD5_MISMATCH + ": " + what + " (" + uri + ", version " + versionId + ") has md5 " + actual
                    + " but the manifest says " + expectedMd5.toLowerCase());
        }
    }

    // ------------------------------------------------------------------------------------------------ pass 1

    private void indexConsents(CsvRecordReader.Record rec, boolean first) {
        if (rec.blank() || rec.malformed() || (first && AdapterRowCheck.isHeader(rec.fields()))) {
            return;
        }
        if (!check.run(rec.fields(), rec.embeddedLineBreak()) || kind() != Kind.CONSENTS || !check.nval().isEmpty()) {
            return;
        }
        Integer partition = plan.partitionIndex.get(check.tval());
        if (partition != null) {
            index.grant(check.patient(), partition);
        }
    }

    private Kind kind() {
        String[] s = check.segments();
        String head = s[0];
        if (s.length == 1) {
            switch (head) {
                case "_consents":
                    return Kind.CONSENTS;
                case "_source_subject_id":
                case "_source_sample_id":
                    return Kind.IDS;
                default:
                    break;
            }
        } else if (head.equals("_studies_consents")) {
            return Kind.STUDIES_CONSENTS;
        }
        String lower = head.toLowerCase(java.util.Locale.ROOT);
        if (lower.equals("_consents") || lower.equals("_source_subject_id") || lower.equals("_source_sample_id")
                || lower.equals("_studies_consents")) {
            return Kind.NON_CANONICAL;
        }
        return Kind.UNKNOWN;
    }

    // ------------------------------------------------------------------------------------------------ pass 2

    private void routeGlobal(CsvRecordReader.Record rec, boolean first) throws IOException {
        global.input++;
        if (rec.blank()) {
            global.blankLines++;
            return;
        }
        if (first && !rec.malformed() && AdapterRowCheck.isHeader(rec.fields())) {
            global.headers++;
            return;
        }
        if (!accepts(rec)) {
            reject(GLOBAL, global, rec, check.code(), check.message());
            return;
        }
        int patient = check.patient();
        switch (kind()) {
            case CONSENTS -> {
                if (!check.nval().isEmpty()) {
                    reject(GLOBAL, global, rec, AdapterRowCheck.NUMERIC_NVAL, "a _consents row with a numeric value grants nothing");
                    return;
                }
                Integer partition = plan.partitionIndex.get(check.tval());
                if (partition != null && partition < inScope) {
                    deliver(patient, check.outputLine(), new int[]{partition});
                } else if (partition != null) {
                    global.excludedStudy++;
                } else if (options.dropUnmatchedConsentRows()) {
                    global.dropUnmatchedConsent(check.tval());
                } else {
                    reject(GLOBAL, global, rec, CONSENT_NOT_IN_MANIFEST, "the consent '" + abbreviate(check.tval())
                            + "' is not a partition of the manifest");
                }
            }
            case STUDIES_CONSENTS -> {
                String study = check.segments()[1];
                Integer studyIdx = plan.studyIndex.get(study);
                if (studyIdx == null) {
                    reject(GLOBAL, global, rec, CONSENT_NOT_IN_MANIFEST, "the study '" + abbreviate(study)
                            + "' has no partition in the manifest");
                } else if (studyIdx >= plan.studiesInScope) {
                    global.excludedStudy++;
                } else if (index.partitionsOf(patient) == null) {
                    global.noConsent++;
                } else {
                    int[] targets = index.partitionsOfStudy(patient, studyIdx);
                    if (targets.length == 0) {
                        global.studyNotHeld++;
                    } else {
                        deliver(patient, check.outputLine(), targets);
                    }
                }
            }
            case IDS -> routeIdRow(rec, patient);
            case NON_CANONICAL -> reject(GLOBAL, global, rec, AdapterRowCheck.NON_CANONICAL_PATH,
                    "a reserved global path written other than exactly (case matters)");
            default -> reject(GLOBAL, global, rec, UNKNOWN_GLOBAL_PATH, "not a global path the adapter knows: '"
                    + abbreviate(check.path()) + "'");
        }
    }

    private void routeIdRow(CsvRecordReader.Record rec, int patient) throws IOException {
        int[] all = index.partitionsOf(patient);
        int[] held = inScope(all);
        if (all == null) {
            global.noConsent++;
        } else if (held.length == 0) {
            global.excludedStudy++; // the patient's consents are all in studies --studies left out
        } else if (index.studyCount(patient) == 1) {
            deliver(patient, check.outputLine(), held);
        } else {
            int[] studies = null;
            if (identityStudiesUsed()) {
                studies = identityStudies.get(identityKey(check.segments()[0], patient, check.tval()));
                if (studies == null) {
                    reject(GLOBAL, global, rec, ID_ROW_NOT_IN_IDENTITY_STUDIES, "the identity report does not list this id row of a "
                            + "patient in several studies, so its study is not known");
                    return;
                }
            }
            noteTimestamp();
            int[] rowStudies = studies;
            IdRow row = multiStudyIds.computeIfAbsent(patient, p -> new LinkedHashMap<>())
                    .computeIfAbsent(check.outputLine(), l -> new IdRow(rowStudies));
            row.count++;
            idRowsBuffered++;
        }
    }

    /** Writes one global row as the global mode says (see {@link #write}). */
    private void deliver(int patient, String line, int[] targets) throws IOException {
        noteTimestamp();
        write(patient, line, targets);
    }

    /**
     * Writes {@code line}, a global row of {@code patient}, as the global mode says: once to each of {@code targets} (the study
     * partitions it is routed to, at least one) and/or once to the partition {@code global}.
     */
    private void write(int patient, String line, int[] targets) throws IOException {
        int writes = 0;
        if (options.globalMode().toStudyPartitions()) {
            for (int t : targets) {
                out.write(plan.partitions.get(t).name(), line);
                globalRows[t]++;
            }
            writes += targets.length;
        }
        if (options.globalMode().toGlobalPartition()) {
            out.write(GLOBAL, line);
            globalPartitionRows++;
            globalPartitionPatients.set(patient);
            writes++;
        }
        global.written += writes;
        global.copies += writes - 1;
    }

    /**
     * After the whole global file: each multi-study patient's distinct id rows are written once to the partitions they
     * apply to. With the identity report those are the partitions of the studies it lists for the row; without it every
     * partition the patient holds, which is only right when the row occurred once per study (else the run stops).
     */
    private void flushMultiStudyIds() throws IOException {
        boolean byStudy = identityStudiesUsed();
        if (!byStudy && options.globalMode().toStudyPartitions()) {
            checkPatientLevel();
        }
        for (Map.Entry<Integer, LinkedHashMap<String, IdRow>> patientRows : multiStudyIds.entrySet()) {
            int patient = patientRows.getKey();
            int[] held = inScope(index.partitionsOf(patient));
            int k = index.studyCount(patient);
            for (Map.Entry<String, IdRow> e : patientRows.getValue().entrySet()) {
                IdRow row = e.getValue();
                int[] targets = byStudy ? partitionsOfStudies(held, row.studies) : held;
                if (targets.length == 0) {
                    boolean leftOut = false;
                    for (int s : row.studies) {
                        leftOut |= s >= plan.studiesInScope;
                    }
                    if (leftOut) {
                        global.excludedStudy += row.count;
                    } else {
                        global.studyNotHeld += row.count;
                    }
                    continue;
                }
                write(patient, e.getKey(), targets);
                if (byStudy) {
                    global.duplicates += row.count - 1;
                } else {
                    if (options.globalMode().toStudyPartitions()) {
                        idRowsCopiedWithoutReport++;
                    }
                    int extra = Math.max(0, row.count - k);
                    global.duplicates += extra;
                    global.merged += row.count - 1 - extra;
                }
            }
        }
        multiStudyIds.clear();
    }

    /** Without the identity report: every id row of a patient in k studies must have been read k times, else it is study-specific. */
    private void checkPatientLevel() {
        List<String> examples = new ArrayList<>();
        long violations = 0;
        for (Map.Entry<Integer, LinkedHashMap<String, IdRow>> e : multiStudyIds.entrySet()) {
            int k = index.studyCount(e.getKey());
            for (Map.Entry<String, IdRow> row : e.getValue().entrySet()) {
                if (row.getValue().count < k) {
                    violations++;
                    if (examples.size() < EXAMPLES) {
                        examples.add("patient " + e.getKey() + " is in " + k + " studies but an id row under "
                                + rowPath(row.getKey()) + " occurs " + row.getValue().count + " time(s)");
                    }
                }
            }
        }
        if (violations > 0) {
            throw new DataException(ID_ROWS_NOT_PATIENT_LEVEL + ": " + violations + " source-id row(s) of patients in several studies "
                    + "do not occur once per study, so the ids are study-specific and copying them to every partition would "
                    + "attribute them to the wrong study. Give --identity-studies (the generator's "
                    + "global_allconcepts_identity_studies.csv) to route each row to its own studies. First: " + examples);
        }
    }

    /** The partitions among {@code held} that belong to one of {@code studies} (study indexes). */
    private int[] partitionsOfStudies(int[] held, int[] studies) {
        int n = 0;
        int[] out = new int[held.length];
        for (int p : held) {
            int study = plan.partitions.get(p).studyIndex();
            for (int s : studies) {
                if (s == study) {
                    out[n++] = p;
                    break;
                }
            }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    // ------------------------------------------------------------------------------------------------ identity report

    /**
     * Reads {@code --identity-studies}: {@code concept,hpds_id,value,study_count,study_ids} (study ids joined with
     * {@code ;}, no study listed twice), the generator's record of which studies each source-id row applies to. Only the
     * rows of patients in several studies are kept: a patient in one study needs no lookup. A report that is not in this
     * form is a {@link DataException}; the routing of every multi-study id row depends on it.
     */
    private void readIdentityStudies() throws IOException {
        scan("identity-studies", options.identityStudies(), identityStudiesVersionId, null, (rec, first) -> {
            if (rec.blank()) {
                return;
            }
            if (first) {
                if (rec.malformed() || !String.join(",", rec.fields()).equals(IDENTITY_STUDIES_HEADER)) {
                    throw new DataException(IDENTITY_STUDIES_FORMAT + ": the header must be " + IDENTITY_STUDIES_HEADER);
                }
                return;
            }
            if (rec.malformed() || rec.fields().size() != 5) {
                throw identityFormat(rec, "not a row of 5 fields");
            }
            List<String> f = rec.fields();
            String concept = f.get(0);
            if (concept.length() < 3 || !(concept.charAt(0) == 'µ' || concept.charAt(0) == '\\')
                    || concept.charAt(concept.length() - 1) != concept.charAt(0)) {
                throw identityFormat(rec, "the concept is not a wrapped path");
            }
            int patient;
            int count;
            try {
                patient = Integer.parseInt(f.get(1));
                count = Integer.parseInt(f.get(3));
            } catch (NumberFormatException e) {
                throw identityFormat(rec, "hpds_id and study_count must be whole numbers");
            }
            String[] ids = f.get(4).split(";", -1);
            if (count < 1 || ids.length != count || f.get(4).isEmpty()) {
                throw identityFormat(rec, "study_count does not match the studies listed in study_ids");
            }
            identityRowsRead++;
            if (index.studyCount(patient) < 2) {
                return;
            }
            int[] studies = studySets.computeIfAbsent(f.get(4), k -> {
                int[] idx = new int[ids.length];
                int n = 0;
                for (String id : ids) {
                    Integer s = plan.studyIndex.get(id);
                    if (s != null) {
                        idx[n++] = s;
                    }
                }
                return java.util.Arrays.copyOf(idx, n);
            });
            if (identityStudies.putIfAbsent(identityKey(concept.substring(1, concept.length() - 1), patient, f.get(2)), studies) == null) {
                identityRowsKept++;
            }
        });
        identityStudiesMd5 = md5Seen.get("identity-studies");
    }

    private static DataException identityFormat(CsvRecordReader.Record rec, String why) {
        return new DataException(IDENTITY_STUDIES_FORMAT + ": record " + rec.number() + " of the identity report is " + why);
    }

    private static String identityKey(String concept, int patient, String value) {
        return concept + '\u0001' + patient + '\u0001' + value;
    }

    /** The in-scope partitions among {@code held} (the patient index also holds the left-out ones). */
    private int[] inScope(int[] held) {
        if (held == null) {
            return new int[0];
        }
        int n = 0;
        for (int p : held) {
            if (p < inScope) {
                n++;
            }
        }
        int[] out = new int[n];
        int k = 0;
        for (int p : held) {
            if (p < inScope) {
                out[k++] = p;
            }
        }
        return out;
    }

    private static String rowPath(String line) {
        int a = line.indexOf("\",\"");
        int b = a < 0 ? -1 : line.indexOf("\",\"", a + 3);
        return a < 0 || b < 0 ? "?" : abbreviate(line.substring(a + 3, b));
    }

    // ------------------------------------------------------------------------------------------------ pass 3

    private void partitionRow(PartitionSpec p, CsvRecordReader.Record rec, boolean first) throws IOException {
        Tally t = parts[p.index()];
        t.input++;
        if (rec.blank()) {
            t.blankLines++;
            return;
        }
        if (first && !rec.malformed() && AdapterRowCheck.isHeader(rec.fields())) {
            t.headers++;
            return;
        }
        if (!accepts(rec)) {
            reject(p.name(), t, rec, check.code(), check.message());
            return;
        }
        if (!check.segments()[0].equals(p.study())) {
            if (options.dropForeignStudyRows()) {
                t.dropForeign(check.segments()[0]); // never written: it would show another study's data under this one
                return;
            }
            reject(p.name(), t, rec, STUDY_PARTITION_MISMATCH, "the first node '" + abbreviate(check.segments()[0])
                    + "' is not the study " + p.study());
            return;
        }
        if (!index.holds(check.patient(), p.index())) {
            reject(p.name(), t, rec, DATA_ROW_WITHOUT_CONSENT, "the patient has no _consents row for " + p.name());
            return;
        }
        noteTimestamp();
        out.write(p.name(), check.outputLine());
        t.written++;
    }

    // ------------------------------------------------------------------------------------------------ shared

    /** Runs the row check; false for a record that is not one CSV record or fails a check (see {@code check.code()}). */
    private boolean accepts(CsvRecordReader.Record rec) {
        if (rec.malformed()) {
            return check.runMalformed();
        }
        return check.run(rec.fields(), rec.embeddedLineBreak());
    }

    private void noteTimestamp() {
        if (check.timestampConverted()) {
            timestampsConverted++;
        }
        if (check.timestampBlanked()) {
            timestampsBlanked++;
        }
    }

    private void reject(String file, Tally tally, CsvRecordReader.Record rec, String code, String message) throws IOException {
        tally.reject(code);
        rejectExamples.putIfAbsent(file + " " + code, "record " + rec.number() + ": " + message);
        if (rejects.lines(file) >= REJECT_LINES_CAP) {
            rejectLinesDropped++;
            return;
        }
        String raw = rec.raw().replace("\"", "\"\"");
        rejects.write(file, "\"" + code + "\"," + rec.number() + ",\"" + raw + "\"");
    }

    static String abbreviate(String s) {
        return s.length() <= 60 ? s : s.substring(0, 57) + "...";
    }

    // ------------------------------------------------------------------------------------------------ results

    /** Closes the scratch files so they can be read or copied; failures are ignored (a failed run's report is best effort). */
    void flushQuietly() {
        try {
            out.flush();
            rejects.flush();
        } catch (IOException e) {
            log.warn("Could not flush the scratch files: {}", e.getMessage());
        }
    }

    long linesWritten(String partition) {
        return out.lines(partition);
    }

    long rejectLines(String file) {
        return rejects.lines(file);
    }

    Path partitionFile(String partition) {
        return out.file(partition);
    }

    Path rejectsFile(String file) {
        return rejects.file(file);
    }

    Plan plan() {
        return plan;
    }

    /** The patients of the partition: those granted it by a valid {@code _consents} row (see {@link PatientConsentIndex}). */
    long patientsOf(PartitionSpec p) {
        return index.patientsOf(p.index());
    }

    /** Distinct patients that have a row in the partition {@code global}. */
    long patientsOfGlobalPartition() {
        return globalPartitionPatients.cardinality();
    }

    /** Rows written to the partition's file: its own rows plus the global rows delivered to it. */
    long rowsWritten(PartitionSpec p) {
        return parts[p.index()].written + globalRows[p.index()];
    }

    long totalInput() {
        long n = global.input;
        for (Tally t : parts) {
            n += t.input;
        }
        return n;
    }

    long totalWritten() {
        long n = global.written;
        for (Tally t : parts) {
            n += t.written;
        }
        return n;
    }

    long totalRejected() {
        long n = global.rejected;
        for (Tally t : parts) {
            n += t.rejected;
        }
        return n;
    }

    long totalDropped() {
        long n = global.dropped();
        for (Tally t : parts) {
            n += t.dropped();
        }
        return n;
    }

    long totalForeignStudy() {
        long n = 0;
        for (Tally t : parts) {
            n += t.foreignStudy;
        }
        return n;
    }

    AdapterOptions.GlobalMode globalMode() {
        return options.globalMode();
    }

    /** True when {@code --identity-studies} was given. */
    boolean identityStudiesGiven() {
        return options.identityStudies() != null;
    }

    /**
     * True when the identity report is read and routes the id rows. In {@code global} mode no id row is copied to a study
     * partition, so the report has no use and is not read.
     */
    boolean identityStudiesUsed() {
        return identityStudiesGiven() && options.globalMode().toStudyPartitions();
    }

    String identityStudiesUri() {
        return options.identityStudies();
    }

    /**
     * Set when the id rows of patients in several studies were copied to every partition the patient holds because no
     * identity report was given; null otherwise.
     */
    String identityNote() {
        if (identityStudiesUsed() || idRowsCopiedWithoutReport == 0) {
            return null;
        }
        return idRowsCopiedWithoutReport + " source-id row(s) of patients in several studies were copied to every partition the patient "
                + "holds, because no --identity-studies report was given; each is in the partitions of studies it may not belong to "
                + "unless the ids are patient-level";
    }

    long totalCopies() {
        return global.copies;
    }

    boolean balanced() {
        boolean ok = global.balanced();
        for (Tally t : parts) {
            ok &= t.balanced();
        }
        return ok && totalInput() + totalCopies() == totalWritten() + totalRejected() + totalDropped();
    }
}

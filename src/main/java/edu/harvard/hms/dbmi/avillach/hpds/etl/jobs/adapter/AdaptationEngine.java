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
 *   <li>the global file again, deciding for each row (see below) whether it is kept, and writing it to the global partition;</li>
 *   <li>each partition file, whose rows are checked against the index and appended.</li>
 * </ol>
 * Every file is read by its manifest version id and its MD5 is computed while streaming; a mismatch is a
 * {@link DataException} naming the partition. Nothing is held per row except what the routing needs: the
 * patient index, the id rows of patients in several studies, and counters (a patient count per partition lives in the index).
 *
 * <p><b>Global rows</b> (D1: study-scoped; a kept row is written once, to the global partition):
 * <ul>
 *   <li>{@code _consents} with text {@code S.cN} and no number: kept when {@code S.cN} is an in-scope partition of the manifest;</li>
 *   <li>{@code _studies_consents\S\...}: kept when the patient holds a partition of study S;</li>
 *   <li>{@code _studies_consents} alone (the root row): kept when the patient holds a partition in scope; a patient with no
 *       consent is dropped (counted), one whose consents are all in studies {@code --studies} left out is dropped too;</li>
 *   <li>{@code _source_subject_id}, {@code _source_sample_id}: with the generator's identity report
 *       ({@code --identity-studies}) the report is authoritative for every id row, of a patient in one study as of one in
 *       several: the row is kept when the patient holds a partition of one of the studies the report lists for it. A listed row
 *       whose studies are none the patient holds a partition of is dropped (counted: study not held, or left out by
 *       {@code --studies}); a row the report does not list is rejected ({@code ID_ROW_NOT_IN_IDENTITY_STUDIES}). The index
 *       holds only the consents that are partitions of the manifest, so it cannot say which study an id row belongs to even
 *       for a patient it sees in one study. The generator lists every id row it writes (those of one study too), and writes
 *       each once; a repeat for a patient in several studies is a duplicate, merged. Without the report an id row of a
 *       patient in one study is kept as read (not de-duplicated, which keeps memory flat), and for a patient in several
 *       studies {@code --multi-study-ids=copy} keeps each distinct row once. That is right only when the ids are patient-level: the older generator wrote a participant's ids once
 *       per study, so each distinct id row must occur exactly k times for a patient in k studies. Fewer means the ids are
 *       study-specific and the run stops ({@code ID_ROWS_NOT_PATIENT_LEVEL}); more are duplicates, merged.</li>
 *   <li>any other path: rejected {@code UNKNOWN_GLOBAL_PATH}; a patient with no consent in scope: dropped, counted.</li>
 * </ul>
 *
 * <p><b>Global layout</b>: an accepted global row is written once, to the global partition (named as the manifest names it,
 * {@code global} or {@code _global}), and to no study partition; the study partitions hold their own data rows only. The
 * routing above decides whether a row is written at all: a row is in the global partition exactly when it is routed to at
 * least one study partition (a row of a patient with no consent in scope, of a study left out, dropped or rejected, is
 * not), so an id row of a patient in several studies is written there once.
 *
 * <p><b>Stopgap drops</b> (both default to reject): {@code --foreign-study-rows=drop} counts a partition row under another
 * study's tree as dropped instead of rejected, and {@code --unmatched-consent-rows=drop} does the same for a global
 * {@code _consents} row naming no manifest partition. Neither ever writes the row; both only change how it is accounted
 * for, so they exist to let a run publish while the generator (which selects rows by participant, not by study) is fixed.
 *
 * <p><b>Shared roots</b>: {@code --shared-roots} names first nodes that are not studies (a tree shared by all of them). A partition
 * row under one passes the study check and is written like an own row: the patient must hold the partition's consent, and only
 * the partition's data path is affected, never the global file.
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
    static final String IDENTITY_STUDIES_CONFLICT = "IDENTITY_STUDIES_CONFLICT";
    static final String IDENTITY_STUDIES_HEADER = "concept,hpds_id,value,study_count,study_ids";

    /** Lines kept per rejects file; the counts are always complete. */
    static final long REJECT_LINES_CAP = 100_000;
    private static final int MAX_OPEN_FILES = 64;
    private static final int EXAMPLES = 10;

    private enum Kind { CONSENTS, STUDIES_CONSENTS, STUDIES_CONSENTS_ROOT, IDS, NON_CANONICAL, UNKNOWN }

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
    final Tally global;
    /** The global partition's name as the manifest gives it: the name of its output file and of its rejects. */
    private final String globalName;
    final Tally[] parts;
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
    /** Distinct id rows of multi-study patients that were kept, once, in the global partition because there is no identity report. */
    long idRowsCopiedWithoutReport;
    /** Every id row written to the global partition without an identity report, those of single-study patients included. */
    long idRowsWrittenWithoutReport;
    /** Root {@code _studies_consents} rows written to the global partition. */
    long studiesConsentsRootRows;
    /** Rows written to the global partition (named {@link #globalName()}). */
    long globalPartitionRows;

    private final AdapterRowCheck check = new AdapterRowCheck();
    private final Map<Integer, LinkedHashMap<String, IdRow>> multiStudyIds = new LinkedHashMap<>();
    /**
     * Study set of each source-id row of a patient that holds a partition in scope, by {@code concept, patient, value}; report
     * given only. The report is the only structure held for the single-study patients' id rows: the rows are not.
     */
    private Map<String, StudySet> identityStudies = new HashMap<>();
    private Map<String, StudySet> studySets = new HashMap<>();

    /** The studies of a report row: as sorted and joined (to compare two rows) and as manifest study indexes (to route). */
    private record StudySet(String canonical, int[] indexes) {
    }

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
        this.globalName = plan.global.partition();
        this.global = new Tally(globalName);
        this.parts = new Tally[n];
        for (PartitionSpec p : plan.partitions) {
            parts[p.index()] = new Tally(p.name());
        }
    }

    /** Runs the three passes. Throws {@link DataException} on a file that is not what the manifest says. */
    void run() throws IOException {
        log.info("Pass 1/3: reading the consents of {}", plan.global.partition());
        scan(globalName, plan.global, this::indexConsents);
        log.info("{} patient(s) hold a consent in scope; {} hold consents of several studies", index.patients(),
                index.multiStudyPatients());
        if (options.refuseMultiStudy() && index.multiStudyPatients() > 0) {
            throw new DataException(MULTI_STUDY_PATIENTS + ": " + index.multiStudyPatients() + " patient(s) hold consents of more than "
                    + "one study and --multi-study-ids=refuse");
        }
        if (identityStudiesGiven()) {
            log.info("Reading the identity report {}", options.identityStudies());
            readIdentityStudies();
        }
        log.info("Pass 2/3: routing the global rows");
        scan(globalName, plan.global, this::routeGlobal);
        flushMultiStudyIds();
        identityStudies = new HashMap<>(); // the report can be gigabytes; nothing reads it after the global file
        studySets = new HashMap<>();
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
                case "_studies_consents":
                    return Kind.STUDIES_CONSENTS_ROOT;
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
            reject(globalName, global, rec, check.code(), check.message());
            return;
        }
        int patient = check.patient();
        switch (kind()) {
            case CONSENTS -> {
                if (!check.nval().isEmpty()) {
                    reject(globalName, global, rec, AdapterRowCheck.NUMERIC_NVAL, "a _consents row with a numeric value grants nothing");
                    return;
                }
                Integer partition = plan.partitionIndex.get(check.tval());
                if (partition != null && partition < inScope) {
                    deliver();
                } else if (partition != null) {
                    global.excludedStudy++;
                } else if (options.dropUnmatchedConsentRows()) {
                    global.dropUnmatchedConsent(check.tval());
                } else {
                    reject(globalName, global, rec, CONSENT_NOT_IN_MANIFEST, "the consent '" + abbreviate(check.tval())
                            + "' is not a partition of the manifest");
                }
            }
            case STUDIES_CONSENTS -> {
                String study = check.segments()[1];
                Integer studyIdx = plan.studyIndex.get(study);
                if (studyIdx == null) {
                    reject(globalName, global, rec, CONSENT_NOT_IN_MANIFEST, "the study '" + abbreviate(study)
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
                        deliver();
                    }
                }
            }
            case STUDIES_CONSENTS_ROOT -> {
                int[] all = index.partitionsOf(patient);
                if (all == null) {
                    global.noConsent++;
                } else if (inScope(all).length == 0) {
                    global.excludedStudy++; // the patient's consents are all in studies --studies left out
                } else {
                    deliver();
                    studiesConsentsRootRows++;
                }
            }
            case IDS -> routeIdRow(rec, patient);
            case NON_CANONICAL -> reject(globalName, global, rec, AdapterRowCheck.NON_CANONICAL_PATH,
                    "a reserved global path written other than exactly (case matters)");
            default -> reject(globalName, global, rec, UNKNOWN_GLOBAL_PATH, "not a global path the adapter knows: '"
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
        } else if (!identityStudiesGiven()) {
            if (index.studyCount(patient) == 1) {
                deliver();
                idRowsWrittenWithoutReport++;
            } else {
                buffer(patient, null);
            }
        } else {
            // the report names the studies of every id row, so it decides for every patient: the partitions the index holds
            // for a patient are only the consents that are partitions of the manifest, which does not say which studies
            // the patient's id rows belong to
            StudySet studies = identityStudies.get(identityKey(check.segments()[0], patient, check.tval()));
            if (studies == null) {
                reject(globalName, global, rec, ID_ROW_NOT_IN_IDENTITY_STUDIES, "the identity report does not list this id row, so its "
                        + "study is not known");
            } else if (index.studyCount(patient) == 1) {
                int[] targets = partitionsOfStudies(held, studies.indexes());
                if (targets.length == 0) {
                    notRouted(studies.indexes(), 1);
                } else {
                    deliver();
                }
            } else {
                buffer(patient, studies.indexes());
            }
        }
    }

    /** Holds an id row of a patient in several studies until the whole file is read, to merge repeats. */
    private void buffer(int patient, int[] studies) {
        noteTimestamp();
        IdRow row = multiStudyIds.computeIfAbsent(patient, p -> new LinkedHashMap<>())
                .computeIfAbsent(check.outputLine(), l -> new IdRow(studies));
        row.count++;
        idRowsBuffered++;
    }

    /** Counts {@code n} id rows whose studies ({@code studies}) include no partition the patient holds in scope. */
    private void notRouted(int[] studies, long n) {
        boolean leftOut = false;
        for (int s : studies) {
            leftOut |= s >= plan.studiesInScope;
        }
        if (leftOut) {
            global.excludedStudy += n;
        } else {
            global.studyNotHeld += n;
        }
    }

    /** Writes the current global row to the global partition. */
    private void deliver() throws IOException {
        noteTimestamp();
        write(check.outputLine());
    }

    /** Writes {@code line}, a global row, once to the global partition. */
    private void write(String line) throws IOException {
        out.write(globalName, line);
        globalPartitionRows++;
        global.written++;
    }

    /**
     * After the whole global file: each multi-study patient's distinct id rows are written once to the global partition. With
     * the identity report a row is kept only when the patient holds a partition of one of the studies it lists for the row;
     * without it every row is kept, which is only right when the row occurred once per study (else the run stops).
     */
    private void flushMultiStudyIds() throws IOException {
        boolean byStudy = identityStudiesGiven();
        if (!byStudy) {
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
                    notRouted(row.studies, row.count);
                    continue;
                }
                write(e.getKey());
                if (byStudy) {
                    global.duplicates += row.count - 1;
                } else {
                    idRowsCopiedWithoutReport++;
                    idRowsWrittenWithoutReport++;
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
                    + "do not occur once per study, so the ids are study-specific and keeping them whichever study they belong to "
                    + "would attribute them to the wrong study. Give --identity-studies (the generator's "
                    + "global_allconcepts_identity_studies.csv) to decide each row by its own studies. First: " + examples);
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
     * {@code ;}, no study listed twice), the generator's record of which studies each source-id row applies to. The rows of
     * patients that hold a partition in scope are kept, whatever their study count (the routing of every id row depends on
     * them); the others are not needed. A report that is not in this form, or that lists an id row twice with other studies,
     * is a {@link DataException}; a row listed twice with the same studies is read once.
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
            if (new java.util.HashSet<>(java.util.Arrays.asList(ids)).size() != ids.length) {
                throw identityFormat(rec, "not a row of distinct studies: study_ids lists a study twice");
            }
            identityRowsRead++;
            if (!holdsInScope(patient)) {
                return; // its id rows are dropped before any lookup (no consent in scope), so the row is not needed
            }
            StudySet studies = studySets.computeIfAbsent(f.get(4), k -> {
                String[] sorted = ids.clone();
                java.util.Arrays.sort(sorted);
                int[] idx = new int[ids.length];
                int n = 0;
                for (String id : ids) {
                    Integer s = plan.studyIndex.get(id);
                    if (s != null) {
                        idx[n++] = s;
                    }
                }
                return new StudySet(String.join(";", sorted), java.util.Arrays.copyOf(idx, n));
            });
            StudySet before = identityStudies.putIfAbsent(identityKey(concept.substring(1, concept.length() - 1), patient, f.get(2)), studies);
            if (before == null) {
                identityRowsKept++;
            } else if (!before.canonical().equals(studies.canonical())) {
                throw new DataException(IDENTITY_STUDIES_CONFLICT + ": record " + rec.number() + " of the identity report lists an id row "
                        + "of patient " + patient + " under " + abbreviate(concept) + " again with other studies ("
                        + abbreviate(f.get(4)) + " instead of " + abbreviate(before.canonical()) + "), so its studies are not known");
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

    /** True when the patient holds a consent of a partition in scope. */
    private boolean holdsInScope(int patient) {
        int[] held = index.partitionsOf(patient);
        return held != null && held[0] < inScope; // ascending: the first is the lowest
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
        String root = check.segments()[0];
        boolean shared = !root.equals(p.study()) && options.sharedRoots().contains(root);
        if (!shared && !root.equals(p.study())) {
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
        if (shared) {
            t.sharedRootRows.merge(root, 1L, Long::sum);
        }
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

    /**
     * Distinct patients that have a row in the partition {@code global}: those that hold a consent of a partition in scope. Each
     * has its {@code _consents} row there, and no other patient has any row there, so the index gives the count without a
     * structure sized by the largest patient id.
     */
    long patientsOfGlobalPartition() {
        return index.patientsHoldingBelow(inScope);
    }

    /** Rows written to the partition's file. */
    long rowsWritten(PartitionSpec p) {
        return parts[p.index()].written;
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

    /** The global partition's name, as the manifest gives it. */
    String globalName() {
        return globalName;
    }

    /** True when {@code --identity-studies} was given: it is then read and decides every id row. */
    boolean identityStudiesGiven() {
        return options.identityStudies() != null;
    }

    String identityStudiesUri() {
        return options.identityStudies();
    }

    /**
     * Set when id rows were written to the global partition without an identity report (null otherwise): each is kept whichever
     * study it belongs to, which is only right when the ids are patient-level.
     */
    String identityNote() {
        if (identityStudiesGiven() || idRowsWrittenWithoutReport == 0) {
            return null;
        }
        return idRowsWrittenWithoutReport + " source-id row(s) were written without an identity report (" + idRowsCopiedWithoutReport
                + " of them of patients in several studies, kept once in the global partition); no --identity-studies report "
                + "was given, so an id row is kept whichever study it belongs to, which is right only when the ids are patient-level";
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

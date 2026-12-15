package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.ConfigException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.DataException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.AbstractJob;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobContext;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExpectations;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobType;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ParamSpec;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationReport;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.allconcepts.AllConceptsLayout;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.DatasetScan;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.LoadState;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.StudyStats;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputRow;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputsService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Writes a harmonization's rows into each source study's own consent partitions, so harmonized data
 * shares the study's consents: for every consent group {@code c{code}} of study S,
 * {@code {output}/{S}/allConcepts/c{code}/{S}_allConcepts_c{code}_{suffix}.csv} (e.g. {@code _dcc}),
 * beside the study's own source file. Merge AllConcepts joins every source in the folder, so the
 * manifest needs nothing new.
 *
 * <p>Ports the legacy "Curation - Build Harmonized AllConcepts" job: a source row
 * {@code (source_study_accession, dbgap_subject_id, concept_path, nval, tval)} becomes
 * {@code hpds_id, concept_path, nval, tval, 0} when the subject resolves, and has a value. The legacy
 * {@code hpds_mappings.merged_mappings} (each study's patient mapping, loaded per run) is replaced by
 * the participant DB: the subject's {@code DBGap} participant, consented in that study. The legacy
 * SSTR-API telemetry pull fed nothing and is gone; the SSTR in each study's folder reaches this job
 * through the participant DB, which the SSTR load populates from it.
 *
 * <p><b>Re-consenting.</b> Each run rebuilds a study's files from its participants' consents as they
 * are now: a participant who moved from {@code c1} to {@code c2} has their rows written under
 * {@code c2} only, and a consent group left without rows has its file deleted (the merge then
 * re-merges or removes that folder's MERGED file). Only the given studies' folders are touched, so
 * one study's reload never changes another study's partitions.
 *
 * <p>The source data must be loaded first ({@code harmonized-db-load}): its schema's
 * {@code _load_state} says what was loaded, and its absence is a config error.
 */
@Component
@ConditionalOnProperty(name = "etl.jobs.harmonized-all-concepts.enabled", havingValue = "true")
public class HarmonizedAllConceptsJob extends AbstractJob<HarmonizedAllConceptsJob.Output> {

    static final String METADATA_FILENAME = "hrmn_metadata.json";

    private static final Pattern STUDY_ID = Pattern.compile("phs\\d{6}");

    private final Harmonizations harmonizations;
    private final ManagedInputsService managedInputsService;
    private final HarmonizedDataRepository repository;
    private final IoResolver io;

    public HarmonizedAllConceptsJob(Harmonizations harmonizations, ManagedInputsService managedInputsService,
                                    HarmonizedDataRepository repository, IoResolver io) {
        this.harmonizations = harmonizations;
        this.managedInputsService = managedInputsService;
        this.repository = repository;
        this.io = io;
    }

    @Override
    public String name() {
        return "harmonized-all-concepts";
    }

    @Override
    public JobType type() {
        return JobType.PERMANENT;
    }

    @Override
    public JobExpectations expectations() {
        return JobExpectations.of(
                List.of(
                        ParamSpec.required("harmonization",
                                "Which harmonization to write (its id, e.g. dcc).", "dcc"),
                        ParamSpec.required("output",
                                "Root of the per-study folders (DATA_ROOT). Rows go to "
                                        + "{output}/{study_id}/allConcepts/c{code}/{study_id}_allConcepts_c{code}_{suffix}.csv.",
                                "s3://bucket/data-root/"),
                        ParamSpec.optional("studies",
                                "Comma-separated study ids to rebuild (the harmonization's excluded studies are "
                                        + "skipped). Blank: every study managed inputs mark ready and part of the harmonization.",
                                "phs000280,phs000287"),
                        ParamSpec.optional("metadata-output",
                                "Where to write the source's data dictionary as hrmn_metadata.json (a folder ending in / "
                                        + "gets the file name appended). Blank writes none.",
                                "s3://bucket/data-root/dcc_harmonized/metadata/")),
                List.of("One {study}_allConcepts_c{code}_{suffix}.csv per consent group with harmonized rows, "
                        + "for every study in the run; stale ones removed"));
    }

    @Override
    protected void validateInput(JobContext ctx, ValidationReport report) {
        String id = ctx.get("harmonization").orElse(null);
        if (id == null) {
            return;   // MISSING_PARAM already reported
        }
        if (!harmonizations.contains(id)) {
            report.error("UNKNOWN_HARMONIZATION", "Unknown harmonization '" + id + "'; known: "
                    + String.join(", ", harmonizations.ids()), "--harmonization");
            return;
        }
        HarmonizationSource source = harmonizations.get(id);
        List<ManagedInputRow> rows = managedInputsService.read();
        Optional<List<String>> requested = requestedStudies(ctx);
        if (requested.isPresent()) {
            Map<String, ManagedInputRow> byId = new LinkedHashMap<>();
            rows.forEach(r -> byId.putIfAbsent(r.studyId(), r));
            for (String studyId : requested.get()) {
                ManagedInputRow row = byId.get(studyId);
                if (!STUDY_ID.matcher(studyId).matches()) {
                    report.error("BAD_STUDY_ID", "'" + studyId + "' is not a study id (phs######)", "--studies");
                } else if (row == null) {
                    report.error("UNKNOWN_STUDY", studyId + " is not in managed inputs", "--studies");
                } else if (source.excludedStudies().contains(studyId)) {
                    // The pipelines pass every study marked for the harmonization: skip, don't fail.
                    report.info("EXCLUDED_STUDY", studyId + " is never part of the " + id + " harmonization; skipped");
                } else if (!source.isFlagged(row)) {
                    report.error("NOT_FLAGGED", studyId + " is not marked '" + source.managedInputsColumn()
                            + " = Yes' in managed inputs", "--studies");
                }
            }
            if (!requested.get().isEmpty() && requested.get().stream().allMatch(source.excludedStudies()::contains)) {
                // A parent run whose only marked study is excluded: nothing to do, and not a failure.
                report.info("NO_STUDIES", "--studies names only studies the " + id
                        + " harmonization excludes; nothing to write");
            } else if (requested.get().isEmpty()) {
                report.error("NO_STUDIES", "--studies names no study", "--studies");
            }
        } else if (sweepTargets(source, rows).isEmpty()) {
            report.error("NO_STUDIES", "No study in managed inputs is both ready and marked '"
                    + source.managedInputsColumn() + " = Yes' (" + rows.size() + " rows)");
        }
    }

    @Override
    protected Output execute(JobContext ctx) throws IOException {
        HarmonizationSource source = harmonizations.get(ctx.require("harmonization"));
        String root = dir(ctx.require("output"));
        boolean sweep = requestedStudies(ctx).isEmpty();
        List<String> targets = sweep
                ? sweepTargets(source, managedInputsService.read())
                : requestedStudies(ctx).get().stream().filter(s -> !source.excludedStudies().contains(s)).toList();

        if (targets.isEmpty()) {
            log.info("Every requested study is excluded from the {} harmonization; nothing to write", source.id());
            return new Output(source.id(), null, List.of(), Map.of(), Map.of(), null, false);
        }
        // Overwrites and stale-file deletes are only recoverable on a versioned bucket.
        if (io.isS3(root)) {
            io.requireVersioning(root);
        }

        try (HarmonizedDataRepository.Session session = repository.open(source.schema())) {
            LoadState state = session.loadState();
            if (state == null) {
                throw new ConfigException("The " + source.id() + " harmonization is not loaded: schema " + source.schema()
                        + " has no " + HarmonizedDataRepository.LOAD_STATE_TABLE + ". Run harmonized-db-load first.");
            }
            log.info("{} source: {} (version {}, loaded {})", source.id(), state.dumpUri(), state.versionId(), state.loadedAt());
            DatasetScan scan = session.scanDatasets();
            if (!scan.missingColumns().isEmpty()) {
                // A table skipped here would drop a whole data set from every partition without a word.
                throw new DataException("Data set table(s) in " + source.schema() + " lack required columns "
                        + HarmonizedDataset.REQUIRED_COLUMNS + ": " + scan.missingColumns());
            }
            if (scan.datasets().isEmpty()) {
                throw new DataException("Schema " + source.schema() + " holds no data set tables");
            }
            List<String> datasetNames = scan.datasets().stream().map(HarmonizedDataset::table).toList();
            log.info("{} data set(s): {}", datasetNames.size(), datasetNames);

            session.prepareSubjects(targets);
            Map<String, StudyResult> results = new LinkedHashMap<>();
            for (String studyId : targets) {
                results.put(studyId, harmonizeStudy(session, source, root, studyId));
            }

            Map<String, Long> untargeted = new TreeMap<>();
            if (sweep) {
                Set<String> targeted = new LinkedHashSet<>(targets);
                session.accessions().forEach((acc, n) -> {
                    if (!targeted.contains(acc)) {
                        untargeted.put(acc.isEmpty() ? "(blank)" : acc, n);
                    }
                });
            }

            String metadataUri = null;
            boolean metadataMissing = false;
            Optional<String> metadataOut = ctx.get("metadata-output");
            if (metadataOut.isPresent()) {
                String json = session.metadataJson();
                if (json == null) {
                    metadataMissing = true;
                } else {
                    metadataUri = metadataOut.get().trim().endsWith("/")
                            ? metadataOut.get().trim() + METADATA_FILENAME : metadataOut.get().trim();
                    io.writeOutput(metadataUri, json.getBytes(StandardCharsets.UTF_8));
                }
            }
            return new Output(source.id(), state, datasetNames, results, untargeted, metadataUri, metadataMissing);
        }
    }

    /**
     * Rebuilds one study's harmonized files: one per consent group with rows, then removes the
     * study's files in every other consent folder. A study's data problem ({@link DataException}, e.g.
     * S3 rejecting a write) is recorded, not thrown, so the run carries on with the rest; the output
     * validation then fails the run. Anything else (the DB or S3 unreachable) fails the whole run,
     * which the runner retries.
     */
    private StudyResult harmonizeStudy(HarmonizedDataRepository.Session session, HarmonizationSource source,
                                       String root, String studyId) throws IOException {
        Map<String, Long> groups = session.consentGroups(studyId);
        if (groups.isEmpty()) {
            // Not loaded into the participant DB: its partitions are left as they are.
            log.warn("{}: no DBGap participants with consents in the participant DB; files left unchanged", studyId);
            return StudyResult.of(studyId, Status.NO_CONSENTS, "no DBGap participants with consents in the participant DB");
        }
        try {
            StudyStats stats = session.studyStats(studyId);
            Map<String, Long> rowsPerConsent = new LinkedHashMap<>();
            List<String> written = new ArrayList<>();
            Set<String> writtenLabels = new LinkedHashSet<>();
            for (String code : groups.keySet()) {
                String label = AllConceptsLayout.consentLabel(code);
                String uri = AllConceptsLayout.harmonizedFile(root, studyId, label, source.outputSuffix());
                long rows = writeConsentGroup(session, studyId, code, uri);
                if (rows > 0) {
                    rowsPerConsent.put(label, rows);
                    written.add(uri);
                    writtenLabels.add(label);
                }
            }
            List<String> removed = removeStale(root, studyId, writtenLabels, source.outputSuffix());
            long total = rowsPerConsent.values().stream().mapToLong(Long::longValue).sum();
            log.info("{}: {} row(s) in {} consent group(s) {}; {} source row(s) did not resolve ({} subject(s)); "
                            + "{} stale file(s) removed", studyId, total, rowsPerConsent.size(), rowsPerConsent,
                    stats.unresolvedRows(), stats.unresolvedSubjects(), removed.size());
            return new StudyResult(studyId, total > 0 ? Status.HARMONIZED : Status.NO_ROWS, groups, rowsPerConsent,
                    stats, written, removed, null);
        } catch (DataException e) {
            log.error("{}: failed: {}", studyId, e.getMessage(), e);
            return StudyResult.of(studyId, Status.FAILED, e.getMessage());
        }
    }

    /** Copies one consent group's rows to a temp file and uploads it only when it has any. */
    private long writeConsentGroup(HarmonizedDataRepository.Session session, String studyId, String code, String uri)
            throws IOException {
        Path tmp = Files.createTempFile("harmonized-", ".csv");
        try {
            long rows;
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 20)) {
                rows = session.copyConsentGroup(studyId, code, out);
            }
            if (rows > 0) {
                io.writeOutputFile(uri, tmp);
            }
            return rows;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Deletes the study's harmonized file in every consent folder this run wrote nothing to. */
    private List<String> removeStale(String root, String studyId, Set<String> writtenLabels, String suffix) {
        List<String> removed = new ArrayList<>();
        for (String folder : io.listDirectoryNames(AllConceptsLayout.studyAllConceptsDir(root, studyId))) {
            String label = folder.endsWith("/") ? folder.substring(0, folder.length() - 1) : folder;
            if (!AllConceptsLayout.CONSENT_FOLDER_PATTERN.matcher(label).matches() || writtenLabels.contains(label)) {
                continue;
            }
            String stale = AllConceptsLayout.harmonizedFile(root, studyId, label, suffix);
            if (io.exists(stale)) {
                io.delete(stale);
                removed.add(stale);
                log.info("Removed {}: consent group {} has no harmonized rows now", stale, label);
            }
        }
        return removed;
    }

    /** Studies managed inputs mark ready and part of the harmonization, less its excluded ones, in sheet order. */
    static List<String> sweepTargets(HarmonizationSource source, List<ManagedInputRow> rows) {
        Set<String> ids = new LinkedHashSet<>();
        for (ManagedInputRow r : rows) {
            if (r.isReady() && source.isFlagged(r) && !source.excludedStudies().contains(r.studyId())) {
                ids.add(r.studyId());
            }
        }
        return List.copyOf(ids);
    }

    /** {@code --studies}, split and de-duplicated; empty when not given (a sweep). */
    static Optional<List<String>> requestedStudies(JobContext ctx) {
        return ctx.get("studies").map(raw -> {
            Set<String> ids = new LinkedHashSet<>();
            for (String s : raw.split(",")) {
                if (!s.isBlank()) {
                    ids.add(s.trim());
                }
            }
            return List.copyOf(ids);
        });
    }

    private static String dir(String uri) {
        String u = uri.trim();
        return u.endsWith("/") ? u : u + "/";
    }

    @Override
    protected void validateOutput(Output output, JobContext ctx, ValidationReport report) {
        output.studies().forEach((studyId, r) -> {
            switch (r.status()) {
                case FAILED -> report.error("STUDY_FAILED", studyId + ": " + r.reason());
                case NO_CONSENTS -> report.warning("NO_CONSENTS", studyId + " has no DBGap participants with consents in "
                        + "the participant DB, so its partitions were left unchanged. Load the study first.");
                case NO_ROWS -> report.warning("NO_HARMONIZED_ROWS", studyId + ": no " + output.harmonization()
                        + " row resolved to its participants (" + r.stats().rows() + " source row(s) for the study; "
                        + "check source_study_accession matches the study id)");
                case HARMONIZED -> report.info("STUDY_ROWS", studyId + ": " + r.rowsPerConsent());
            }
            if (r.stats() != null && r.stats().unresolvedSubjects() > 0) {
                // Expected: the source covers subjects the study's SSTR does not consent (or no longer does).
                report.info("UNRESOLVED_SUBJECTS", studyId + ": " + r.stats().unresolvedRows() + " row(s) of "
                        + r.stats().unresolvedSubjects() + " subject(s) without a consented DBGap participant were skipped");
            }
            if (r.stats() != null && r.stats().bothValueRows() > 0) {
                report.info("BOTH_VALUES", studyId + ": " + r.stats().bothValueRows()
                        + " row(s) carry both nval and tval; both are written, as the legacy file did");
            }
        });
        if (!output.untargetedAccessions().isEmpty()) {
            report.info("UNTARGETED_ACCESSIONS", "Source rows for studies not in this run (not ready, not marked, or "
                    + "excluded): " + output.untargetedAccessions());
        }
        if (output.metadataMissing()) {
            report.warning("NO_METADATA", "--metadata-output was given, but the source has no "
                    + HarmonizedDataRepository.METADATA_TABLE + " table");
        }
    }

    @Override
    protected void report(Output output, JobResult.Builder builder) {
        Map<String, Object> perStudy = new LinkedHashMap<>();
        output.studies().forEach((id, r) -> perStudy.put(id, r.asMetric()));
        builder.metric("harmonization", output.harmonization())
                .metric("sourceDump", output.loadState() == null ? null : output.loadState().dumpUri())
                .metric("sourceVersionId", output.loadState() == null ? null : output.loadState().versionId())
                .metric("datasets", output.datasets())
                .metric("studiesProcessed", output.studies().size())
                .metric("studiesHarmonized", output.studies().values().stream().filter(r -> r.status() == Status.HARMONIZED).count())
                .metric("failedStudies", output.studies().values().stream().filter(r -> r.status() == Status.FAILED)
                        .map(StudyResult::studyId).toList())
                .metric("totalRows", output.studies().values().stream().mapToLong(StudyResult::totalRows).sum())
                .metric("studyResults", perStudy)
                .metric("untargetedAccessions", output.untargetedAccessions())
                .metric("metadataUri", output.metadataUri());
    }

    public enum Status { HARMONIZED, NO_ROWS, NO_CONSENTS, FAILED }

    /**
     * One study's outcome.
     *
     * @param participantsPerConsent DBGap participants per consent code
     * @param rowsPerConsent         rows written per consent label ({@code c1}); groups with none omitted
     */
    public record StudyResult(String studyId, Status status, Map<String, Long> participantsPerConsent,
                              Map<String, Long> rowsPerConsent, StudyStats stats, List<String> filesWritten,
                              List<String> filesRemoved, String reason) {

        static StudyResult of(String studyId, Status status, String reason) {
            return new StudyResult(studyId, status, Map.of(), Map.of(), null, List.of(), List.of(), reason);
        }

        long totalRows() {
            return rowsPerConsent.values().stream().mapToLong(Long::longValue).sum();
        }

        Map<String, Object> asMetric() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status.name());
            m.put("rows", totalRows());
            m.put("rowsPerConsent", rowsPerConsent);
            m.put("participantsPerConsent", participantsPerConsent);
            if (stats != null) {
                m.put("sourceRows", stats.rows());
                m.put("unresolvedRows", stats.unresolvedRows());
                m.put("unresolvedSubjects", stats.unresolvedSubjects());
                m.put("bothValueRows", stats.bothValueRows());
            }
            m.put("filesWritten", filesWritten);
            m.put("filesRemoved", filesRemoved);
            if (reason != null) {
                m.put("reason", reason);
            }
            return m;
        }
    }

    public record Output(String harmonization, LoadState loadState, List<String> datasets,
                         Map<String, StudyResult> studies, Map<String, Long> untargetedAccessions,
                         String metadataUri, boolean metadataMissing) {
    }
}

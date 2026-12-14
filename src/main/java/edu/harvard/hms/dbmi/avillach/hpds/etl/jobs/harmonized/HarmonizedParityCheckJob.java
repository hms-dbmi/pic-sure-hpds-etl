package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.ConfigException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.DataException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.InfrastructureException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.AbstractJob;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobContext;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExpectations;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobType;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ParamSpec;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationReport;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.ConceptAggregate;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.ConceptParity;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.DatasetScan;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputsService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Compares what {@link HarmonizedAllConceptsJob} produces from the loaded source with the legacy
 * pipeline's completed file ({@code {DATA_ROOT}/dcc_harmonized/completed/HRMN_allConcepts.csv} for
 * DCC), per concept path: rows, distinct participants, numeric rows and their sum, and the text values
 * (count and a digest of the sorted values). Writes nothing but its report; read-only on the DB.
 *
 * <p>HPDS ids differ between the two (the legacy ids came from each study's patient mapping), so
 * participants are compared as counts, not ids. Differences are expected where the legacy run covered
 * other studies (it took every study in the DCC study list that managed inputs named, ready or not),
 * or where consents changed since; the report lists each concept so they can be told apart.
 *
 * <p>Writes {@code harmonized-parity-{harmonization}.csv} to the reports directory.
 */
@Component
@ConditionalOnProperty(name = "etl.jobs.harmonized-parity-check.enabled", havingValue = "true")
public class HarmonizedParityCheckJob extends AbstractJob<HarmonizedParityCheckJob.Output> {

    static final String REPORT_PREFIX = "harmonized-parity-";
    /** Differing concept paths listed in the metrics; the CSV report has all of them. */
    static final int DIFFERENCES_IN_METRICS = 50;

    private final Harmonizations harmonizations;
    private final ManagedInputsService managedInputsService;
    private final HarmonizedDataRepository repository;
    private final IoResolver io;

    public HarmonizedParityCheckJob(Harmonizations harmonizations, ManagedInputsService managedInputsService,
                                    HarmonizedDataRepository repository, IoResolver io) {
        this.harmonizations = harmonizations;
        this.managedInputsService = managedInputsService;
        this.repository = repository;
        this.io = io;
    }

    @Override
    public String name() {
        return "harmonized-parity-check";
    }

    @Override
    public JobType type() {
        return JobType.PERMANENT;
    }

    @Override
    public JobExpectations expectations() {
        return JobExpectations.of(
                List.of(
                        ParamSpec.required("harmonization", "Which harmonization to check (its id, e.g. dcc).", "dcc"),
                        ParamSpec.required("legacy",
                                "The legacy completed allConcepts file (local path or s3:// URI).",
                                "s3://bucket/data-root/dcc_harmonized/completed/HRMN_allConcepts.csv"),
                        ParamSpec.optional("studies",
                                "Comma-separated study ids to build the current side from. Blank: every study managed "
                                        + "inputs mark ready and part of the harmonization.",
                                "phs000280,phs000287")),
                List.of(REPORT_PREFIX + "{harmonization}.csv in the reports directory: one row per concept path"));
    }

    @Override
    protected void validateInput(JobContext ctx, ValidationReport report) {
        ctx.get("harmonization").filter(id -> !harmonizations.contains(id)).ifPresent(id ->
                report.error("UNKNOWN_HARMONIZATION", "Unknown harmonization '" + id + "'; known: "
                        + String.join(", ", harmonizations.ids()), "--harmonization"));
        ctx.get("legacy").filter(uri -> !io.exists(uri)).ifPresent(uri ->
                report.error("LEGACY_MISSING", "No legacy file at " + uri, "--legacy"));
    }

    @Override
    protected Output execute(JobContext ctx) throws IOException {
        HarmonizationSource source = harmonizations.get(ctx.require("harmonization"));
        String legacyUri = ctx.require("legacy");
        // The excluded studies are never written, so they would only show up as ONLY_LEGACY noise.
        List<String> studies = HarmonizedAllConceptsJob.requestedStudies(ctx)
                .map(ids -> ids.stream().filter(s -> !source.excludedStudies().contains(s)).toList())
                .orElseGet(() -> HarmonizedAllConceptsJob.sweepTargets(source, managedInputsService.read()));
        if (studies.isEmpty()) {
            throw new ConfigException("No study to build the current side from: --studies names only excluded "
                    + "studies, or none is ready and marked '" + source.managedInputsColumn() + " = Yes'");
        }

        try (HarmonizedDataRepository.Session session = repository.open(source.schema())) {
            if (session.loadState() == null) {
                throw new ConfigException("The " + source.id() + " harmonization is not loaded: run harmonized-db-load first.");
            }
            DatasetScan scan = session.scanDatasets();
            if (!scan.missingColumns().isEmpty() || scan.datasets().isEmpty()) {
                throw new DataException("Schema " + source.schema() + " holds no usable data set tables "
                        + HarmonizedDataset.REQUIRED_COLUMNS + (scan.missingColumns().isEmpty() ? "" : ": " + scan.missingColumns()));
            }
            session.prepareSubjects(studies);
            long legacyRows;
            try (InputStream in = io.openInput(legacyUri)) {
                legacyRows = session.loadLegacy(in);
            }
            log.info("Loaded {} legacy row(s) from {}", legacyRows, legacyUri);
            List<ConceptResult> concepts = session.compareWithLegacy(studies).stream().map(HarmonizedParityCheckJob::classify).toList();
            String reportName = REPORT_PREFIX + source.id() + ".csv";
            writeReport(ctx.reportsDir().resolve(reportName), concepts);
            return new Output(source.id(), legacyUri, studies, legacyRows, concepts, reportName);
        }
    }

    public enum Verdict { MATCH, DIFFERENT, ONLY_LEGACY, ONLY_CURRENT }

    public record ConceptResult(ConceptParity parity, Verdict verdict, List<String> differences) {
    }

    /** MATCH when every measure agrees; otherwise which ones differ. */
    static ConceptResult classify(ConceptParity p) {
        if (p.current() == null) {
            return new ConceptResult(p, Verdict.ONLY_LEGACY, List.of());
        }
        if (p.legacy() == null) {
            return new ConceptResult(p, Verdict.ONLY_CURRENT, List.of());
        }
        ConceptAggregate l = p.legacy();
        ConceptAggregate c = p.current();
        List<String> diffs = new ArrayList<>();
        if (l.rows() != c.rows()) diffs.add("rows");
        if (l.participants() != c.participants()) diffs.add("participants");
        if (l.numericRows() != c.numericRows()) diffs.add("numericRows");
        if (!sameNumber(l.numericSum(), c.numericSum())) diffs.add("numericSum");
        if (l.textValues() != c.textValues()) diffs.add("textValues");
        if (!Objects.equals(l.textDigest(), c.textDigest())) diffs.add("textDistribution");
        return new ConceptResult(p, diffs.isEmpty() ? Verdict.MATCH : Verdict.DIFFERENT, diffs);
    }

    private static boolean sameNumber(java.math.BigDecimal a, java.math.BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    private void writeReport(Path target, List<ConceptResult> concepts) {
        Path partial = target.resolveSibling(target.getFileName() + ".partial");
        try {
            Files.createDirectories(target.getParent());
            try (BufferedWriter w = Files.newBufferedWriter(partial, StandardCharsets.UTF_8)) {
                w.write("concept_path,verdict,differences,legacy_rows,current_rows,legacy_participants,current_participants,"
                        + "legacy_numeric_rows,current_numeric_rows,legacy_numeric_sum,current_numeric_sum,"
                        + "legacy_text_values,current_text_values\n");
                for (ConceptResult r : concepts) {
                    ConceptAggregate l = r.parity().legacy();
                    ConceptAggregate c = r.parity().current();
                    w.write(String.join(",", csv(r.parity().conceptPath()), r.verdict().name(), csv(String.join(";", r.differences())),
                            n(l, ConceptAggregate::rows), n(c, ConceptAggregate::rows),
                            n(l, ConceptAggregate::participants), n(c, ConceptAggregate::participants),
                            n(l, ConceptAggregate::numericRows), n(c, ConceptAggregate::numericRows),
                            sum(l), sum(c),
                            n(l, ConceptAggregate::textValues), n(c, ConceptAggregate::textValues)));
                    w.write('\n');
                }
            }
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new InfrastructureException("Failed to write report " + target.getFileName(), e);
        }
    }

    private static String n(ConceptAggregate a, java.util.function.ToLongFunction<ConceptAggregate> f) {
        return a == null ? "" : String.valueOf(f.applyAsLong(a));
    }

    private static String sum(ConceptAggregate a) {
        return a == null || a.numericSum() == null ? "" : a.numericSum().toPlainString();
    }

    private static String csv(String s) {
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    @Override
    protected void validateOutput(Output output, JobContext ctx, ValidationReport report) {
        if (output.legacyRows() == 0) {
            report.error("EMPTY_LEGACY", "The legacy file " + output.legacyUri() + " has no rows");
            return;
        }
        Map<Verdict, Long> counts = output.counts();
        long off = output.concepts().size() - counts.getOrDefault(Verdict.MATCH, 0L);
        if (off > 0) {
            report.warning("PARITY_DIFFERENCES", off + " of " + output.concepts().size() + " concept path(s) differ from the "
                    + "legacy file " + counts + "; each is in " + output.reportName());
        } else {
            report.info("PARITY_MATCH", "All " + output.concepts().size() + " concept path(s) match the legacy file");
        }
    }

    @Override
    protected void report(Output output, JobResult.Builder builder) {
        Map<String, Object> differing = new LinkedHashMap<>();
        output.concepts().stream().filter(r -> r.verdict() != Verdict.MATCH).limit(DIFFERENCES_IN_METRICS)
                .forEach(r -> differing.put(r.parity().conceptPath(),
                        r.verdict() == Verdict.DIFFERENT ? r.verdict() + " " + r.differences() : r.verdict().name()));
        builder.metric("harmonization", output.harmonization())
                .metric("legacyUri", output.legacyUri())
                .metric("studies", output.studies())
                .metric("legacyRows", output.legacyRows())
                .metric("currentRows", output.concepts().stream().map(r -> r.parity().current())
                        .filter(Objects::nonNull).mapToLong(ConceptAggregate::rows).sum())
                .metric("conceptsCompared", output.concepts().size())
                .metric("verdicts", output.counts())
                .metric("differingConcepts", differing)
                .metric("parityReport", output.reportName());
    }

    public record Output(String harmonization, String legacyUri, List<String> studies, long legacyRows,
                         List<ConceptResult> concepts, String reportName) {

        Map<Verdict, Long> counts() {
            Map<Verdict, Long> counts = new EnumMap<>(Verdict.class);
            concepts.forEach(r -> counts.merge(r.verdict(), 1L, Long::sum));
            return counts;
        }
    }
}

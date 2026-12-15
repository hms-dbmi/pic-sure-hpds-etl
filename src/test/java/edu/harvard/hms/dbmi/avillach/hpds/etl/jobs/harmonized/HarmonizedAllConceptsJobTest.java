package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.harvard.hms.dbmi.avillach.hpds.etl.config.EtlProperties;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.ConfigException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.report.ReportWriter;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationIssue;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationReport;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputRow;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputsService;
import edu.harvard.hms.dbmi.avillach.hpds.etl.support.JobTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Input validation and study selection, before the DB is touched. What the job writes is tested
 * against a real Postgres in {@link HarmonizedAllConceptsJobIT}.
 */
class HarmonizedAllConceptsJobTest {

    @TempDir
    Path tempDir;

    private ManagedInputsService managedInputsService;
    private HarmonizedDataRepository repository;
    private HarmonizedAllConceptsJob job;
    private JobExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        managedInputsService = mock(ManagedInputsService.class);
        repository = mock(HarmonizedDataRepository.class);
        job = new HarmonizedAllConceptsJob(new Harmonizations(List.of(new DccHarmonization())), managedInputsService,
                repository, mock(IoResolver.class));
        EtlProperties properties = new EtlProperties();
        properties.getReports().setDir(tempDir.resolve("reports").toString());
        Files.createDirectories(tempDir.resolve("reports"));
        executor = new JobExecutor(new ReportWriter(new ObjectMapper().registerModule(new JavaTimeModule())), properties);
    }

    /** A managed-inputs row with only what this job reads. */
    static ManagedInputRow row(String studyId, boolean ready, String dccHarmonized) {
        return new ManagedInputRow("ABV_" + studyId, studyId, "", "", "", "", "", "", "", "", "", dccHarmonized,
                "", "", "", "", "", "", "", "", "", "", "", ready, false);
    }

    private JobResult run(String... params) {
        Map<String, String> p = new HashMap<>(Map.of("harmonization", "dcc", "output", "s3://bucket/root/"));
        for (int i = 0; i < params.length; i += 2) {
            p.put(params[i], params[i + 1]);
        }
        return executor.run(job, p, "unit");
    }

    private static List<String> codes(JobResult r) {
        return r.getInputValidation().getIssues().stream().map(ValidationIssue::code).toList();
    }

    @Test
    void a_sweep_takes_ready_marked_studies_less_the_excluded_ones_in_sheet_order() {
        List<ManagedInputRow> rows = List.of(
                row("phs000287", true, "Yes"),
                row("phs000280", true, " yes "),
                row("phs000289", true, "Yes"),    // MAYOVTE: never harmonized
                row("phs000300", true, "No"),
                row("phs000301", false, "Yes"),
                row("phs000287", true, "Yes"));   // a second row for the same study

        assertThat(HarmonizedAllConceptsJob.sweepTargets(new DccHarmonization(), rows))
                .containsExactly("phs000287", "phs000280");
    }

    @Test
    void a_sweep_with_no_marked_ready_study_fails_before_the_db_is_touched() {
        when(managedInputsService.read()).thenReturn(List.of(row("phs000280", true, "No"), row("phs000287", false, "Yes")));

        JobResult result = run();

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(codes(result)).containsExactly("NO_STUDIES");
        verifyNoInteractions(repository);
    }

    @Test
    void named_studies_must_be_in_managed_inputs_and_marked() {
        when(managedInputsService.read()).thenReturn(List.of(
                row("phs000280", true, "Yes"), row("phs000300", true, "No"), row("phs000289", true, "Yes")));

        JobResult result = run("studies", "phs000280, phs000300,phs000289,phs123456,phs12");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(codes(result)).containsExactly("NOT_FLAGGED", "EXCLUDED_STUDY", "UNKNOWN_STUDY", "BAD_STUDY_ID");
        verifyNoInteractions(repository);
    }

    /**
     * The pipelines pass every study marked for the harmonization, MAYOVTE included: it is skipped, not
     * an error, even when it is the only one (a run of MAYOVTE alone must still reach the merge).
     */
    @Test
    void an_excluded_study_is_skipped_even_when_it_is_the_only_one() {
        when(managedInputsService.read()).thenReturn(List.of(row("phs000280", true, "Yes"), row("phs000289", true, "Yes")));
        ValidationReport report = new ValidationReport("input");

        job.validateInput(JobTestSupport.context("harmonized-all-concepts",
                Map.of("harmonization", "dcc", "output", "s3://b/", "studies", "phs000289,phs000280")), report);

        assertThat(report.hasErrors()).isFalse();
        assertThat(report.getIssues()).extracting(ValidationIssue::code).containsExactly("EXCLUDED_STUDY");

        JobResult only = run("studies", "phs000289");
        assertThat(only.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(codes(only)).containsExactly("EXCLUDED_STUDY", "NO_STUDIES");
        assertThat(only.getMetrics()).containsEntry("studiesProcessed", 0);
        verifyNoInteractions(repository);
    }

    /** A reload names its study whatever its ready flag: only the harmonization's own mark matters. */
    @Test
    void a_named_study_need_not_be_ready() {
        when(managedInputsService.read()).thenReturn(List.of(row("phs000280", false, "Yes")));
        ValidationReport report = new ValidationReport("input");

        job.validateInput(JobTestSupport.context("harmonized-all-concepts",
                Map.of("harmonization", "dcc", "output", "s3://bucket/root/", "studies", "phs000280")), report);

        assertThat(report.getIssues()).isEmpty();
    }

    @Test
    void an_unknown_harmonization_is_named_with_the_known_ones() {
        JobResult result = run("harmonization", "dmc");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getInputValidation().getIssues())
                .singleElement()
                .satisfies(i -> assertThat(i.message()).contains("'dmc'").contains("dcc"));
    }

    @Test
    void studies_are_split_trimmed_and_deduplicated() {
        var ctx = JobTestSupport.context("harmonized-all-concepts",
                Map.of("studies", " phs000280,,phs000287 , phs000280"));

        assertThat(HarmonizedAllConceptsJob.requestedStudies(ctx)).contains(List.of("phs000280", "phs000287"));
    }

    @Test
    void the_registry_rejects_ids_that_are_not_safe_as_a_schema_name() {
        HarmonizationSource bad = new DccHarmonization() {
            @Override
            public String id() {
                return "DCC-1";
            }
        };

        assertThatThrownBy(() -> new Harmonizations(List.of(bad))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Harmonizations(List.of(new DccHarmonization())).get("x"))
                .isInstanceOf(ConfigException.class).hasMessageContaining("known: dcc");
    }
}

package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.harvard.hms.dbmi.avillach.hpds.etl.config.EtlProperties;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.DelimitedReader;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.report.ReportWriter;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationIssue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * {@link HarmonizedImportJob} end to end on local files: a release (one data set archived, one not),
 * the phs mapping, and SSTRs in study folders, to the dump harmonized-db-load restores.
 */
class HarmonizedImportJobTest {

    private static final String DEMOGRAPHIC = "topmed_dcc_harmonized_demographic_v4_2020-04-24";

    @TempDir
    Path tmp;

    private JobExecutor executor;
    private HarmonizedImportJob job;
    private Path release;
    private Path root;

    @BeforeEach
    void setUp() throws IOException {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        job = new HarmonizedImportJob(new IoResolver(mock(S3Client.class)), new DelimitedReader(), mapper);
        EtlProperties properties = new EtlProperties();
        properties.getReports().setDir(tmp.resolve("reports").toString());
        Files.createDirectories(tmp.resolve("reports"));
        executor = new JobExecutor(new ReportWriter(mapper), properties);

        release = Files.createDirectories(tmp.resolve("release"));
        root = Files.createDirectories(tmp.resolve("root"));
        write(tmp.resolve("phs-mapping.tsv"), "phs\ttopmed_study\tunique_id\n"
                + "phs000007.v32\tFHS\t1\nphs000280\tFHS\t2\nphs000810\tHCHS_SOL\t3\n");
        write(root.resolve("phs000280/rawData/sstr_phs000280.v8.txt"),
                "dbgap_subject_id\tSUBJECT_ID\tCONSENT\n1001\tS1\t1\n1002\tS2\t1\n");
        write(root.resolve("phs000810/rawData/sstr_phs000810.v1.txt"), "dbgap_subject_id\tsubject_id\tCONSENT\n5001\tH1\t1\n");
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private void archivedDemographic() throws IOException {
        String eav = "SUBJECT_ID\tunique_subject_key\tvariable\tvalue\r\n"
                + "x\tFHS_S1\tsex\t1\r\nx\tFHS_S2\tsex\t2\r\nx\tHCHS_SOL_H1\tsex\t9\r\n"
                + "x\tFHS_S1\tage\t54.5\r\nx\tFHS_S2\tage\tNA\r\nx\tFHS_S3\tage\t40\r\nx\tARIC_1\tage\t1\r\n";
        String dd = "variable\tdescription\ttype\nsex\tSex\tencoded\ta\tb\tc\td\te\t1=Male\t2=Female\nage\tAge\tdecimal\n";
        Files.write(release.resolve(DEMOGRAPHIC + ".tar.gz"), TarGzReaderTest.tarGz(
                new Object[] {DEMOGRAPHIC + "_eav.txt", '0', eav},
                new Object[] {DEMOGRAPHIC + "_variable_DD.txt", '0', dd}));
    }

    private JobResult run(String... extra) {
        Map<String, String> params = new HashMap<>(Map.of("harmonization", "dcc", "release", release.toString(),
                "phs-mapping", tmp.resolve("phs-mapping.tsv").toString(), "data-root", root.toString(),
                "output", tmp.resolve("out/dcc.sql").toString()));
        for (int i = 0; i < extra.length; i += 2) {
            params.put(extra[i], extra[i + 1]);
        }
        return executor.run(job, params, "import-unit");
    }

    private List<String> dump() throws IOException {
        return Files.readAllLines(tmp.resolve("out/dcc.sql"), StandardCharsets.UTF_8);
    }

    @Test
    void writes_decoded_values_keyed_by_accession_and_dbgap_subject_id() throws IOException {
        archivedDemographic();
        write(release.resolve("topmed_dcc_harmonized_blood_pressure_v1_2019-06-28_eav.txt"),
                "h\th\th\th\nx\tFHS_S1\tsbp\t120\n");
        write(tmp.resolve("docs/demographic/sex.json"), "{\"name\": \"sex\", \"description\": \"Subject sex\"}");

        JobResult result = run("documentation", tmp.resolve("docs").toString());

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        assertThat(dump()).containsSubsequence(
                "CREATE SCHEMA decoded;",
                "CREATE TABLE decoded.\"blood_pressure\" (source_study_accession TEXT, dbgap_subject_id TEXT, concept_path TEXT, nval NUMERIC, tval TEXT);",
                "phs000280\t1001\t\\\\DCC Harmonized data set\\\\blood_pressure\\\\sbp\\\\\t\\N\t120",
                "\\.",
                "CREATE TABLE decoded.\"demographic\" (source_study_accession TEXT, dbgap_subject_id TEXT, concept_path TEXT, nval NUMERIC, tval TEXT);",
                "phs000280\t1001\t\\\\DCC Harmonized data set\\\\demographic\\\\sex\\\\\t\\N\tMale",
                "phs000280\t1002\t\\\\DCC Harmonized data set\\\\demographic\\\\sex\\\\\t\\N\tFemale",
                "phs000810\t5001\t\\\\DCC Harmonized data set\\\\demographic\\\\sex\\\\\t\\N\t9",
                "phs000280\t1001\t\\\\DCC Harmonized data set\\\\demographic\\\\age\\\\\t54.5\t\\N",
                "phs000280\t1002\t\\\\DCC Harmonized data set\\\\demographic\\\\age\\\\\t\\N\tNA",
                "\\.",
                "CREATE SCHEMA dict;");
        assertThat(dump()).contains(
                "DCC Harmonized data set\tsex\tsex\tcategorical\t\\\\DCC Harmonized data set\\\\demographic\\\\sex\\\\\tSubject sex",
                "DCC Harmonized data set\tage\tage\tcontinuous\t\\\\DCC Harmonized data set\\\\demographic\\\\age\\\\\t\\N");
        assertThat(result.getMetrics()).containsEntry("totalRows", 6L)
                .containsEntry("rowsByAccession", Map.of("phs000280", 5L, "phs000810", 1L));
        assertThat(result.getOutputValidation().getIssues()).extracting(ValidationIssue::code)
                .contains("SSTR_MISSING", "NO_DATA_DICTIONARY", "UNKNOWN_DCC_STUDY", "UNRESOLVED_SUBJECTS", "UNDECODED_VALUES");
    }

    @Test
    void a_study_none_of_whose_subjects_resolve_is_a_warning_of_its_own() throws IOException {
        write(release.resolve(DEMOGRAPHIC + "_eav.txt"), "h\th\th\th\nx\tHCHS_SOL_Z9\tage\t1\nx\tFHS_S1\tage\t2\n");

        JobResult result = run();

        assertThat(result.getOutputValidation().getIssues())
                .anyMatch(i -> i.code().equals("STUDY_UNRESOLVED") && i.message().contains("HCHS_SOL"));
    }

    @Test
    void a_release_whose_values_resolve_to_no_subject_fails() throws IOException {
        write(release.resolve(DEMOGRAPHIC + "_eav.txt"), "h\th\th\th\nx\tARIC_1\tage\t1\n");

        JobResult result = run();

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getOutputValidation().getIssues()).extracting(ValidationIssue::code).contains("NO_ROWS");
    }

    @Test
    void validates_its_inputs_before_reading_anything() throws IOException {
        JobResult result = run("harmonization", "dmc", "output", tmp.resolve("out/").toString() + "/",
                "phs-mapping", tmp.resolve("missing.tsv").toString());

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getInputValidation().getIssues()).extracting(ValidationIssue::code)
                .containsExactlyInAnyOrder("UNSUPPORTED_HARMONIZATION", "BAD_OUTPUT", "EMPTY_RELEASE", "PHS_MAPPING_MISSING");
    }
}

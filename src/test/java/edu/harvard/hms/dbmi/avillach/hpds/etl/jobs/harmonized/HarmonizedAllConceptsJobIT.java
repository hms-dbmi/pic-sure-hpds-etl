package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.config.EtlProperties;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationIssue;
import edu.harvard.hms.dbmi.avillach.hpds.etl.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HarmonizedAllConceptsJob} against a real Postgres: a {@code harmonized_dcc} schema shaped as
 * harmonized-db-load leaves it, the participant tables, and a local output root. Rows are compared as
 * sets: their order is not meaningful.
 */
class HarmonizedAllConceptsJobIT extends AbstractIntegrationTest {

    private static final String SEX = "\\DCC Harmonized data set\\demographic\\sex\\";
    private static final String AGE = "\\DCC Harmonized data set\\demographic\\age\\";
    private static final String SBP = "\\DCC Harmonized data set\\blood_pressure\\sbp\\";

    @Autowired
    private HarmonizedAllConceptsJob job;
    @Autowired
    private JobExecutor executor;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EtlProperties properties;

    private Path tmp;
    private Path out;
    private String previousManagedInputs;

    @BeforeEach
    void setUp() throws IOException {
        jdbc.execute("TRUNCATE TABLE participants, consents, samples");
        jdbc.execute("DROP SCHEMA IF EXISTS harmonized_dcc CASCADE");
        tmp = Files.createTempDirectory("harmonized-it");
        out = tmp.resolve("root");
        previousManagedInputs = properties.getManagedInputs().getUri();
        managedInputs("FHS,phs000280,Yes,Yes", "ARIC,phs000287,Yes,Yes", "MAYOVTE,phs000289,Yes,Yes", "X,phs000300,Yes,No");
    }

    @AfterEach
    void tearDown() {
        properties.getManagedInputs().setUri(previousManagedInputs);
        jdbc.execute("DROP SCHEMA IF EXISTS harmonized_dcc CASCADE");
    }

    /** {@code "ABV,phs...,ready,dcc"} rows. */
    private void managedInputs(String... rows) throws IOException {
        Path file = tmp.resolve("managed_inputs.csv");
        Files.writeString(file, "Study Abbreviated Name,Study Identifier,Data is ready to process,DCC Harmonized\n"
                + String.join("\n", rows) + "\n", StandardCharsets.UTF_8);
        properties.getManagedInputs().setUri(file.toString());
    }

    /** The source as harmonized-db-load leaves it: one data set with numeric subject ids, one with text. */
    private void loadedSource() {
        jdbc.execute("CREATE SCHEMA harmonized_dcc");
        jdbc.execute("CREATE TABLE harmonized_dcc._load_state (dump_uri TEXT NOT NULL, version_id TEXT NOT NULL, "
                + "loaded_at TIMESTAMPTZ NOT NULL DEFAULT now())");
        jdbc.update("INSERT INTO harmonized_dcc._load_state (dump_uri, version_id) VALUES ('s3://b/dcc.sql', 'v1')");
        jdbc.execute("CREATE TABLE harmonized_dcc.demographic (source_study_accession TEXT, dbgap_subject_id INTEGER, "
                + "concept_path TEXT, nval NUMERIC, tval TEXT)");
        jdbc.execute("CREATE TABLE harmonized_dcc.blood_pressure (source_study_accession TEXT, dbgap_subject_id TEXT, "
                + "concept_path TEXT, nval NUMERIC, tval TEXT, extra INTEGER)");
        jdbc.execute("CREATE TABLE harmonized_dcc._metadata (dataset_ref TEXT, name TEXT, display TEXT, concept_type TEXT, "
                + "concept_path TEXT, description TEXT)");
    }

    private void demographic(String study, int subject, String path, Double nval, String tval) {
        jdbc.update("INSERT INTO harmonized_dcc.demographic VALUES (?, ?, ?, ?, ?)", study, subject, path, nval, tval);
    }

    private void bloodPressure(String study, String subject, String path, Double nval, String tval) {
        jdbc.update("INSERT INTO harmonized_dcc.blood_pressure VALUES (?, ?, ?, ?, ?, 0)", study, subject, path, nval, tval);
    }

    private void participant(long hpdsId, String dbgapId, String study, String consentCode) {
        jdbc.update("INSERT INTO participants (hpds_id, source_id, source) VALUES (?, ?, 'DBGap') ON CONFLICT DO NOTHING",
                hpdsId, dbgapId);
        jdbc.update("INSERT INTO consents (hpds_id, study_id, consent_code, consent_abbreviation) VALUES (?, ?, ?, 'X')",
                hpdsId, study, consentCode);
    }

    private JobResult run(String... extra) {
        Map<String, String> params = new HashMap<>(Map.of("harmonization", "dcc", "output", out + "/"));
        for (int i = 0; i < extra.length; i += 2) {
            params.put(extra[i], extra[i + 1]);
        }
        return executor.run(job, params, "harmonized-it");
    }

    private Path file(String study, String consent) {
        return out.resolve(study + "/allConcepts/" + consent + "/" + study + "_allConcepts_" + consent + "_dcc.csv");
    }

    private static List<String> lines(Path file) throws IOException {
        return Files.readAllLines(file, StandardCharsets.UTF_8);
    }

    private List<Path> files() throws IOException {
        if (!Files.exists(out)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(out)) {
            return s.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static String row(long hpdsId, String path, String nval, String tval) {
        return "\"" + hpdsId + "\",\"" + path.replace('\\', 'µ') + "\",\"" + nval + "\",\"" + tval + "\",\"0\"";
    }

    @Test
    void writes_each_consent_groups_rows_into_the_studys_own_partition() throws IOException {
        loadedSource();
        participant(1, "1001", "phs000280", "1");
        participant(2, "1002", "phs000280", "2");
        participant(4, "2001", "phs000287", "1");
        // Participant 1 is also in phs000287: phs000280's rows still go to phs000280 only.
        participant(1, "1001", "phs000287", "2");
        demographic("phs000280", 1001, SEX, null, "Female");
        demographic("phs000280", 1002, SEX, null, "Male");
        demographic("phs000280", 1001, AGE, 54.5, null);
        bloodPressure("phs000280", " 1001 ", SBP, 120.0, null);
        demographic("phs000287", 2001, SEX, null, "Female");

        JobResult result = run();

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(lines(file("phs000280", "c1"))).containsExactlyInAnyOrder(
                row(1, SEX, "", "Female"), row(1, AGE, "54.5", ""), row(1, SBP, "120", ""));
        assertThat(lines(file("phs000280", "c2"))).containsExactly(row(2, SEX, "", "Male"));
        assertThat(lines(file("phs000287", "c1"))).containsExactly(row(4, SEX, "", "Female"));
        assertThat(file("phs000287", "c2")).doesNotExist();
        assertThat(result.getMetrics()).containsEntry("totalRows", 5L).containsEntry("studiesHarmonized", 2L)
                .containsEntry("datasets", List.of("blood_pressure", "demographic"));
    }

    @Test
    void skips_rows_without_a_value_or_a_consented_participant_and_reports_them() throws IOException {
        loadedSource();
        participant(1, "1001", "phs000280", "1");
        demographic("phs000280", 1001, AGE, null, "  ");        // no value
        demographic("phs000280", 1001, AGE, null, null);        // no value
        demographic("phs000280", 1009, SEX, null, "Male");      // no participant
        demographic("phs000280", 1001, SEX, null, "Female");

        JobResult result = run("studies", "phs000280");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(lines(file("phs000280", "c1"))).containsExactly(row(1, SEX, "", "Female"));
        assertThat(result.getOutputValidation().getIssues()).extracting(ValidationIssue::code).contains("UNRESOLVED_SUBJECTS");
    }

    /** A participant moved between consent groups: their rows follow, and the emptied group's file goes. */
    @Test
    void a_rerun_follows_re_consented_participants_and_touches_no_other_study() throws IOException {
        loadedSource();
        participant(1, "1001", "phs000280", "1");
        participant(2, "1002", "phs000280", "2");
        participant(4, "2001", "phs000287", "1");
        demographic("phs000280", 1001, SEX, null, "Female");
        demographic("phs000280", 1002, SEX, null, "Male");
        demographic("phs000287", 2001, SEX, null, "Female");
        assertThat(run().getExitCode()).isEqualTo(ExitCode.SUCCESS);
        long phs287Written = Files.getLastModifiedTime(file("phs000287", "c1")).toMillis();
        // phs000287's source changes, but only phs000280 is rebuilt.
        demographic("phs000287", 2001, AGE, 70.0, null);
        jdbc.update("UPDATE consents SET consent_code = '1' WHERE hpds_id = 2 AND study_id = 'phs000280'");

        JobResult result = run("studies", "phs000280");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(lines(file("phs000280", "c1"))).containsExactlyInAnyOrder(row(1, SEX, "", "Female"), row(2, SEX, "", "Male"));
        assertThat(file("phs000280", "c2")).doesNotExist();
        assertThat(Files.getLastModifiedTime(file("phs000287", "c1")).toMillis()).isEqualTo(phs287Written);
        assertThat(lines(file("phs000287", "c1"))).containsExactly(row(4, SEX, "", "Female"));
    }

    @Test
    void leaves_the_studys_own_source_file_alone() throws IOException {
        loadedSource();
        participant(1, "1001", "phs000280", "1");
        Path own = out.resolve("phs000280/allConcepts/c2/phs000280_allConcepts_c2.csv");
        Files.createDirectories(own.getParent());
        Files.writeString(own, "own\n");
        Path staleDcc = file("phs000280", "c2");
        Files.writeString(staleDcc, "stale\n");
        demographic("phs000280", 1001, SEX, null, "Female");

        run("studies", "phs000280");

        assertThat(own).hasContent("own");
        assertThat(staleDcc).doesNotExist();
    }

    @Test
    void a_study_not_in_the_participant_db_is_left_unchanged_with_a_warning() throws IOException {
        loadedSource();
        Files.createDirectories(file("phs000287", "c1").getParent());
        Files.writeString(file("phs000287", "c1"), "kept\n");
        demographic("phs000287", 2001, SEX, null, "Female");

        JobResult result = run("studies", "phs000287");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        assertThat(file("phs000287", "c1")).hasContent("kept");
        assertThat(result.getOutputValidation().getIssues()).extracting(ValidationIssue::code).contains("NO_CONSENTS");
    }

    @Test
    void a_sweep_reports_accessions_it_did_not_harmonize_and_never_writes_excluded_studies() throws IOException {
        loadedSource();
        participant(1, "1001", "phs000280", "1");
        participant(5, "3001", "phs000289", "1");
        demographic("phs000280", 1001, SEX, null, "Female");
        demographic("phs000289", 3001, SEX, null, "Male");
        demographic("phs999999", 4001, SEX, null, "Male");

        JobResult result = run();

        assertThat(files()).containsExactly(file("phs000280", "c1"));
        assertThat(result.getMetrics().get("untargetedAccessions")).isEqualTo(Map.of("phs000289", 1L, "phs999999", 1L));
        // phs000287 is marked and ready but has no participants loaded.
        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
    }

    @Test
    void writes_the_data_dictionary_as_the_legacy_metadata_json() throws IOException {
        loadedSource();
        participant(1, "1001", "phs000280", "1");
        jdbc.update("INSERT INTO harmonized_dcc._metadata VALUES ('DCC Harmonized data set', 'sex', 'sex', 'categorical', ?, 'Sex')", SEX);
        Path metadata = tmp.resolve("metadata/");

        JobResult result = run("studies", "phs000280", "metadata-output", metadata + "/");

        assertThat(result.getMetrics().get("metadataUri")).isEqualTo(metadata.resolve("hrmn_metadata.json").toString());
        assertThat(Files.readString(metadata.resolve("hrmn_metadata.json")))
                .contains("\"name\":\"sex\"").contains("\"metadata\":{\"description\" : \"Sex\"}");
    }

    @Test
    void an_unloaded_source_is_a_config_error() {
        participant(1, "1001", "phs000280", "1");

        JobResult result = run("studies", "phs000280");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.CONFIG_ERROR);
        assertThat(result.getErrorMessage()).contains("harmonized-db-load");
    }

    @Test
    void a_data_set_missing_a_required_column_is_a_data_error() {
        loadedSource();
        jdbc.execute("CREATE TABLE harmonized_dcc.lipids (source_study_accession TEXT, concept_path TEXT, nval NUMERIC)");
        participant(1, "1001", "phs000280", "1");

        JobResult result = run("studies", "phs000280");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.DATA_ERROR);
        assertThat(result.getErrorMessage()).contains("lipids").contains("dbgap_subject_id");
    }
}

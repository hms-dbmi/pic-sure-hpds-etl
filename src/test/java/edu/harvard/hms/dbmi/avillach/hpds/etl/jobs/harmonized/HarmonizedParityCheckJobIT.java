package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.config.EtlProperties;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HarmonizedParityCheckJob} against a real Postgres: the legacy file uses other HPDS ids and
 * {@code \}-delimited paths, so concepts are matched by normalized path and participants by count.
 */
class HarmonizedParityCheckJobIT extends AbstractIntegrationTest {

    @Autowired
    private HarmonizedParityCheckJob job;
    @Autowired
    private JobExecutor executor;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EtlProperties properties;

    private Path tmp;
    private String previousManagedInputs;

    @BeforeEach
    void setUp() throws IOException {
        jdbc.execute("TRUNCATE TABLE participants, consents, samples");
        jdbc.execute("DROP SCHEMA IF EXISTS harmonized_dcc CASCADE");
        tmp = Files.createTempDirectory("parity-it");
        previousManagedInputs = properties.getManagedInputs().getUri();
        Path mi = tmp.resolve("managed_inputs.csv");
        Files.writeString(mi, "Study Abbreviated Name,Study Identifier,Data is ready to process,DCC Harmonized\n"
                + "FHS,phs000280,Yes,Yes\n", StandardCharsets.UTF_8);
        properties.getManagedInputs().setUri(mi.toString());

        jdbc.execute("CREATE SCHEMA harmonized_dcc");
        jdbc.execute("CREATE TABLE harmonized_dcc._load_state (dump_uri TEXT, version_id TEXT, loaded_at TIMESTAMPTZ DEFAULT now())");
        jdbc.update("INSERT INTO harmonized_dcc._load_state (dump_uri, version_id) VALUES ('s3://b/dcc.sql', 'v1')");
        jdbc.execute("CREATE TABLE harmonized_dcc.demographic (source_study_accession TEXT, dbgap_subject_id INTEGER, "
                + "concept_path TEXT, nval NUMERIC, tval TEXT)");
        for (int i = 1; i <= 3; i++) {
            jdbc.update("INSERT INTO participants (hpds_id, source_id, source) VALUES (?, ?, 'DBGap')", i, "100" + i);
            jdbc.update("INSERT INTO consents VALUES (?, 'phs000280', '1', 'HMB')", i);
        }
        insert(1001, "\\DCC Harmonized data set\\demographic\\sex\\", null, "Female");
        insert(1002, "\\DCC Harmonized data set\\demographic\\sex\\", null, "Male");
        insert(1001, "\\DCC Harmonized data set\\demographic\\age\\", 54.5, null);
    }

    @AfterEach
    void tearDown() {
        properties.getManagedInputs().setUri(previousManagedInputs);
        jdbc.execute("DROP SCHEMA IF EXISTS harmonized_dcc CASCADE");
    }

    private void insert(int subject, String path, Double nval, String tval) {
        jdbc.update("INSERT INTO harmonized_dcc.demographic VALUES ('phs000280', ?, ?, ?, ?)", subject, path, nval, tval);
    }

    private JobResult run(String legacy) throws IOException {
        Path file = tmp.resolve("HRMN_allConcepts.csv");
        Files.writeString(file, legacy, StandardCharsets.UTF_8);
        return executor.run(job, Map.of("harmonization", "dcc", "legacy", file.toString()), "parity-it");
    }

    @Test
    void matches_concepts_by_normalized_path_and_participants_by_count() throws IOException {
        JobResult result = run("""
                "501","\\DCC Harmonized data set\\demographic\\sex\\",,"Female","0"
                "502","\\DCC Harmonized data set\\demographic\\sex\\",,"Male","0"
                "501","\\DCC Harmonized data set\\demographic\\age\\","54.5",,"0"
                """);

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(result.getMetrics()).containsEntry("conceptsCompared", 2).containsEntry("legacyRows", 3L);
        assertThat(Files.readAllLines(Path.of(properties.getReports().getDir()).resolve("harmonized-parity-dcc.csv")))
                .hasSize(3).allMatch(l -> l.startsWith("concept_path") || l.contains(",MATCH,"));
    }

    @Test
    void lists_each_differing_concept() throws IOException {
        JobResult result = run("""
                "501","\\DCC Harmonized data set\\demographic\\sex\\",,"Female","0"
                "502","\\DCC Harmonized data set\\demographic\\sex\\",,"Female","0"
                "509","\\DCC Harmonized data set\\demographic\\age\\","60",,"0"
                "501","\\DCC Harmonized data set\\demographic\\age\\","54.5",,"0"
                "501","\\DCC Harmonized data set\\demographic\\race\\",,"White","0"
                """);

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        @SuppressWarnings("unchecked")
        Map<String, Object> differing = (Map<String, Object>) result.getMetrics().get("differingConcepts");
        assertThat(differing).containsOnlyKeys("µDCC Harmonized data setµdemographicµsexµ",
                "µDCC Harmonized data setµdemographicµageµ", "µDCC Harmonized data setµdemographicµraceµ");
        assertThat(differing.get("µDCC Harmonized data setµdemographicµsexµ").toString()).contains("textDistribution");
        assertThat(differing.get("µDCC Harmonized data setµdemographicµraceµ")).isEqualTo("ONLY_LEGACY");
    }

    @Test
    void an_empty_legacy_file_fails() throws IOException {
        JobResult result = run("");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getOutputValidation().getIssues()).extracting(i -> i.code()).isEqualTo(List.of("EMPTY_LEGACY"));
    }
}

package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AdapterTestSupport.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AdapterTestSupport.lines;
import static edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AdapterTestSupport.q;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The job end to end over an in-memory versioned source (so manifest rows carry real {@code s3://} URIs and version
 * ids) and a local output: the guards, what is pinned and checked, atomic output, and the exit codes. The data
 * expectations are in {@link AdapterVectorsTest}.
 */
class AdaptAllConceptsForCsvLoaderJobTest {

    private static final String BASE = "s3://bkt/data/";
    private static final String MANIFEST = BASE + "allConcepts_manifest.csv";
    private static final String C = "µ_consentsµ";
    private static final String SC0 = "µ_studies_consentsµphs000000µ";
    private static final String AGE0 = "µphs000000µdemoµageµ";
    private static final String AGE9 = "µphs999999µdemoµageµ";

    @TempDir
    Path tmp;
    Path out;
    Path reports;
    InMemoryVersionedObjectSource src;
    List<String> written;
    AdaptAllConceptsForCsvLoaderJob job;
    private final List<String[]> rows = new ArrayList<>();

    @BeforeEach
    void setUp() {
        out = tmp.resolve("out");
        reports = tmp.resolve("reports");
        src = new InMemoryVersionedObjectSource();
        written = new ArrayList<>();
        // records the order of uploads: split_manifest.json must be last
        IoResolver io = new IoResolver(null) {
            @Override
            public void writeOutputFile(String uri, Path file) {
                written.add(uri.substring(uri.lastIndexOf(out.toString()) + out.toString().length() + 1));
                super.writeOutputFile(uri, file);
            }
        };
        job = new AdaptAllConceptsForCsvLoaderJob(io, src, AdapterTestSupport.JSON);
        rows.clear();
    }

    // ------------------------------------------------------------------------------------------------ fixture

    /** Adds a file at {@code BASE + name} and a manifest row for it (the partition "global" for the global file). */
    String file(String partition, String name, String content) {
        String version = src.put(BASE + name, content);
        rows.add(new String[]{partition, BASE + name, version, InMemoryVersionedObjectSource.md5(content)});
        return version;
    }

    String publishManifest() {
        StringBuilder b = new StringBuilder("partition,s3_uri,version_id,last_updated,md5\n");
        for (String[] r : rows) {
            b.append(r[0]).append(',').append(r[1]).append(',').append(r[2]).append(",2026-01-01T00:00:00Z,").append(r[3]).append('\n');
        }
        src.put(MANIFEST, b.toString());
        return MANIFEST;
    }

    /** One study, one consent, patients 1 and 2. */
    void simple() {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(1, SC0, "", "TRUE", 0), q(2, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(2, AGE0, "41", "", 0)));
        publishManifest();
    }

    Outcome run(String... kv) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("manifest", MANIFEST);
        params.put("output", out.toString());
        for (int i = 0; i < kv.length; i += 2) {
            params.put(kv[i], kv[i + 1]);
        }
        return AdapterTestSupport.run(job, reports, params);
    }

    boolean outputIsEmpty() throws IOException {
        if (!Files.exists(out)) {
            return true;
        }
        try (Stream<Path> s = Files.walk(out)) {
            return s.noneMatch(Files::isRegularFile);
        }
    }

    // ------------------------------------------------------------------------------------------------ success

    @Test
    void adapts_a_dataset_uploads_the_partitions_first_and_the_split_manifest_last() throws IOException {
        simple();
        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(written.getLast()).isEqualTo("split_manifest.json");
        assertThat(written).containsExactly("phs000000.c1-allConcepts.csv", "global-allConcepts.csv", "report.json", "split_manifest.json");
        assertThat(AdapterTestSupport.outputRows(out)).containsExactlyInAnyOrder(
                q("global", 1, C, "", "phs000000.c1", ""), q("global", 1, SC0, "", "TRUE", ""),
                q("phs000000.c1", 1, AGE0, "40", "", ""), q("global", 2, C, "", "phs000000.c1", ""),
                q("phs000000.c1", 2, AGE0, "41", "", "")).doesNotHaveDuplicates();
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.at("/input/uri").asText()).isEqualTo(MANIFEST);
        assertThat(m.at("/input/versionId").asText()).isEqualTo("v1");
        assertThat(m.at("/input/md5").asText()).hasSize(32);
        assertThat(m.at("/input/rowCount").asInt()).isEqualTo(2);
        assertThat(m.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(m.at("/partitions/0/patients").asInt()).isEqualTo(2);
        assertThat(reports.resolve("adapt-allconcepts-csvloader-test-run-report.json")).exists();
        assertThat(o.result().getMetrics()).containsEntry("rowsWritten", 5L).containsEntry("balanced", true);
    }

    @Test
    void every_file_is_read_by_the_version_id_the_manifest_names_not_the_current_one() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        String v = file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        publishManifest();
        // a later overwrite of the same key (a re-merge) that the manifest does not describe
        src.put(BASE + "c1.csv", lines(q(1, AGE0, "99", "", 0)));

        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(v).isEqualTo("v1");
        assertThat(src.opened).contains(BASE + "c1.csv#v1").doesNotContain(BASE + "c1.csv#v2");
        assertThat(AdapterTestSupport.outputRows(out)).contains(q("phs000000.c1", 1, AGE0, "40", "", ""));
    }

    @Test
    void more_partitions_than_open_files_are_written_correctly() throws IOException {
        List<String> g = new ArrayList<>();
        for (int i = 1; i <= 70; i++) {
            g.add(q(i, C, "", "phs000000.c" + i, 0));
        }
        file("global", "global.csv", lines(g.toArray(String[]::new)));
        for (int i = 1; i <= 70; i++) {
            file("phs000000.c" + i, "c" + i + ".csv", lines(q(i, AGE0, i, "", 0)));
        }
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).hasSize(140);
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
    }

    @Test
    void studies_limits_the_partitions_and_drops_the_global_rows_of_the_others_as_dropped_not_rejected() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(2, C, "", "phs999999.c1", 0),
                q(2, "µ_studies_consentsµphs999999µ", "", "TRUE", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(2, AGE9, "41", "", 0)));
        publishManifest();

        Outcome o = run("studies", "phs000000");

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(Files.exists(out.resolve("phs999999.c1-allConcepts.csv"))).isFalse();
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rows/rejected").asInt()).isZero();
        assertThat(r.at("/droppedDetail/excludedStudy").asInt()).isEqualTo(2);
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(src.opened).noneMatch(s -> s.contains("d1.csv"));
        assertThat(r.at("/consentCodesSeen").toString()).isEqualTo("[\"1\"]");
    }

    @Test
    void a_rejected_row_within_the_allowed_fraction_is_reported_and_kept_out_of_the_data() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(1, AGE0, "nan", "", 0)));
        publishManifest();

        Outcome o = run("max-reject-fraction", "0.5");

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).hasSize(2);
        assertThat(Files.readAllLines(out.resolve("rejects/phs000000.c1.csv"))).hasSize(1)
                .allMatch(l -> l.startsWith("\"NUMERIC_NVAL\",2,"));
        assertThat(o.warnings()).anyMatch(w -> w.contains("1 row(s) rejected"));
    }

    // ------------------------------------------------------------------------------------------------ guards (exit 2)

    @Test
    void an_output_under_the_legacy_bucket_prefix_is_refused_before_anything_is_read() throws IOException {
        simple();
        Outcome o = run("output", "s3://bdc-etl-data-d0d6191/avillach-73-bdcatalyst-etl/general/adapted/");
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("OUTPUT_UNDER_MIRROR");
        assertThat(src.opened).isEmpty();
        o = run("output", "s3://avillach-73-bdcatalyst-etl/x/");
        assertThat(o.issueCodes()).contains("OUTPUT_UNDER_MIRROR");
    }

    @Test
    void a_non_empty_output_is_refused_before_anything_is_read() throws IOException {
        simple();
        Files.createDirectories(out);
        Files.writeString(out.resolve("old.csv"), "x");
        Outcome o = run();
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("OUTPUT_NOT_EMPTY");
        assertThat(src.opened).isEmpty();
        assertThat(Files.readString(out.resolve("old.csv"))).isEqualTo("x");
    }

    @Test
    void bad_parameters_are_refused() {
        simple();
        assertThat(run("max-reject-fraction", "1.5").issueCodes()).contains("BAD_MAX_REJECT_FRACTION");
        assertThat(run("max-reject-fraction", "abc").issueCodes()).contains("BAD_MAX_REJECT_FRACTION");
        assertThat(run("multi-study-ids", "merge").issueCodes()).contains("BAD_MULTI_STUDY_IDS");
        assertThat(run("zero-timestamps", "keep").issueCodes()).contains("BAD_ZERO_TIMESTAMPS");
        assertThat(run("studies", "phs 1").issueCodes()).contains("BAD_STUDY_ID");
        assertThat(run("allow-consent-codes", "a-b").issueCodes()).contains("BAD_CONSENT_CODE");
        assertThat(src.opened).isEmpty(); // none of the above read even the manifest
        assertThat(run("studies", "phs123456").issueCodes()).contains("STUDY_NOT_IN_MANIFEST");
        assertThat(src.opened).containsOnly(MANIFEST + "#v1"); // the manifest alone, no data file
    }

    @Test
    void missing_required_parameters_exit_2() {
        simple();
        Outcome o = AdapterTestSupport.run(job, reports, Map.of());
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("MISSING_PARAM");
    }

    @Test
    void manifest_refusals_exit_2_without_reading_any_data_file() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c0", 0)));
        file("phs000000.c0", "c0.csv", lines(q(1, AGE0, "40", "", 0)));
        publishManifest();
        Outcome o = run();
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).containsExactly("CONSENT_CODE_NOT_ALLOWED");
        assertThat(src.opened).containsExactly(MANIFEST + "#v1"); // only the manifest itself
        assertThat(outputIsEmpty()).isTrue();

        o = run("allow-consent-codes", "0");
        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.json(out.resolve("split_manifest.json")).at("/consentCodesSeen").toString()).isEqualTo("[\"0\"]");
    }

    @Test
    void an_s3_row_without_a_version_id_is_refused() throws IOException {
        src.put(MANIFEST, "partition,s3_uri,version_id,last_updated,md5\n"
                + "global," + BASE + "g.csv,,t," + "0".repeat(32) + "\n"
                + "phs000000.c1," + BASE + "c.csv,v1,t," + "0".repeat(32) + "\n");
        Outcome o = run();
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("MANIFEST_VERSION_MISSING");
    }

    @Test
    void a_missing_manifest_is_a_config_error_and_a_broken_one_a_validation_error() {
        assertThat(run().exit()).isEqualTo(ExitCode.CONFIG_ERROR.code());
        src.put(MANIFEST, "not,a,manifest\n");
        Outcome o = run();
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("MANIFEST_FORMAT");
    }

    // ------------------------------------------------------------------------------------------------ data failures (exit 3)

    @Test
    void an_md5_that_differs_from_the_manifest_fails_naming_the_partition_and_leaves_the_output_empty() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        rows.get(1)[3] = "f".repeat(32);
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("MD5_MISMATCH").contains("phs000000.c1");
        assertThat(outputIsEmpty()).isTrue();
        assertThat(written).isEmpty();
        assertThat(reports.resolve("adapt-allconcepts-csvloader-test-run-report.json")).exists();
    }

    @Test
    void a_global_file_whose_md5_differs_fails_naming_global() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        rows.get(0)[3] = "e".repeat(32);
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("MD5_MISMATCH: global");
    }

    @Test
    void a_manifest_that_moved_while_the_files_were_read_fails_and_publishes_nothing() throws IOException {
        simple();
        src.beforeOpen = opened -> {
            if (opened.contains("c1.csv")) {
                src.put(MANIFEST, "partition,s3_uri,version_id,last_updated,md5\n");
            }
        };

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("MANIFEST_CHANGED").contains("v1").contains("v2");
        assertThat(outputIsEmpty()).isTrue();
    }

    @Test
    void rejects_beyond_the_allowed_fraction_fail_after_writing_the_report_and_the_rejects_but_not_the_output() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(2147483648L, AGE0, "1", "", 0)));
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("REJECT_FRACTION_EXCEEDED").contains("BAD_PATIENT_ID=1");
        assertThat(outputIsEmpty()).isTrue();
        JsonNode report = AdapterTestSupport.json(reports.resolve("adapt-allconcepts-csvloader-test-run-report.json"));
        assertThat(report.at("/status").asText()).isEqualTo("failed");
        assertThat(report.at("/rejects/byCode/BAD_PATIENT_ID").asInt()).isEqualTo(1);
        assertThat(Files.readAllLines(reports.resolve("adapt-allconcepts-csvloader-test-run-rejects/phs000000.c1.csv"))).hasSize(1);
        assertThat(o.error().partialMetrics()).containsEntry("rowsRejected", 1L);
    }

    @Test
    void a_partition_that_ends_with_no_rows_fails() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs000000.c2", "c2.csv", lines(q(1, AGE0, "40", "", 0))); // patient 1 holds no c2 consent
        publishManifest();

        Outcome o = run("max-reject-fraction", "1");

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("EMPTY_PARTITION: phs000000.c2");
        assertThat(outputIsEmpty()).isTrue();
    }

    @Test
    void ids_that_are_not_patient_level_stop_the_run_in_copy_mode_and_any_multi_study_patient_in_refuse_mode() throws IOException {
        String subj = "µ_source_subject_idµ";
        file("global", "global.csv", lines(
                q(1, C, "", "phs000000.c1", 0), q(1, subj, "", "A", 0),
                q(1, C, "", "phs999999.c1", 0), q(1, subj, "", "B", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(1, AGE9, "41", "", 0)));
        publishManifest();

        Outcome copy = run();
        assertThat(copy.exit()).isEqualTo(3);
        assertThat(copy.message()).contains("ID_ROWS_NOT_PATIENT_LEVEL").contains("patient 1 is in 2 studies");
        assertThat(copy.message()).doesNotContain("\"A\"");
        assertThat(outputIsEmpty()).isTrue();

        Outcome refuse = run("multi-study-ids", "refuse");
        assertThat(refuse.exit()).isEqualTo(3);
        assertThat(refuse.message()).contains("MULTI_STUDY_PATIENTS");
    }

    @Test
    void patient_level_ids_of_a_multi_study_patient_are_written_once_to_the_global_partition() throws IOException {
        String subj = "µ_source_subject_idµ";
        file("global", "global.csv", lines(
                q(1, C, "", "phs000000.c1", 0), q(1, subj, "", "A", 0),
                q(1, C, "", "phs999999.c1", 0), q(1, subj, "", "A", 0), q(1, subj, "", "A", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(1, AGE9, "41", "", 0)));
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains(subj)).hasSize(1)
                .allMatch(r -> r.startsWith("\"global\","));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rows/globalCopies").asInt()).isZero();
        assertThat(r.at("/droppedDetail/mergedIdRows").asInt()).isEqualTo(1);    // the one expected repeat (two studies)
        assertThat(r.at("/droppedDetail/duplicateIdRows").asInt()).isEqualTo(1); // the third occurrence
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(r.at("/multiStudyPatients").asInt()).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------------ global partition

    @Test
    void the_global_partition_is_uploaded_after_the_study_partitions_and_before_the_split_manifest() throws IOException {
        simple();
        Outcome o = AdapterTestSupport.run(job, reports, Map.of("manifest", MANIFEST, "output", out.toString()));

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(written).containsExactly("phs000000.c1-allConcepts.csv", "global-allConcepts.csv", "report.json", "split_manifest.json");
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
        assertThat(o.result().getMetrics()).containsEntry("globals", "global").containsEntry("rowsInGlobalPartition", 3L)
                .containsEntry("balanced", true);
    }

    @Test
    void a_global_row_named_underscore_global_is_kept_under_that_name_in_the_outputs_and_the_rejects() throws IOException {
        file("_global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(1, SC0, "", "TRUE", 0), q(2, C, "", "phs000000.c1", 0),
                q(2, "µ_unknownµ", "", "x", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(2, AGE0, "41", "", 0)));
        publishManifest();

        Outcome o = run("max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(written).containsExactly("phs000000.c1-allConcepts.csv", "_global-allConcepts.csv", "rejects/_global.csv", "report.json",
                "split_manifest.json");
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
        assertThat(Files.readAllLines(out.resolve("_global-allConcepts.csv"))).hasSize(3);
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.at("/partitions/1/name").asText()).isEqualTo("_global");
        assertThat(m.at("/partitions/1/kind").asText()).isEqualTo("global");
        assertThat(m.at("/partitions/1/file").asText()).isEqualTo("_global-allConcepts.csv");
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/rejects/byFile/_global").asInt()).isEqualTo(1);
    }

    @Test
    void a_study_partition_may_hold_data_rows_only_but_needs_at_least_one() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(2, C, "", "phs999999.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs999999.c1", "d1.csv", lines()); // patient 2 has a consent and no data row
        publishManifest();

        // the consent row is in the global partition, so the partition has no data row, which the runner cannot load
        Outcome o = run();
        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("EMPTY_PARTITION: phs999999.c1 ended with 0 data rows");
        assertThat(Files.exists(out.resolve("split_manifest.json"))).isFalse();
    }

    @Test
    void a_study_partition_with_data_rows_holds_no_global_row() throws IOException {
        simple();

        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(Files.readAllLines(out.resolve("phs000000.c1-allConcepts.csv"))).containsExactly(q(1, AGE0, "40", "", ""), q(2, AGE0, "41", "", ""));
        assertThat(Files.readAllLines(out.resolve("global-allConcepts.csv"))).hasSize(3);
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.at("/partitions/0/rows").asInt()).isEqualTo(2);
        assertThat(m.at("/partitions/1/name").asText()).isEqualTo("global");
        assertThat(m.at("/partitions/1/rows").asInt()).isEqualTo(3);
        assertThat(m.at("/rows/globalCopies").asInt()).isZero();
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void the_rows_balance_with_rejects_drops_and_a_patient_in_two_studies() throws IOException {
        file("global", "global.csv", lines(
                q(1, C, "", "phs000000.c1", 0), q(1, C, "", "phs999999.c1", 0), q(1, SUBJ, "", "SUBJ", 0),
                q(1, "µ_studies_consentsµphs000000µ", "", "TRUE", 0), q(1, "µ_studies_consentsµphs999999µ", "", "TRUE", 0),
                q(3, C, "", "phs000000.c1", 0), q(3, SUBJ, "", "X", 0), q(9, SUBJ, "", "NOCONSENT", 0),
                q(9, "µ_unknownµ", "", "x", 0), q(3, C, "", "phs123456.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(3, AGE0, "x1", "", 0), q(3, AGE9, "1", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(1, AGE9, "41", "", 0)));
        publishManifest();
        identity(idRow(SUBJ, 1, "SUBJ", "phs000000"));

        Outcome r = run("identity-studies", IDENTITY, "max-reject-fraction", "1", "foreign-study-rows", "drop",
                "unmatched-consent-rows", "drop");
        assertThat(r.exit()).as(r.message()).isZero();
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(report.at("/global/balanced").asBoolean()).isTrue();
        assertThat(report.at("/rows/rejected").asInt()).isPositive();
        assertThat(report.at("/rows/dropped").asInt()).isPositive();
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
    }

    // ------------------------------------------------------------------------------------------------ identity report

    private static final String SUBJ = "µ_source_subject_idµ";
    private static final String SAMP = "µ_source_sample_idµ";
    private static final String IDENTITY = BASE + "identity.csv";
    private static final String IDENTITY_HEADER = "concept,hpds_id,value,study_count,study_ids";

    private static String idRow(String concept, int patient, String value, String studies) {
        return "\"" + concept + "\"," + patient + ",\"" + value + "\"," + studies.split(";").length + ",\"" + studies + "\"";
    }

    private String identity(String... rows) {
        return src.put(IDENTITY, IDENTITY_HEADER + "\n" + String.join("\n", rows) + "\n");
    }

    /** Patient 1 in phs000000.c1 and phs999999.c1; each id row written once, as the current generator does. */
    private void idsWrittenOnce() {
        file("global", "global.csv", lines(
                q(1, SAMP, "", "S0", 0), q(1, SUBJ, "", "SUBJ", 0), q(1, SAMP, "", "S9", 0),
                q(1, C, "", "phs000000.c1", 0), q(1, C, "", "phs999999.c1", 0),
                q(2, C, "", "phs000000.c1", 0), q(2, SUBJ, "", "ONLY0", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(2, AGE0, "41", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(1, AGE9, "41", "", 0)));
        publishManifest();
    }

    @Test
    void with_the_identity_report_each_id_row_goes_only_to_the_partitions_of_its_studies() throws IOException {
        idsWrittenOnce();
        String version = identity(idRow(SAMP, 1, "S0", "phs000000"), idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"),
                idRow(SAMP, 1, "S9", "phs999999"), idRow(SUBJ, 2, "ONLY0", "phs000000"));

        Outcome o = run("identity-studies", IDENTITY);

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains("S0")).containsExactly(q("global", 1, SAMP, "", "S0", ""));
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains("S9")).containsExactly(q("global", 1, SAMP, "", "S9", ""));
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains("\"SUBJ\"")).hasSize(1);
        // patient 2 is in one study: its id row is in the report, which decides for every patient
        assertThat(AdapterTestSupport.outputRows(out)).contains(q("global", 2, SUBJ, "", "ONLY0", ""));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(r.at("/rows/globalCopies").asInt()).isZero();
        assertThat(r.at("/identityStudies/versionId").asText()).isEqualTo(version);
        assertThat(r.at("/identityStudies/md5").asText()).isEqualTo(InMemoryVersionedObjectSource.md5(
                IDENTITY_HEADER + "\n" + String.join("\n", idRow(SAMP, 1, "S0", "phs000000"), idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"),
                        idRow(SAMP, 1, "S9", "phs999999"), idRow(SUBJ, 2, "ONLY0", "phs000000")) + "\n"));
        assertThat(r.at("/identityStudies/rowsRead").asInt()).isEqualTo(4);
        assertThat(r.at("/identityStudies/rowsKept").asInt()).isEqualTo(4);
        assertThat(o.warnings()).noneMatch(w -> w.contains("identity-studies"));
    }

    @Test
    void the_same_input_without_the_identity_report_stops_because_the_ids_are_not_once_per_study() throws IOException {
        idsWrittenOnce();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("ID_ROWS_NOT_PATIENT_LEVEL");
    }

    @Test
    void an_id_row_that_the_report_does_not_list_is_rejected_and_never_written() throws IOException {
        idsWrittenOnce();
        identity(idRow(SAMP, 1, "S0", "phs000000"), idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"), idRow(SUBJ, 2, "ONLY0", "phs000000"));

        Outcome strict = run("identity-studies", IDENTITY);
        assertThat(strict.exit()).isEqualTo(3);
        assertThat(strict.message()).contains("REJECT_FRACTION_EXCEEDED").contains("ID_ROW_NOT_IN_IDENTITY_STUDIES=1");

        Outcome o = run("identity-studies", IDENTITY, "max-reject-fraction", "0.5");
        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).noneMatch(r -> r.contains("S9"));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode/ID_ROW_NOT_IN_IDENTITY_STUDIES").asInt()).isEqualTo(1);
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void a_repeated_id_row_is_a_duplicate_when_the_report_says_it_is_written_once() throws IOException {
        file("global", "global.csv", lines(
                q(1, C, "", "phs000000.c1", 0), q(1, C, "", "phs999999.c1", 0),
                q(1, SUBJ, "", "SUBJ", 0), q(1, SUBJ, "", "SUBJ", 0), q(1, SUBJ, "", "SUBJ", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(1, AGE9, "41", "", 0)));
        publishManifest();
        identity(idRow(SUBJ, 1, "SUBJ", "phs000000"));

        Outcome o = run("identity-studies", IDENTITY);

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains(SUBJ)).containsExactly(q("global", 1, SUBJ, "", "SUBJ", ""));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/droppedDetail/duplicateIdRows").asInt()).isEqualTo(2);
        assertThat(r.at("/droppedDetail/mergedIdRows").asInt()).isZero();
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(o.warnings()).anyMatch(w -> w.contains("occur more often than once per study"));
    }

    @Test
    void a_study_the_report_lists_but_the_patient_does_not_hold_or_that_studies_left_out_drops_the_row() throws IOException {
        idsWrittenOnce();
        identity(idRow(SAMP, 1, "S0", "phs123456"), idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"), idRow(SAMP, 1, "S9", "phs999999"),
                idRow(SUBJ, 2, "ONLY0", "phs000000"));

        Outcome o = run("identity-studies", IDENTITY);
        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).noneMatch(r -> r.contains("\"S0\""));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/droppedDetail/studyNotHeld").asInt()).isEqualTo(1);
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();

        Path again = tmp.resolve("again");
        Outcome one = AdapterTestSupport.run(job, tmp.resolve("reports2"), Map.of("manifest", MANIFEST, "output", again.toString(),
                "identity-studies", IDENTITY, "studies", "phs000000"));
        assertThat(one.exit()).as(one.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(again)).noneMatch(x -> x.contains("\"S9\""));
        assertThat(AdapterTestSupport.json(again.resolve("report.json")).at("/droppedDetail/excludedStudy").asInt()).isPositive();
        assertThat(AdapterTestSupport.json(again.resolve("report.json")).at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void the_identity_report_is_read_by_the_version_pinned_at_the_start_and_must_not_move() throws IOException {
        idsWrittenOnce();
        identity(idRow(SAMP, 1, "S0", "phs000000"), idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"), idRow(SAMP, 1, "S9", "phs999999"),
                idRow(SUBJ, 2, "ONLY0", "phs000000"));
        src.beforeOpen = opened -> {
            if (opened.startsWith(IDENTITY)) {
                src.put(IDENTITY, IDENTITY_HEADER + "\n");
            }
        };

        Outcome o = run("identity-studies", IDENTITY);

        assertThat(src.opened).contains(IDENTITY + "#v1");
        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("IDENTITY_STUDIES_CHANGED").contains("v1").contains("v2");
        assertThat(outputIsEmpty()).isTrue();
    }

    @Test
    void an_identity_report_that_is_missing_or_not_in_the_documented_form_stops_the_run() throws IOException {
        idsWrittenOnce();

        Outcome missing = run("identity-studies", IDENTITY);
        assertThat(missing.exit()).isEqualTo(5);
        assertThat(missing.message()).contains("identity report does not exist");

        src.put(IDENTITY, "concept,hpds_id,value\n");
        Outcome header = run("identity-studies", IDENTITY);
        assertThat(header.exit()).isEqualTo(3);
        assertThat(header.message()).contains("IDENTITY_STUDIES_FORMAT").contains("header");

        src.put(IDENTITY, IDENTITY_HEADER + "\n\"" + SUBJ + "\",1,\"SUBJ\",3,\"phs000000;phs999999\"\n");
        Outcome count = run("identity-studies", IDENTITY);
        assertThat(count.exit()).isEqualTo(3);
        assertThat(count.message()).contains("IDENTITY_STUDIES_FORMAT").contains("study_count");

        src.put(IDENTITY, IDENTITY_HEADER + "\n\"x\",one,\"SUBJ\",1,\"phs000000\"\n");
        assertThat(run("identity-studies", IDENTITY).message()).contains("IDENTITY_STUDIES_FORMAT");
        assertThat(outputIsEmpty()).isTrue();
    }

    @Test
    void a_study_listed_twice_in_one_study_ids_is_a_format_error_and_the_order_of_studies_does_not_matter() throws IOException {
        idsWrittenOnce();

        src.put(IDENTITY, IDENTITY_HEADER + "\n\"" + SUBJ + "\",1,\"SUBJ\",2,\"phs000000;phs000000\"\n");
        Outcome twice = run("identity-studies", IDENTITY);
        assertThat(twice.exit()).isEqualTo(3);
        assertThat(twice.message()).contains("IDENTITY_STUDIES_FORMAT").contains("lists a study twice");

        // the same id row listed twice with the same studies in another order is one row, not a conflict
        identity(idRow(SAMP, 1, "S0", "phs000000"), idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"), idRow(SUBJ, 1, "SUBJ", "phs999999;phs000000"),
                idRow(SAMP, 1, "S9", "phs999999"), idRow(SUBJ, 2, "ONLY0", "phs000000"));
        Outcome o = run("identity-studies", IDENTITY);
        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/identityStudies/rowsKept").asInt()).isEqualTo(4);
    }

    @Test
    void without_the_identity_report_an_id_row_of_a_single_study_patient_is_counted_and_warned() throws IOException {
        String subj = "µ_source_subject_idµ";
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(1, subj, "", "A", 0), q(1, C, "", "phs999999.c0", 0),
                q(2, C, "", "phs000000.c1", 0), q(2, subj, "", "B", 0), q(3, C, "", "phs999999.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(2, AGE0, "41", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(3, AGE9, "41", "", 0)));
        publishManifest();

        Outcome o = run("unmatched-consent-rows", "drop");

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(o.warnings()).anyMatch(w -> w.startsWith("2 source-id row(s) were written without an identity report (0 of them"));
        JsonNode id = AdapterTestSupport.json(out.resolve("report.json")).get("identityStudies");
        assertThat(id.get("idRowsWrittenWithoutReport").asInt()).isEqualTo(2);
        assertThat(id.get("idRowsCopiedWithoutReport").asInt()).isZero();
    }

    @Test
    void without_the_identity_report_copying_patient_level_ids_is_reported_as_a_warning() throws IOException {
        String subj = "µ_source_subject_idµ";
        file("global", "global.csv", lines(
                q(1, C, "", "phs000000.c1", 0), q(1, subj, "", "A", 0),
                q(1, C, "", "phs999999.c1", 0), q(1, subj, "", "A", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        file("phs999999.c1", "d1.csv", lines(q(1, AGE9, "41", "", 0)));
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(o.warnings()).anyMatch(w -> w.startsWith("1 source-id row(s) were written without an identity report (1 of them of patients in several studies")
                && w.contains("no --identity-studies report was given"));
        JsonNode id = AdapterTestSupport.json(out.resolve("report.json")).get("identityStudies");
        assertThat(id.get("given").asBoolean()).isFalse();
        assertThat(id.get("idRowRouting").asText()).isEqualTo("global-partition");
        assertThat(id.get("idRowsCopiedWithoutReport").asInt()).isEqualTo(1);
        assertThat(id.get("idRowsWrittenWithoutReport").asInt()).isEqualTo(1);
        assertThat(id.get("warning").asText()).contains("no --identity-studies report was given");
        // and with the report given the copy note is gone (the id row that was written once per study is now a repeat, merged)
        Path again = tmp.resolve("again");
        identity(idRow(subj, 1, "A", "phs000000;phs999999"));
        Outcome with = AdapterTestSupport.run(job, tmp.resolve("reports2"), Map.of("manifest", MANIFEST, "output", again.toString(),
                "identity-studies", IDENTITY));
        assertThat(with.exit()).as(with.message()).isZero();
        assertThat(with.warnings()).noneMatch(w -> w.contains("--identity-studies"));
    }

    @Test
    void refuse_still_stops_on_a_patient_in_two_studies_when_the_report_is_given() throws IOException {
        idsWrittenOnce();
        identity(idRow(SUBJ, 1, "SUBJ", "phs000000;phs999999"));

        Outcome o = run("identity-studies", IDENTITY, "multi-study-ids", "refuse");

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("MULTI_STUDY_PATIENTS");
    }

    @Test
    void a_file_that_is_not_utf8_fails_as_a_data_error() throws IOException {
        // a source that serves invalid UTF-8 for c1.csv (a String cannot hold it)
        src = new InMemoryVersionedObjectSource() {
            @Override
            public java.io.InputStream open(String uri, String versionId) {
                java.io.InputStream in = super.open(uri, versionId);
                return uri.endsWith("c1.csv") ? new java.io.ByteArrayInputStream(new byte[]{'1', ',', (byte) 0xC3, (byte) 0x28, '\n'}) : in;
            }
        };
        job = new AdaptAllConceptsForCsvLoaderJob(new IoResolver(null), src, AdapterTestSupport.JSON);
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        rows.get(1)[3] = "0".repeat(32); // its md5 is irrelevant: the bytes are refused first
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("INVALID_UTF8").contains("phs000000.c1");
    }

    // ------------------------------------------------------------------------------------------------ added after review

    @Test
    void patient_counts_do_not_depend_on_how_large_the_ids_are() throws IOException {
        file("global", "global.csv", lines(q(Integer.MAX_VALUE, C, "", "phs000000.c1", 0), q(2_000_000_000, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(Integer.MAX_VALUE, AGE0, "40", "", 0), q(2_000_000_000, AGE0, "41", "", 0)));
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).as(o.message()).isZero();
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.at("/partitions/0/patients").asInt()).isEqualTo(2);
        assertThat(m.at("/partitions/0/rows").asInt()).isEqualTo(2);
        assertThat(m.at("/partitions/1/rows").asInt()).isEqualTo(2);
    }

    @Test
    void a_row_of_an_s3_manifest_that_is_not_an_s3_object_is_refused_naming_the_partition() {
        src.put(MANIFEST, "partition,s3_uri,version_id,last_updated,md5\n"
                + "global," + BASE + "g.csv,v1,t," + "0".repeat(32) + "\n"
                + "phs000000.c1,/mnt/other/c1.csv,,t," + "0".repeat(32) + "\n");
        Outcome o = run();
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("MANIFEST_BAD_URI");
        assertThat(((edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.ValidationFailedException) o.error()).report().getIssues())
                .anyMatch(i -> i.message().contains("phs000000.c1"));
    }

    @Test
    void a_pinned_version_that_no_longer_exists_is_a_data_error() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        rows.get(1)[2] = "v9";
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("VERSION_NOT_FOUND").contains("v9");
        assertThat(outputIsEmpty()).isTrue();
    }

    /** Serves c1.csv for a few bytes and then fails the way a dropped S3 connection does. */
    private static final class BreakingSource extends InMemoryVersionedObjectSource {
        @Override
        public java.io.InputStream open(String uri, String versionId) {
            java.io.InputStream real = super.open(uri, versionId);
            if (!uri.endsWith("c1.csv")) {
                return real;
            }
            return new java.io.InputStream() {
                int n;

                @Override
                public int read() throws IOException {
                    if (n++ > 5) {
                        throw new IOException("Connection reset");
                    }
                    return real.read();
                }
            };
        }
    }

    @Test
    void a_read_that_breaks_part_way_is_reported_as_a_read_failure_naming_the_object_with_the_failure_report_kept() throws IOException {
        src = new BreakingSource();
        job = new AdaptAllConceptsForCsvLoaderJob(new IoResolver(null), src, AdapterTestSupport.JSON);
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(1, AGE0, "41", "", 0)));
        publishManifest();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(4);
        assertThat(o.message()).contains("READ_FAILED").contains("phs000000.c1").contains(BASE + "c1.csv").contains("Connection reset");
        assertThat(outputIsEmpty()).isTrue();
        JsonNode report = AdapterTestSupport.json(reports.resolve("adapt-allconcepts-csvloader-test-run-report.json"));
        assertThat(report.at("/status").asText()).isEqualTo("failed");
        assertThat(report.at("/failures/0").asText()).contains("READ_FAILED");
    }

    /** Uploads and deletes through the local filesystem, failing the chosen upload and deletes. */
    private static final class FlakyIo extends IoResolver {
        int uploads;
        int failUpload;
        final java.util.Set<String> failDeleteOf = new java.util.HashSet<>();
        final List<String> deleted = new ArrayList<>();

        FlakyIo() {
            super(null);
        }

        @Override
        public void writeOutputFile(String uri, Path file) {
            if (++uploads == failUpload) {
                throw new edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.InfrastructureException("S3 is down: " + uri);
            }
            super.writeOutputFile(uri, file);
        }

        @Override
        public void delete(String uri) {
            if (failDeleteOf.stream().anyMatch(uri::endsWith)) {
                throw new edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.InfrastructureException("cannot delete " + uri);
            }
            deleted.add(uri);
            super.delete(uri);
        }
    }

    @Test
    void a_failed_upload_removes_what_was_already_written_and_exits_4_with_the_output_empty() throws IOException {
        FlakyIo io = new FlakyIo();
        io.failUpload = 4; // the partition files and report.json are in place; split_manifest.json fails
        job = new AdaptAllConceptsForCsvLoaderJob(io, src, AdapterTestSupport.JSON);
        simple();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(4);
        assertThat(o.message()).contains("S3 is down");
        assertThat(outputIsEmpty()).isTrue();
        assertThat(io.deleted).hasSize(4).anyMatch(u -> u.endsWith("phs000000.c1-allConcepts.csv")).anyMatch(u -> u.endsWith("global-allConcepts.csv"))
                .anyMatch(u -> u.endsWith("report.json"))
                .anyMatch(u -> u.endsWith("split_manifest.json"));
        assertThat(AdapterTestSupport.json(reports.resolve("adapt-allconcepts-csvloader-test-run-report.json")).at("/status").asText())
                .isEqualTo("failed");

        // and the retry Jenkins makes finds an empty output
        FlakyIo healthy = new FlakyIo();
        job = new AdaptAllConceptsForCsvLoaderJob(healthy, src, AdapterTestSupport.JSON);
        Outcome again = run();
        assertThat(again.exit()).as(again.message()).isZero();
    }

    @Test
    void a_failed_upload_whose_cleanup_also_fails_exits_3_naming_the_leftover_keys() throws IOException {
        FlakyIo io = new FlakyIo();
        io.failUpload = 3;
        io.failDeleteOf.add("phs000000.c1-allConcepts.csv");
        job = new AdaptAllConceptsForCsvLoaderJob(io, src, AdapterTestSupport.JSON);
        simple();

        Outcome o = run();

        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("PUBLISH_CLEANUP_FAILED").contains("NOT empty").contains("phs000000.c1-allConcepts.csv")
                .contains("S3 is down");
        assertThat(o.message()).doesNotContain("report.json]"); // the one that could be removed is not named as left over
        assertThat(Files.exists(out.resolve("phs000000.c1-allConcepts.csv"))).isTrue();
        assertThat(Files.exists(out.resolve("report.json"))).isFalse();
        assertThat(o.error().getSuppressed()).hasSize(1);
    }

    // ------------------------------------------------------------------------------------------------ stopgap drops

    private static final String AGE0B = "µphs000000µdemoµage2µ";
    private static final String NOTE0 = "µphs000000µdemoµnoteµ";

    /** One partition whose file holds 2 own rows, 3 rows under another study and one with an embedded line break. */
    void withForeignRows() {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(2, C, "", "phs000000.c0", 0), q(3, C, "", "phs000000.c0", 0),
                q(3, C, "", "phs999999.c0", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(1, AGE9, "41", "", 0), q(1, AGE9, "42", "", 0),
                q(1, "µphs123456µdemoµageµ", "43", "", 0), q(1, AGE0B, "44", "", 0), q(1, NOTE0, "", "line one\nline two", 0)));
        publishManifest();
    }

    /** The records of a rejects file: its lines that start one (a rejected record may itself span lines). */
    private static List<String> rejectRecords(Path file) throws IOException {
        return Files.readAllLines(file).stream().filter(l -> l.matches("^\"[A-Z_]+\",[0-9]+,.*")).toList();
    }

    @Test
    void by_default_foreign_study_rows_and_unmatched_consents_are_rejected_as_before() throws IOException {
        withForeignRows();

        Outcome o = run("max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isZero();
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode/STUDY_PARTITION_MISMATCH").asInt()).isEqualTo(3);
        assertThat(r.at("/rejects/byCode/CONSENT_NOT_IN_MANIFEST").asInt()).isEqualTo(3);
        assertThat(r.at("/rows/dropped").asInt()).isZero();
        assertThat(r.at("/options/foreignStudyRows").asText()).isEqualTo("reject");
        assertThat(r.at("/options/unmatchedConsentRows").asText()).isEqualTo("reject");
        assertThat(rejectRecords(out.resolve("rejects/phs000000.c1.csv"))).hasSize(4);
        assertThat(rejectRecords(out.resolve("rejects/global.csv"))).hasSize(3);
    }

    @Test
    void with_drop_the_foreign_rows_are_not_written_not_rejected_and_the_run_succeeds_with_warnings() throws IOException {
        withForeignRows();

        Outcome o = run("foreign-study-rows", "drop", "unmatched-consent-rows", "drop", "max-reject-fraction", "0.2");

        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        assertThat(AdapterTestSupport.outputRows(out)).containsExactlyInAnyOrder(q("global", 1, C, "", "phs000000.c1", ""),
                q("phs000000.c1", 1, AGE0, "40", "", ""), q("phs000000.c1", 1, AGE0B, "44", "", ""));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(r.at("/rows/input").asInt()).isEqualTo(10);
        assertThat(r.at("/rows/written").asInt()).isEqualTo(3);
        assertThat(r.at("/rows/rejected").asInt()).isEqualTo(1);
        assertThat(r.at("/rows/dropped").asInt()).isEqualTo(6);
        assertThat(r.at("/droppedDetail/foreignStudy").asInt()).isEqualTo(3);
        assertThat(r.at("/droppedDetail/consentNotInManifest").asInt()).isEqualTo(3);
        assertThat(r.at("/partitions/0/dropped/foreignStudy").asInt()).isEqualTo(3);
        assertThat(r.at("/partitions/0/foreignStudyNodes/phs999999").asInt()).isEqualTo(2);
        assertThat(r.at("/partitions/0/foreignStudyNodes/phs123456").asInt()).isEqualTo(1);
        assertThat(r.at("/global/consentsNotInManifest/phs000000.c0").asInt()).isEqualTo(2);
        assertThat(r.at("/rejects/byCode").toString()).isEqualTo("{\"EMBEDDED_LINE_BREAK\":1}");
        assertThat(o.warnings()).contains(
                "3 row(s) of phs000000.c1 under another study's tree dropped (first nodes: phs999999 (2), phs123456 (1)); "
                        + "--foreign-study-rows=drop, they are not loaded",
                "3 global _consents row(s) naming no partition of the manifest dropped (top consents: phs000000.c0 (2), "
                        + "phs999999.c0 (1)); --unmatched-consent-rows=drop");
        assertThat(rejectRecords(out.resolve("rejects/phs000000.c1.csv"))).hasSize(1).allMatch(l -> l.startsWith("\"EMBEDDED_LINE_BREAK\""));
        assertThat(Files.exists(out.resolve("rejects/global.csv"))).isFalse();
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
        assertThat(o.result().getMetrics()).containsEntry("rowsDroppedForeignStudy", 3L).containsEntry("rowsDroppedConsentNotInManifest", 3L);
    }

    @Test
    void foreign_study_drop_alone_leaves_unmatched_consents_rejected() throws IOException {
        withForeignRows();

        Outcome o = run("foreign-study-rows", "drop", "max-reject-fraction", "0.5");
        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode").toString()).isEqualTo("{\"CONSENT_NOT_IN_MANIFEST\":3,\"EMBEDDED_LINE_BREAK\":1}");
        assertThat(r.at("/droppedDetail/foreignStudy").asInt()).isEqualTo(3);
        assertThat(r.at("/droppedDetail/consentNotInManifest").asInt()).isZero();
    }

    @Test
    void unmatched_consent_drop_alone_leaves_the_foreign_rows_rejected() throws IOException {
        withForeignRows();

        Outcome o = run("unmatched-consent-rows", "drop", "max-reject-fraction", "0.5");
        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode").toString()).isEqualTo("{\"EMBEDDED_LINE_BREAK\":1,\"STUDY_PARTITION_MISMATCH\":3}");
        assertThat(r.at("/droppedDetail/consentNotInManifest").asInt()).isEqualTo(3);
        assertThat(r.at("/droppedDetail/foreignStudy").asInt()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).hasSize(3);
    }

    @Test
    void the_reject_fraction_does_not_count_dropped_rows() throws IOException {
        withForeignRows();
        // rejected by default: 7 of 10 rows; with both dropped only the one embedded line break remains, 1 of 10
        Outcome refused = run("max-reject-fraction", "0.5");
        assertThat(refused.exit()).isEqualTo(3);
        assertThat(refused.message()).contains("REJECT_FRACTION_EXCEEDED: 7 of 10");

        Outcome tight = run("foreign-study-rows", "drop", "unmatched-consent-rows", "drop", "max-reject-fraction", "0.05");
        assertThat(tight.exit()).isEqualTo(3);
        assertThat(tight.message()).contains("REJECT_FRACTION_EXCEEDED: 1 of 10").contains("EMBEDDED_LINE_BREAK=1");
        assertThat(outputIsEmpty()).isTrue();

        Outcome ok = run("foreign-study-rows", "drop", "unmatched-consent-rows", "drop", "max-reject-fraction", "0.1");
        assertThat(ok.exit()).as(ok.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
    }

    @Test
    void an_embedded_line_break_stays_a_reject_under_either_option_even_in_a_foreign_row() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(1, "µphs999999µdemoµnoteµ", "", "a\nb", 0)));
        publishManifest();

        Outcome o = run("foreign-study-rows", "drop", "unmatched-consent-rows", "drop", "max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code()); // the rejected row is itself a warning
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode").toString()).isEqualTo("{\"EMBEDDED_LINE_BREAK\":1}");
        assertThat(r.at("/rows/dropped").asInt()).isZero();
    }

    @Test
    void the_drop_options_accept_only_reject_or_drop() {
        simple();
        assertThat(run("foreign-study-rows", "ignore").issueCodes()).contains("BAD_FOREIGN_STUDY_ROWS");
        assertThat(run("unmatched-consent-rows", "true").issueCodes()).contains("BAD_UNMATCHED_CONSENT_ROWS");
        assertThat(src.opened).isEmpty();
        assertThat(run("foreign-study-rows", "reject", "unmatched-consent-rows", "reject").exit()).isZero();
    }

    @Test
    void many_distinct_foreign_nodes_are_capped_in_the_report_but_all_are_counted() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        List<String> data = new ArrayList<>();
        data.add(q(1, AGE0, "40", "", 0));
        for (int i = 0; i < Tally.MAX_DISTINCT + 5; i++) {
            data.add(q(1, "µs" + i + "µdemoµageµ", "1", "", 0));
        }
        file("phs000000.c1", "c1.csv", lines(data.toArray(String[]::new)));
        publishManifest();

        Outcome o = run("foreign-study-rows", "drop");

        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/droppedDetail/foreignStudy").asInt()).isEqualTo(Tally.MAX_DISTINCT + 5);
        assertThat(r.at("/partitions/0/foreignStudyNodes").size()).isEqualTo(Tally.MAX_DISTINCT + 1);
        assertThat(r.at("/partitions/0/foreignStudyNodes/(other)").asInt()).isEqualTo(5);
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
    }

    // ------------------------------------------------------------------------------------------------ shared roots

    private static final String HARM = "\\DCC Harmonized data set\\lab\\hgt\\";
    private static final String HARM_ROOT = "DCC Harmonized data set";

    /** Patient 1 holds phs000000.c1, patient 2 holds nothing; the partition has an own row and a harmonized row of each. */
    void withSharedRootRows() {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0), q(1, HARM, "170", "", 0), q(2, HARM, "171", "", 0),
                q(1, "µphs999999µdemoµageµ", "43", "", 0)));
        publishManifest();
    }

    @Test
    void without_shared_roots_a_harmonized_row_is_a_foreign_study_row() throws IOException {
        withSharedRootRows();

        Outcome o = run("foreign-study-rows", "drop", "max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/options/sharedRoots").isArray()).isTrue();
        assertThat(r.at("/options/sharedRoots").size()).isZero();
        assertThat(r.at("/droppedDetail/foreignStudy").asInt()).isEqualTo(3);
        assertThat(r.at("/partitions/0/foreignStudyNodes/" + HARM_ROOT).asInt()).isEqualTo(2);
        assertThat(r.at("/partitions/0/sharedRootRows").size()).isZero();
        assertThat(r.at("/sharedRootRows").size()).isZero();
        assertThat(r.at("/rows/written").asInt()).isEqualTo(2);
        assertThat(AdapterTestSupport.outputRows(out)).doesNotContain(q("phs000000.c1", 1, HARM, "170", "", ""));
    }

    @Test
    void a_shared_root_row_of_a_consented_patient_is_written_and_counted_per_root() throws IOException {
        withSharedRootRows();

        Outcome o = run("shared-roots", " " + HARM_ROOT + " ,Other Tree", "foreign-study-rows", "drop", "max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        assertThat(AdapterTestSupport.outputRows(out)).containsExactlyInAnyOrder(q("global", 1, C, "", "phs000000.c1", ""),
                q("phs000000.c1", 1, AGE0, "40", "", ""), q("phs000000.c1", 1, HARM, "170", "", ""));
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/options/sharedRoots").toString()).isEqualTo("[\"" + HARM_ROOT + "\",\"Other Tree\"]");
        assertThat(r.at("/partitions/0/sharedRootRows").toString()).isEqualTo("{\"" + HARM_ROOT + "\":1}");
        assertThat(r.at("/sharedRootRows").toString()).isEqualTo("{\"" + HARM_ROOT + "\":1}");
        assertThat(r.at("/rows/written").asInt()).isEqualTo(3); // the shared-root row counts as written, as any other
        assertThat(r.at("/partitions/0/rows").asInt()).isEqualTo(2);
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(r.at("/rejects/byCode").toString()).isEqualTo("{\"DATA_ROW_WITHOUT_CONSENT\":1}");
        assertThat(r.at("/droppedDetail/foreignStudy").asInt()).isEqualTo(1); // the phs999999 row stays foreign
        assertThat(r.at("/partitions/0/foreignStudyNodes").toString()).isEqualTo("{\"phs999999\":1}");
        assertThat(r.at("/partitions/0/patients").asInt()).isEqualTo(1);
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.at("/options/sharedRoots/0").asText()).isEqualTo(HARM_ROOT);
    }

    @Test
    void a_shared_root_row_of_a_patient_without_the_partitions_consent_is_still_rejected() throws IOException {
        withSharedRootRows();

        Outcome o = run("shared-roots", HARM_ROOT, "foreign-study-rows", "drop", "max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS.code());
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode/DATA_ROW_WITHOUT_CONSENT").asInt()).isEqualTo(1);
        assertThat(rejectRecords(out.resolve("rejects/phs000000.c1.csv"))).hasSize(1)
                .allMatch(l -> l.startsWith("\"DATA_ROW_WITHOUT_CONSENT\",") && l.contains("171"));
    }

    @Test
    void a_shared_root_does_not_change_the_global_file() throws IOException {
        file("global", "global.csv", lines(q(1, C, "", "phs000000.c1", 0), q(1, HARM, "170", "", 0)));
        file("phs000000.c1", "c1.csv", lines(q(1, AGE0, "40", "", 0)));
        publishManifest();

        Outcome o = run("shared-roots", HARM_ROOT, "max-reject-fraction", "1");

        assertThat(o.exit()).as(o.message()).isZero();
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rejects/byCode").toString()).isEqualTo("{\"UNKNOWN_GLOBAL_PATH\":1}");
        assertThat(r.at("/sharedRootRows").size()).isZero();
    }

    @Test
    void shared_roots_accept_no_empty_entry_and_no_reserved_name() {
        simple();
        assertThat(run("shared-roots", "a,,b").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(run("shared-roots", "a, ,b").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(run("shared-roots", "_consents").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(run("shared-roots", "a, _x").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(run("shared-roots", "phs999999").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(run("shared-roots", "Harmonized").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(run("shared-roots", "a b,Harmonized").issueCodes()).contains("BAD_SHARED_ROOTS");
        assertThat(src.opened).isEmpty();
        assertThat(run("shared-roots", "a b,c d").exit()).isZero();
    }
}

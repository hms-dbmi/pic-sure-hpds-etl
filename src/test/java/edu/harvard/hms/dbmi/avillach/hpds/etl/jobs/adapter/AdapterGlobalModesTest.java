package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AdapterTestSupport.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code --global-mode=split|global|both} over the vector v7 (the inputs of v6: ids written once and the identity report), one
 * expected output per mode, and the properties every mode shares: the rows balance, the runner's contract holds, and what is in the
 * partition {@code global} is each accepted global row once.
 */
class AdapterGlobalModesTest {

    @TempDir
    Path tmp;

    private static Path v7() throws URISyntaxException {
        return Path.of(AdapterGlobalModesTest.class.getResource("/adapter-vectors/v7/README.md").toURI()).getParent();
    }

    private Outcome run(Path inputs, Path out, Map<String, String> extra) throws URISyntaxException {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("manifest", inputs.resolve("allConcepts_manifest.csv").toString());
        params.put("output", out.toString());
        params.putAll(extra);
        return AdapterTestSupport.run(new AdaptAllConceptsForCsvLoaderJob(new IoResolver(null), new S3VersionedObjectSource(null),
                AdapterTestSupport.JSON), tmp.resolve("reports-" + out.getFileName()), params);
    }

    private Outcome runV7(String mode, Path out) throws URISyntaxException {
        Map<String, String> p = new LinkedHashMap<>();
        if (mode != null) {
            p.put("global-mode", mode);
        }
        p.put("identity-studies", v7().resolve("inputs/global_allconcepts_identity_studies.csv").toString());
        return run(v7().resolve("inputs"), out, p);
    }

    private void assertMode(String mode, Path out) throws Exception {
        Path expected = v7().resolve(mode);
        List<String> rows = Files.readAllLines(expected.resolve("expected-partitions.csv"), StandardCharsets.UTF_8).stream().sorted().toList();
        assertThat(AdapterTestSupport.outputRows(out)).as(mode + " rows").isEqualTo(rows);
        assertThat(AdapterTestSupport.contractProblems(out, !mode.equals("split"))).as(mode + " contract").isEmpty();
        JsonNode want = AdapterTestSupport.json(expected.resolve("expected-report.json"));
        assertThat(AdapterTestSupport.subset(want, AdapterTestSupport.json(out.resolve("split_manifest.json")))).as(mode + " split_manifest.json").isTrue();
        assertThat(AdapterTestSupport.subset(want, AdapterTestSupport.json(out.resolve("report.json")))).as(mode + " report.json").isTrue();
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/rows/balanced").asBoolean()).as(mode + " balanced").isTrue();
        assertThat(report.at("/global/balanced").asBoolean()).isTrue();
        for (JsonNode p : report.get("partitions")) {
            if (p.get("kind").asText().equals("study")) {
                assertThat(p.get("balanced").asBoolean()).isTrue();
            }
        }
    }

    @Test
    void split_gives_the_study_partitions_the_global_rows_of_their_patients_and_writes_no_global_partition() throws Exception {
        Path out = tmp.resolve("split");
        Outcome o = runV7("split", out);
        assertThat(o.exit()).as(o.message()).isZero();
        assertMode("split", out);
        assertThat(Files.exists(out.resolve("global-allConcepts.csv"))).isFalse();
        assertThat(AdapterTestSupport.json(out.resolve("split_manifest.json")).get("globals").asText()).isEqualTo("split");
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/globalPartition/written").asBoolean()).isFalse();
    }

    @Test
    void both_adds_the_global_partition_to_what_split_writes() throws Exception {
        Path out = tmp.resolve("both");
        Outcome o = runV7("both", out);
        assertThat(o.exit()).as(o.message()).isZero();
        assertMode("both", out);
        // the study partitions are exactly the split ones
        Path split = tmp.resolve("split");
        assertThat(runV7("split", split).exit()).isZero();
        for (String f : List.of("phs000000.c1", "phs999999.c1")) {
            assertThat(Files.readAllBytes(out.resolve(f + "-allConcepts.csv"))).isEqualTo(Files.readAllBytes(split.resolve(f + "-allConcepts.csv")));
        }
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.get("globals").asText()).isEqualTo("both");
        JsonNode g = m.get("partitions").get(2);
        assertThat(g.get("name").asText()).isEqualTo("global");
        assertThat(g.get("kind").asText()).isEqualTo("global");
        assertThat(g.get("file").asText()).isEqualTo("global-allConcepts.csv");
        assertThat(g.get("rows").asInt()).isEqualTo(18);
        assertThat(g.get("patients").asInt()).isEqualTo(3);
    }

    @Test
    void global_leaves_the_study_partitions_with_their_data_rows_only() throws Exception {
        Path out = tmp.resolve("global");
        Outcome o = runV7("global", out);
        assertThat(o.exit()).as(o.message()).isZero();
        assertMode("global", out);
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> !r.startsWith("\"global\",")).allMatch(r -> r.contains("demoµage") || r.contains("labµhb"));
    }

    @Test
    void the_default_is_both() throws Exception {
        Path out = tmp.resolve("default");
        Outcome o = runV7(null, out);
        assertThat(o.exit()).as(o.message()).isZero();
        assertMode("both", out);
        assertThat(AdapterTestSupport.json(out.resolve("split_manifest.json")).get("globals").asText()).isEqualTo("both");
    }

    @Test
    void the_global_partition_holds_each_accepted_global_row_once_in_the_form_the_study_partitions_use() throws Exception {
        Path out = tmp.resolve("both");
        assertThat(runV7("both", out).exit()).isZero();
        List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv"));
        List<String> input = Files.readAllLines(v7().resolve("inputs/global_AllConcepts.csv")).stream().map(l -> l.substring(0, l.length() - 3) + "\"\"").toList();
        assertThat(global).hasSameSizeAs(input).containsExactlyInAnyOrderElementsOf(input).doesNotHaveDuplicates();
        // the identity report decides which id rows reach the global partition, but a row that reaches it is written once whatever
        // its studies: SAMP-3-A and SAMP-3-B are both in it although each belongs to one of patient 3's studies
        assertThat(global).filteredOn(l -> l.contains("SAMP-3-")).hasSize(2);
    }

    @Test
    void global_mode_reads_the_identity_report_like_the_others_and_needs_it_to_exist() throws Exception {
        Path out = tmp.resolve("global");
        Outcome o = run(v7().resolve("inputs"), out, Map.of("global-mode", "global", "identity-studies", tmp.resolve("absent.csv").toString()));
        assertThat(o.exit()).isEqualTo(5);
        assertThat(o.message()).contains("identity report does not exist");

        Outcome ok = runV7("global", out);
        assertThat(ok.exit()).as(ok.message()).isZero();
        JsonNode id = AdapterTestSupport.json(out.resolve("report.json")).get("identityStudies");
        assertThat(id.get("given").asBoolean()).isTrue();
        assertThat(id.get("rowsKept").asInt()).isEqualTo(6);
        assertThat(id.get("idRowRouting").asText()).isEqualTo("by-study-ids");
        assertThat(AdapterTestSupport.json(out.resolve("split_manifest.json")).at("/identityStudies/md5").asText()).hasSize(32);
    }

    @Test
    void without_the_report_study_specific_ids_stop_every_mode_the_same_way() throws Exception {
        Path inputs = Path.of(AdapterGlobalModesTest.class.getResource("/adapter-vectors/v4/README.md").toURI()).getParent()
                .resolve("inputs-study-specific-ids");
        for (String mode : List.of("split", "both", "global")) {
            Outcome o = run(inputs, tmp.resolve("o-" + mode), Map.of("global-mode", mode));
            assertThat(o.exit()).as(mode).isEqualTo(3);
            assertThat(o.message()).contains("ID_ROWS_NOT_PATIENT_LEVEL");
        }
    }

    /**
     * Patient 1 holds phs000000.c1 and, in the global file, a consent of phs999999 that is no partition of the manifest (or one
     * that is rejected); patient 2 holds phs000000.c1 only; patient 3 holds both studies. The report names the study of every id row.
     */
    private Path leakInputs() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("leak-inputs"));
        String c = "\"µ_consentsµ\"";
        String subj = "\"µ_source_subject_idµ\"";
        Files.writeString(dir.resolve("global.csv"), String.join("\n",
                "\"1\"," + c + ",\"\",\"phs000000.c1\",\"0\"", "\"1\"," + c + ",\"\",\"phs999999.c0\",\"0\"",
                "\"1\"," + subj + ",\"\",\"A-ID-1\",\"0\"", "\"1\"," + subj + ",\"\",\"B-ID-1\",\"0\"",
                "\"2\"," + c + ",\"\",\"phs000000.c1\",\"0\"", "\"2\"," + subj + ",\"\",\"A-ID-2\",\"0\"",
                "\"3\"," + c + ",\"\",\"phs000000.c1\",\"0\"", "\"3\"," + c + ",\"\",\"phs999999.c1\",\"0\"",
                "\"3\"," + subj + ",\"\",\"A-ID-3\",\"0\"", "\"3\"," + subj + ",\"\",\"B-ID-3\",\"0\"", "") );
        Files.writeString(dir.resolve("a.csv"), String.join("\n", "\"1\",\"µphs000000µxµ\",\"1\",\"\",\"0\"",
                "\"2\",\"µphs000000µxµ\",\"1\",\"\",\"0\"", "\"3\",\"µphs000000µxµ\",\"1\",\"\",\"0\"", ""));
        Files.writeString(dir.resolve("b.csv"), String.join("\n", "\"3\",\"µphs999999µxµ\",\"1\",\"\",\"0\"", ""));
        Files.writeString(dir.resolve("identity.csv"), String.join("\n", "concept,hpds_id,value,study_count,study_ids",
                "\"µ_source_subject_idµ\",1,\"A-ID-1\",1,\"phs000000\"", "\"µ_source_subject_idµ\",1,\"B-ID-1\",1,\"phs999999\"",
                "\"µ_source_subject_idµ\",2,\"A-ID-2\",1,\"phs000000\"", "\"µ_source_subject_idµ\",3,\"A-ID-3\",1,\"phs000000\"",
                "\"µ_source_subject_idµ\",3,\"B-ID-3\",1,\"phs999999\"", ""));
        writeManifest(dir);
        return dir;
    }

    private static void writeManifest(Path dir) throws Exception {
        StringBuilder b = new StringBuilder("partition,s3_uri,version_id,last_updated,md5\n");
        for (String[] r : new String[][]{{"global", "global.csv"}, {"phs000000.c1", "a.csv"}, {"phs999999.c1", "b.csv"}}) {
            b.append(r[0]).append(',').append(r[1]).append(",,2026-01-01T00:00:00Z,")
                    .append(HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(Files.readAllBytes(dir.resolve(r[1]))))).append('\n');
        }
        Files.writeString(dir.resolve("allConcepts_manifest.csv"), b.toString());
    }

    @Test
    void with_the_report_an_id_of_a_study_the_patient_holds_no_partition_of_goes_to_no_study_partition() throws Exception {
        Path dir = leakInputs();
        for (String mode : List.of("split", "both", "global")) {
            Path out = tmp.resolve("leak-" + mode);
            Outcome o = run(dir, out, Map.of("global-mode", mode, "identity-studies", dir.resolve("identity.csv").toString(),
                    "max-reject-fraction", "1", "unmatched-consent-rows", "drop"));
            assertThat(o.exit()).as(mode + ": " + o.message()).isZero();
            List<String> rows = AdapterTestSupport.outputRows(out);
            // patient 1's B-only id is in no partition, the others are where their study is
            assertThat(rows).as(mode).noneMatch(r -> r.contains("B-ID-1"));
            assertThat(rows).as(mode).filteredOn(r -> r.contains("A-ID-1")).hasSize(mode.equals("split") ? 1 : mode.equals("both") ? 2 : 1)
                    .anyMatch(r -> r.startsWith(mode.equals("global") ? "\"global\"," : "\"phs000000.c1\","));
            assertThat(rows).as(mode).filteredOn(r -> r.contains("A-ID-3") && !r.startsWith("\"global\",")).allMatch(r -> r.startsWith("\"phs000000.c1\","));
            assertThat(rows).as(mode).filteredOn(r -> r.contains("B-ID-3") && !r.startsWith("\"global\",")).allMatch(r -> r.startsWith("\"phs999999.c1\","));
            JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
            assertThat(report.at("/droppedDetail/studyNotHeld").asInt()).as(mode).isEqualTo(1);
            assertThat(report.at("/rows/balanced").asBoolean()).as(mode).isTrue();
        }
    }

    @Test
    void with_the_report_an_id_of_a_patient_whose_other_consent_row_is_rejected_stays_out_of_the_study_it_is_not_in() throws Exception {
        Path dir = leakInputs();
        // patient 1's phs999999 consent is a numeric-valued row: rejected, so the patient holds phs000000.c1 only
        Files.writeString(dir.resolve("global.csv"), Files.readString(dir.resolve("global.csv"))
                .replace("\"µ_consentsµ\",\"\",\"phs999999.c0\"", "\"µ_consentsµ\",\"5\",\"phs999999.c1\""));
        writeManifest(dir);
        Path out = tmp.resolve("rejected");
        Outcome o = run(dir, out, Map.of("global-mode", "both", "identity-studies", dir.resolve("identity.csv").toString(),
                "max-reject-fraction", "1"));
        assertThat(o.exit()).as(o.message()).isZero();
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/rejects/byCode/NUMERIC_NVAL").asInt()).isEqualTo(1);
        assertThat(AdapterTestSupport.outputRows(out)).noneMatch(r -> r.contains("B-ID-1"));
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains("A-ID-1")).hasSize(2);
        assertThat(report.at("/droppedDetail/studyNotHeld").asInt()).isEqualTo(1);
    }

    @Test
    void the_global_partition_has_the_same_content_in_global_and_both_when_studies_leaves_a_study_out_and_ids_are_study_specific() throws Exception {
        Path dir = leakInputs();
        Map<String, String> base = Map.of("identity-studies", dir.resolve("identity.csv").toString(), "studies", "phs999999",
                "max-reject-fraction", "1", "unmatched-consent-rows", "drop");
        List<String> content = null;
        for (String mode : List.of("both", "global")) {
            Map<String, String> p = new LinkedHashMap<>(base);
            p.put("global-mode", mode);
            Path out = tmp.resolve("same-" + mode);
            Outcome o = run(dir, out, p);
            assertThat(o.exit()).as(mode + ": " + o.message()).isZero();
            List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv")).stream().sorted().toList();
            if (content == null) {
                content = global;
            } else {
                assertThat(global).as("global in global mode equals global in both mode").isEqualTo(content);
            }
            // only patient 3 holds phs999999.c1: A-ID-3 (a phs000000 id) and patients 1 and 2 are out of the phs999999 scope
            assertThat(global).as(mode).noneMatch(r -> r.contains("A-ID-3") || r.contains("A-ID-1") || r.contains("A-ID-2") || r.contains("B-ID-1"));
            assertThat(global).as(mode).anyMatch(r -> r.contains("B-ID-3"));
            assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/rows/balanced").asBoolean()).as(mode).isTrue();
        }
    }

    @Test
    void a_report_that_lists_an_id_row_twice_with_other_studies_stops_the_run_but_an_exact_repeat_is_read_once() throws Exception {
        Path dir = leakInputs();
        Path identity = dir.resolve("identity.csv");
        String original = Files.readString(identity);
        Files.writeString(identity, original + "\"µ_source_subject_idµ\",3,\"B-ID-3\",1,\"phs999999\"\n");
        Outcome same = run(dir, tmp.resolve("same"), Map.of("identity-studies", identity.toString(), "max-reject-fraction", "1",
                "unmatched-consent-rows", "drop"));
        assertThat(same.exit()).as(same.message()).isZero();
        assertThat(AdapterTestSupport.json(tmp.resolve("same/report.json")).at("/identityStudies/rowsKept").asInt()).isEqualTo(5);

        Files.writeString(identity, original + "\"µ_source_subject_idµ\",3,\"B-ID-3\",1,\"phs000000\"\n");
        for (String mode : List.of("split", "global")) {
            Outcome o = run(dir, tmp.resolve("conflict-" + mode), Map.of("global-mode", mode, "identity-studies", identity.toString(),
                    "max-reject-fraction", "1", "unmatched-consent-rows", "drop"));
            assertThat(o.exit()).as(mode).isEqualTo(3);
            assertThat(o.message()).contains("IDENTITY_STUDIES_CONFLICT").contains("patient 3");
        }
    }

    @Test
    void the_old_shape_ids_once_per_study_are_merged_to_one_row_in_the_global_partition() throws Exception {
        Path inputs = Path.of(AdapterGlobalModesTest.class.getResource("/adapter-vectors/v1/README.md").toURI()).getParent().resolve("inputs");
        Path out = tmp.resolve("o");
        Outcome o = run(inputs, out, Map.of("global-mode", "both"));
        assertThat(o.exit()).as(o.message()).isZero();
        // patient 3's SUBJ-3 and SAMP-3 occur twice in the global file (once per study) and are written once to global, twice to the studies
        assertThat(Files.readAllLines(out.resolve("global-allConcepts.csv"))).filteredOn(l -> l.contains("SUBJ-3") || l.contains("SAMP-3")).hasSize(2);
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(r.at("/droppedDetail/mergedIdRows").asInt()).isEqualTo(2);
        assertThat(r.at("/partitions/3/rows").asInt()).isEqualTo(Files.readAllLines(out.resolve("global-allConcepts.csv")).size());
    }

    @Test
    void studies_limits_the_global_partition_to_the_rows_that_would_reach_those_study_partitions() throws Exception {
        Path inputs = Path.of(AdapterGlobalModesTest.class.getResource("/adapter-vectors/v1/README.md").toURI()).getParent().resolve("inputs");
        Path out = tmp.resolve("o");
        Outcome o = run(inputs, out, Map.of("global-mode", "both", "studies", "phs999999"));
        assertThat(o.exit()).as(o.message()).isZero();
        List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv"));
        // patients 3 and 4 hold phs999999.c1; patient 3's phs000000 rows are left out, its ids stay (once)
        assertThat(global).noneMatch(l -> l.contains("phs000000.c1") || l.contains("\"1\",") || l.contains("\"2\","));
        assertThat(global).filteredOn(l -> l.contains("SUBJ-3")).hasSize(1);
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void a_bad_global_mode_is_refused_with_exit_2() throws Exception {
        Outcome o = run(v7().resolve("inputs"), tmp.resolve("o"), Map.of("global-mode", "all"));
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("BAD_GLOBAL_MODE");
        assertThat(Files.exists(tmp.resolve("o/split_manifest.json"))).isFalse();
    }

    @Test
    void the_expected_files_of_the_modes_are_pinned_by_their_sha256sums() throws Exception {
        List<String> sums = Files.readAllLines(v7().resolve("SHA256SUMS"));
        assertThat(sums.stream().map(l -> l.split("  ", 2)[1])).containsExactly("split/expected-partitions.csv", "split/expected-report.json",
                "both/expected-partitions.csv", "both/expected-report.json", "global/expected-partitions.csv", "global/expected-report.json");
        for (String line : sums) {
            String[] parts = line.split("  ", 2);
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(v7().resolve(parts[1])))))
                    .as(parts[1]).isEqualTo(parts[0]);
        }
    }

    @Test
    void the_report_names_the_mode_and_what_the_global_partition_got() throws Exception {
        Path out = tmp.resolve("both");
        assertThat(runV7("both", out).exit()).isZero();
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.get("globals").asText()).isEqualTo("both");
        JsonNode gp = r.get("globalPartition");
        assertThat(gp.get("written").asBoolean()).isTrue();
        assertThat(gp.get("rows").asInt()).isEqualTo(18);
        assertThat(gp.get("patients").asInt()).isEqualTo(3);
        ObjectNode partitionGlobal = (ObjectNode) r.get("partitions").get(2);
        assertThat(partitionGlobal.get("kind").asText()).isEqualTo("global");
    }
}

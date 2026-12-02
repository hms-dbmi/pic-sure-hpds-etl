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
 * The global layout over the vector v7 (the inputs of v6: ids written once and the identity report): the study partitions hold their
 * own data rows, every accepted global row is in the one global partition, named as the manifest names it ({@code global} or
 * {@code _global}); the rows balance and the runner's contract holds. Also the manifests that name the global partition wrongly.
 */
class AdapterGlobalLayoutTest {

    @TempDir
    Path tmp;

    private static Path v7() throws URISyntaxException {
        return Path.of(AdapterGlobalLayoutTest.class.getResource("/adapter-vectors/v7/README.md").toURI()).getParent();
    }

    private Outcome run(Path inputs, Path out, Map<String, String> extra) throws URISyntaxException {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("manifest", inputs.resolve("allConcepts_manifest.csv").toString());
        params.put("output", out.toString());
        params.putAll(extra);
        return AdapterTestSupport.run(new AdaptAllConceptsForCsvLoaderJob(new IoResolver(null), new S3VersionedObjectSource(null),
                AdapterTestSupport.JSON), tmp.resolve("reports-" + out.getFileName()), params);
    }

    private Outcome runV7(Path out) throws URISyntaxException {
        return run(v7().resolve("inputs"), out, Map.of("identity-studies", v7().resolve("inputs/global_allconcepts_identity_studies.csv").toString()));
    }

    private void assertLayout(Path out, String globalName) throws Exception {
        Path expected = v7().resolve("global");
        List<String> rows = Files.readAllLines(expected.resolve("expected-partitions.csv"), StandardCharsets.UTF_8).stream()
                .map(r -> r.startsWith("\"global\",") ? "\"" + globalName + "\"," + r.substring("\"global\",".length()) : r).sorted().toList();
        assertThat(AdapterTestSupport.outputRows(out)).as("rows").isEqualTo(rows);
        assertThat(AdapterTestSupport.contractProblems(out)).as("contract").isEmpty();
        JsonNode want = AdapterTestSupport.json(expected.resolve("expected-report.json")).deepCopy();
        for (JsonNode p : want.get("partitions")) {
            if (p.get("kind").asText().equals("global")) {
                ((ObjectNode) p).put("name", globalName).put("file", globalName + "-allConcepts.csv");
            }
        }
        assertThat(AdapterTestSupport.subset(want, AdapterTestSupport.json(out.resolve("split_manifest.json")))).as("split_manifest.json").isTrue();
        assertThat(AdapterTestSupport.subset(want, AdapterTestSupport.json(out.resolve("report.json")))).as("report.json").isTrue();
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/rows/balanced").asBoolean()).as("balanced").isTrue();
        assertThat(report.at("/global/balanced").asBoolean()).isTrue();
        for (JsonNode p : report.get("partitions")) {
            if (p.get("kind").asText().equals("study")) {
                assertThat(p.get("balanced").asBoolean()).isTrue();
            }
        }
    }

    @Test
    void the_study_partitions_hold_their_data_rows_only_and_the_global_partition_the_global_rows() throws Exception {
        Path out = tmp.resolve("global");
        Outcome o = runV7(out);
        assertThat(o.exit()).as(o.message()).isZero();
        assertLayout(out, "global");
        assertThat(AdapterTestSupport.json(out.resolve("split_manifest.json")).get("globals").asText()).isEqualTo("global");
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/globalPartition/written").asBoolean()).isTrue();
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> !r.startsWith("\"global\",")).allMatch(r -> r.contains("demoµage") || r.contains("labµhb"));
    }

    @Test
    void a_manifest_that_names_the_global_partition_underscore_global_gets_a_partition_of_that_name_end_to_end() throws Exception {
        Path inputs = renamedManifest(tmp.resolve("inputs-underscore"), m -> m.replace("\nglobal,", "\n_global,"));
        Path out = tmp.resolve("underscore");
        Outcome o = run(inputs, out, Map.of("identity-studies", inputs.resolve("global_allconcepts_identity_studies.csv").toString()));
        assertThat(o.exit()).as(o.message()).isZero();
        assertLayout(out, "_global");
        assertThat(out.resolve("_global-allConcepts.csv")).exists();
        assertThat(out.resolve("global-allConcepts.csv")).doesNotExist();
        JsonNode m = AdapterTestSupport.json(out.resolve("split_manifest.json"));
        assertThat(m.get("partitions").findValues("name")).extracting(JsonNode::asText).containsExactly("phs000000.c1", "phs999999.c1", "_global");
        assertThat(m.get("partitions").get(2).get("kind").asText()).isEqualTo("global");
        assertThat(m.get("partitions").get(2).get("file").asText()).isEqualTo("_global-allConcepts.csv");
    }

    /** A copy of the v7 inputs whose manifest is {@code edit} of the original. */
    private Path renamedManifest(Path dir, java.util.function.UnaryOperator<String> edit) throws Exception {
        Files.createDirectories(dir);
        try (var files = Files.list(v7().resolve("inputs"))) {
            for (Path f : (Iterable<Path>) files::iterator) {
                Files.copy(f, dir.resolve(f.getFileName()));
            }
        }
        Path manifest = dir.resolve("allConcepts_manifest.csv");
        Files.writeString(manifest, edit.apply(Files.readString(manifest)));
        return dir;
    }

    @Test
    void other_spellings_of_the_global_partition_and_study_names_with_a_leading_underscore_are_refused() throws Exception {
        for (String bad : List.of("Global", "_GLOBAL", "__global", "_Global", "GLOBAL")) {
            Path inputs = renamedManifest(tmp.resolve("bad-" + bad.length() + bad.hashCode()), m -> m.replace("\nglobal,", "\n" + bad + ","));
            Outcome o = run(inputs, tmp.resolve("o-" + bad.length() + bad.hashCode()), Map.of());
            assertThat(o.exit()).as(bad).isEqualTo(2);
            assertThat(o.issueCodes()).as(bad).contains("BAD_PARTITION_NAME", "GLOBAL_ROW_MISSING");
            assertThat(tmp.resolve("o-" + bad.length() + bad.hashCode()).resolve("split_manifest.json")).doesNotExist();
        }
        Path inputs = renamedManifest(tmp.resolve("bad-study"), m -> m.replace("\nphs000000.c1,", "\n_phs000000.c1,"));
        Outcome o = run(inputs, tmp.resolve("o-study"), Map.of());
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("BAD_PARTITION_NAME");
    }

    @Test
    void a_manifest_with_both_global_names_or_with_none_is_refused() throws Exception {
        Path both = renamedManifest(tmp.resolve("both"), m -> m + m.lines().filter(l -> l.startsWith("global,")).findFirst().orElseThrow()
                .replace("global,", "_global,") + "\n");
        Outcome o = run(both, tmp.resolve("o-both"), Map.of());
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("TWO_GLOBAL_PARTITIONS");
        assertThat(o.message() + o.issueCodes()).doesNotContain("GLOBAL_ROW_MISSING");

        Path none = renamedManifest(tmp.resolve("none"), m -> m.lines().filter(l -> !l.startsWith("global,")).map(l -> l + "\n")
                .collect(java.util.stream.Collectors.joining()));
        Outcome n = run(none, tmp.resolve("o-none"), Map.of());
        assertThat(n.exit()).isEqualTo(2);
        assertThat(n.issueCodes()).contains("GLOBAL_ROW_MISSING");
    }

    @Test
    void the_global_name_is_the_only_way_to_say_global_even_case_insensitively_duplicated() throws Exception {
        Path inputs = renamedManifest(tmp.resolve("dup"), m -> m + m.lines().filter(l -> l.startsWith("global,")).findFirst().orElseThrow()
                .replace("global,", "GLOBAL,") + "\n");
        Outcome o = run(inputs, tmp.resolve("o-dup"), Map.of());
        assertThat(o.exit()).isEqualTo(2);
        assertThat(o.issueCodes()).contains("DUPLICATE_PARTITION");
    }

    @Test
    void the_global_partition_holds_each_accepted_global_row_once_in_the_form_the_study_partitions_use() throws Exception {
        Path out = tmp.resolve("global");
        assertThat(runV7(out).exit()).isZero();
        List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv"));
        List<String> input = Files.readAllLines(v7().resolve("inputs/global_AllConcepts.csv")).stream().map(l -> l.substring(0, l.length() - 3) + "\"\"").toList();
        assertThat(global).hasSameSizeAs(input).containsExactlyInAnyOrderElementsOf(input).doesNotHaveDuplicates();
        // the identity report decides which id rows reach the global partition, but a row that reaches it is written once whatever
        // its studies: SAMP-3-A and SAMP-3-B are both in it although each belongs to one of patient 3's studies
        assertThat(global).filteredOn(l -> l.contains("SAMP-3-")).hasSize(2);
    }

    @Test
    void the_identity_report_must_exist_and_is_recorded() throws Exception {
        Path out = tmp.resolve("global");
        Outcome o = run(v7().resolve("inputs"), out, Map.of("identity-studies", tmp.resolve("absent.csv").toString()));
        assertThat(o.exit()).isEqualTo(5);
        assertThat(o.message()).contains("identity report does not exist");

        Outcome ok = runV7(out);
        assertThat(ok.exit()).as(ok.message()).isZero();
        JsonNode id = AdapterTestSupport.json(out.resolve("report.json")).get("identityStudies");
        assertThat(id.get("given").asBoolean()).isTrue();
        assertThat(id.get("rowsKept").asInt()).isEqualTo(6);
        assertThat(id.get("idRowRouting").asText()).isEqualTo("by-study-ids");
        assertThat(AdapterTestSupport.json(out.resolve("split_manifest.json")).at("/identityStudies/md5").asText()).hasSize(32);
    }

    @Test
    void without_the_report_study_specific_ids_stop_the_run() throws Exception {
        Path inputs = Path.of(AdapterGlobalLayoutTest.class.getResource("/adapter-vectors/v4/README.md").toURI()).getParent()
                .resolve("inputs-study-specific-ids");
        Outcome o = run(inputs, tmp.resolve("o"), Map.of());
        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("ID_ROWS_NOT_PATIENT_LEVEL");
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
    void with_the_report_an_id_of_a_study_the_patient_holds_no_partition_of_goes_to_no_partition() throws Exception {
        Path dir = leakInputs();
        Path out = tmp.resolve("leak");
        Outcome o = run(dir, out, Map.of("identity-studies", dir.resolve("identity.csv").toString(),
                "max-reject-fraction", "1", "unmatched-consent-rows", "drop"));
        assertThat(o.exit()).as(o.message()).isZero();
        List<String> rows = AdapterTestSupport.outputRows(out);
        // patient 1's B-only id is in no partition; each other id is once, in the global partition
        assertThat(rows).noneMatch(r -> r.contains("B-ID-1"));
        for (String id : List.of("A-ID-1", "A-ID-2", "A-ID-3", "B-ID-3")) {
            assertThat(rows).as(id).filteredOn(r -> r.contains(id)).hasSize(1).allMatch(r -> r.startsWith("\"global\","));
        }
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/droppedDetail/studyNotHeld").asInt()).isEqualTo(1);
        assertThat(report.at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void with_the_report_an_id_of_a_patient_whose_other_consent_row_is_rejected_stays_out_of_the_study_it_is_not_in() throws Exception {
        Path dir = leakInputs();
        // patient 1's phs999999 consent is a numeric-valued row: rejected, so the patient holds phs000000.c1 only
        Files.writeString(dir.resolve("global.csv"), Files.readString(dir.resolve("global.csv"))
                .replace("\"µ_consentsµ\",\"\",\"phs999999.c0\"", "\"µ_consentsµ\",\"5\",\"phs999999.c1\""));
        writeManifest(dir);
        Path out = tmp.resolve("rejected");
        Outcome o = run(dir, out, Map.of("identity-studies", dir.resolve("identity.csv").toString(),
                "max-reject-fraction", "1"));
        assertThat(o.exit()).as(o.message()).isZero();
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/rejects/byCode/NUMERIC_NVAL").asInt()).isEqualTo(1);
        assertThat(AdapterTestSupport.outputRows(out)).noneMatch(r -> r.contains("B-ID-1"));
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains("A-ID-1")).hasSize(1);
        assertThat(report.at("/droppedDetail/studyNotHeld").asInt()).isEqualTo(1);
    }

    /**
     * Patient 1 holds phs000000.c1, patient 3 phs999999.c1; patient 2 has no {@code _consents} row. Each has a root
     * {@code _studies_consents} row; patient 3 also has one written in the wrong case.
     */
    private Path rootInputs() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("root-inputs"));
        String c = "\"µ_consentsµ\"";
        String root = "\"µ_studies_consentsµ\"";
        Files.writeString(dir.resolve("global.csv"), String.join("\n",
                "\"1\"," + c + ",\"\",\"phs000000.c1\",\"0\"", "\"1\"," + root + ",\"\",\"TRUE\",\"0\"",
                "\"2\"," + root + ",\"\",\"TRUE\",\"0\"",
                "\"3\"," + c + ",\"\",\"phs999999.c1\",\"0\"", "\"3\"," + root + ",\"\",\"TRUE\",\"0\"",
                "\"3\",\"µ_STUDIES_CONSENTSµ\",\"\",\"TRUE\",\"0\"", ""));
        Files.writeString(dir.resolve("a.csv"), "\"1\",\"µphs000000µxµ\",\"1\",\"\",\"0\"\n");
        Files.writeString(dir.resolve("b.csv"), "\"3\",\"µphs999999µxµ\",\"1\",\"\",\"0\"\n");
        writeManifest(dir);
        return dir;
    }

    @Test
    void the_root_studies_consents_row_of_a_patient_with_a_consent_is_written_once_to_the_global_partition() throws Exception {
        Path dir = rootInputs();
        Path out = tmp.resolve("root");
        Outcome o = run(dir, out, Map.of("max-reject-fraction", "1"));
        assertThat(o.exit()).as(o.message()).isZero();
        List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv"));
        assertThat(global).filteredOn(r -> r.contains("µ_studies_consentsµ")).containsExactlyInAnyOrder(
                "\"1\",\"µ_studies_consentsµ\",\"\",\"TRUE\",\"\"", "\"3\",\"µ_studies_consentsµ\",\"\",\"TRUE\",\"\"");
        assertThat(AdapterTestSupport.outputRows(out)).filteredOn(r -> r.contains("µ_studies_consentsµ")).hasSize(2)
                .allMatch(r -> r.startsWith("\"global\","));
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/globalPartition/studiesConsentsRootRows").asInt()).isEqualTo(2);
        assertThat(report.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(AdapterTestSupport.contractProblems(out)).isEmpty();
    }

    @Test
    void the_root_studies_consents_row_of_a_patient_with_no_consent_is_dropped_and_counted() throws Exception {
        Path dir = rootInputs();
        Path out = tmp.resolve("root-noconsent");
        Outcome o = run(dir, out, Map.of("max-reject-fraction", "1"));
        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(AdapterTestSupport.outputRows(out)).noneMatch(r -> r.startsWith("\"global\",\"2\","));
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/droppedDetail/globalNoConsent").asInt()).isEqualTo(1);
        assertThat(report.at("/rejects/byCode/UNKNOWN_GLOBAL_PATH").asInt()).isZero();
    }

    @Test
    void the_root_studies_consents_row_in_the_wrong_case_is_rejected_as_non_canonical() throws Exception {
        Path dir = rootInputs();
        Path out = tmp.resolve("root-case");
        Outcome o = run(dir, out, Map.of("max-reject-fraction", "1"));
        assertThat(o.exit()).as(o.message()).isZero();
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/rejects/byCode/NON_CANONICAL_PATH").asInt()).isEqualTo(1);
        assertThat(AdapterTestSupport.outputRows(out)).noneMatch(r -> r.contains("µ_STUDIES_CONSENTSµ"));
    }

    @Test
    void with_studies_the_root_studies_consents_row_of_a_patient_only_in_studies_left_out_is_dropped() throws Exception {
        Path dir = rootInputs();
        Path out = tmp.resolve("root-scope");
        Outcome o = run(dir, out, Map.of("studies", "phs999999", "max-reject-fraction", "1"));
        assertThat(o.exit()).as(o.message()).isZero();
        assertThat(Files.readAllLines(out.resolve("global-allConcepts.csv"))).filteredOn(r -> r.contains("µ_studies_consentsµ"))
                .containsExactly("\"3\",\"µ_studies_consentsµ\",\"\",\"TRUE\",\"\"");
        JsonNode report = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(report.at("/globalPartition/studiesConsentsRootRows").asInt()).isEqualTo(1);
        assertThat(report.at("/droppedDetail/excludedStudy").asInt()).isEqualTo(2);
        assertThat(report.at("/droppedDetail/globalNoConsent").asInt()).isEqualTo(1);
        assertThat(report.at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void with_studies_the_global_partition_holds_only_the_rows_of_the_studies_in_scope() throws Exception {
        Path dir = leakInputs();
        Path out = tmp.resolve("scope");
        Outcome o = run(dir, out, Map.of("identity-studies", dir.resolve("identity.csv").toString(), "studies", "phs999999",
                "max-reject-fraction", "1", "unmatched-consent-rows", "drop"));
        assertThat(o.exit()).as(o.message()).isZero();
        List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv"));
        // only patient 3 holds phs999999.c1: A-ID-3 (a phs000000 id) and patients 1 and 2 are out of the phs999999 scope
        assertThat(global).noneMatch(r -> r.contains("A-ID-3") || r.contains("A-ID-1") || r.contains("A-ID-2") || r.contains("B-ID-1"));
        assertThat(global).anyMatch(r -> r.contains("B-ID-3"));
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/rows/balanced").asBoolean()).isTrue();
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
        Outcome o = run(dir, tmp.resolve("conflict"), Map.of("identity-studies", identity.toString(),
                "max-reject-fraction", "1", "unmatched-consent-rows", "drop"));
        assertThat(o.exit()).isEqualTo(3);
        assertThat(o.message()).contains("IDENTITY_STUDIES_CONFLICT").contains("patient 3");
    }

    @Test
    void the_old_shape_ids_once_per_study_are_merged_to_one_row_in_the_global_partition() throws Exception {
        Path inputs = Path.of(AdapterGlobalLayoutTest.class.getResource("/adapter-vectors/v1/README.md").toURI()).getParent().resolve("inputs");
        Path out = tmp.resolve("o");
        Outcome o = run(inputs, out, Map.of());
        assertThat(o.exit()).as(o.message()).isZero();
        // patient 3's SUBJ-3 and SAMP-3 occur twice in the global file (once per study) and are written once to the global partition
        assertThat(Files.readAllLines(out.resolve("global-allConcepts.csv"))).filteredOn(l -> l.contains("SUBJ-3") || l.contains("SAMP-3")).hasSize(2);
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.at("/rows/balanced").asBoolean()).isTrue();
        assertThat(r.at("/droppedDetail/mergedIdRows").asInt()).isEqualTo(2);
        assertThat(r.at("/partitions/3/rows").asInt()).isEqualTo(Files.readAllLines(out.resolve("global-allConcepts.csv")).size());
    }

    @Test
    void studies_limits_the_global_partition_to_the_rows_that_would_reach_those_study_partitions() throws Exception {
        Path inputs = Path.of(AdapterGlobalLayoutTest.class.getResource("/adapter-vectors/v1/README.md").toURI()).getParent().resolve("inputs");
        Path out = tmp.resolve("o");
        Outcome o = run(inputs, out, Map.of("studies", "phs999999"));
        assertThat(o.exit()).as(o.message()).isZero();
        List<String> global = Files.readAllLines(out.resolve("global-allConcepts.csv"));
        // patients 3 and 4 hold phs999999.c1; patient 3's phs000000 rows are left out, its ids stay (once)
        assertThat(global).noneMatch(l -> l.contains("phs000000.c1") || l.contains("\"1\",") || l.contains("\"2\","));
        assertThat(global).filteredOn(l -> l.contains("SUBJ-3")).hasSize(1);
        assertThat(AdapterTestSupport.json(out.resolve("report.json")).at("/rows/balanced").asBoolean()).isTrue();
    }

    @Test
    void the_expected_files_are_pinned_by_their_sha256sums() throws Exception {
        List<String> sums = Files.readAllLines(v7().resolve("SHA256SUMS"));
        assertThat(sums.stream().map(l -> l.split("  ", 2)[1])).containsExactly("global/expected-partitions.csv", "global/expected-report.json");
        for (String line : sums) {
            String[] parts = line.split("  ", 2);
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(v7().resolve(parts[1])))))
                    .as(parts[1]).isEqualTo(parts[0]);
        }
    }

    @Test
    void the_report_names_the_layout_and_what_the_global_partition_got() throws Exception {
        Path out = tmp.resolve("global");
        assertThat(runV7(out).exit()).isZero();
        JsonNode r = AdapterTestSupport.json(out.resolve("report.json"));
        assertThat(r.get("globals").asText()).isEqualTo("global");
        JsonNode gp = r.get("globalPartition");
        assertThat(gp.get("written").asBoolean()).isTrue();
        assertThat(gp.get("rows").asInt()).isEqualTo(18);
        assertThat(gp.get("patients").asInt()).isEqualTo(3);
        ObjectNode partitionGlobal = (ObjectNode) r.get("partitions").get(2);
        assertThat(partitionGlobal.get("kind").asText()).isEqualTo("global");
    }
}

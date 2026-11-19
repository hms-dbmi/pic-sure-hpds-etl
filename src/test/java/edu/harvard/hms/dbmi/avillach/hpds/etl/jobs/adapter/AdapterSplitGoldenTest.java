package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.adapter.AdapterTestSupport.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keeps the old behaviour, exactly. {@code adapter-vectors/golden-split} holds what the adapter wrote for v1 to v5 before the
 * identity report and the global modes existed: the partition files byte for byte, the rejects, and both JSON documents. The
 * split output of today must have the same partition files and rejects, the same {@code split_manifest.json} apart from the
 * {@code globals} key, and a report that has every field of the old one with the same value and only new fields besides.
 */
class AdapterSplitGoldenTest {

    @TempDir
    Path tmp;

    private record Case(String name, String vector, String manifest, Map<String, String> params) {
    }

    private static final List<Case> CASES = List.of(
            new Case("v1", "v1", "allConcepts_manifest.csv", Map.of()),
            new Case("v1-studies", "v1", "allConcepts_manifest.csv", Map.of("studies", "phs999999")),
            new Case("v2", "v2", "allConcepts_manifest.csv", Map.of("max-reject-fraction", "0.5")),
            new Case("v3", "v3", "manifest-ok.csv", Map.of()),
            new Case("v4", "v4", "allConcepts_manifest.csv", Map.of("max-reject-fraction", "1")),
            new Case("v5", "v5", "allConcepts_manifest.csv", Map.of("foreign-study-rows", "drop", "unmatched-consent-rows", "drop",
                    "max-reject-fraction", "0.1")));

    /** Fields the new documents may have besides the old ones. */
    private static final Set<String> NEW_IN_MANIFEST = Set.of("globals");
    private static final Set<String> NEW_IN_REPORT = Set.of("globals", "globalPartition", "identityStudies");

    private static Path resource(String path) throws URISyntaxException {
        return Path.of(AdapterSplitGoldenTest.class.getResource("/adapter-vectors/" + path).toURI());
    }

    @Test
    void split_mode_writes_what_the_adapter_wrote_before_global_modes() throws Exception {
        for (Case c : CASES) {
            Path inputs = resource(c.vector() + "/README.md").getParent().resolve("inputs");
            Path golden = resource("golden-split/" + c.name());
            Path out = tmp.resolve(c.name());
            Map<String, String> params = new LinkedHashMap<>();
            params.put("manifest", inputs.resolve(c.manifest()).toString());
            params.put("output", out.toString());
            params.put("global-mode", "split");
            params.putAll(c.params());
            Outcome o = AdapterTestSupport.run(new AdaptAllConceptsForCsvLoaderJob(new IoResolver(null),
                    new S3VersionedObjectSource(null), AdapterTestSupport.JSON), tmp.resolve("reports-" + c.name()), params);
            assertThat(o.exit()).as(c.name() + ": " + o.message()).isZero();

            assertThat(csvFiles(out)).as(c.name() + " partition files").isEqualTo(csvFiles(golden));
            for (String f : csvFiles(golden)) {
                assertThat(Files.readAllBytes(out.resolve(f))).as(c.name() + "/" + f).isEqualTo(Files.readAllBytes(golden.resolve(f)));
            }
            assertThat(csvFiles(out.resolve("rejects"))).as(c.name() + " rejects").isEqualTo(csvFiles(golden.resolve("rejects")));
            for (String f : csvFiles(golden.resolve("rejects"))) {
                assertThat(Files.readAllBytes(out.resolve("rejects").resolve(f))).as(c.name() + "/rejects/" + f)
                        .isEqualTo(Files.readAllBytes(golden.resolve("rejects").resolve(f)));
            }

            ObjectNode manifest = withoutRunValues(AdapterTestSupport.json(out.resolve("split_manifest.json")));
            assertThat(newFields(manifest, AdapterTestSupport.json(golden.resolve("split_manifest.json")))).as(c.name() + " manifest")
                    .isSubsetOf(NEW_IN_MANIFEST);
            manifest.remove(NEW_IN_MANIFEST);
            assertThat(manifest).as(c.name() + " split_manifest.json without the new keys")
                    .isEqualTo(AdapterTestSupport.json(golden.resolve("split_manifest.json")));

            ObjectNode report = withoutRunValues(AdapterTestSupport.json(out.resolve("report.json")));
            JsonNode oldReport = AdapterTestSupport.json(golden.resolve("report.json"));
            assertThat(AdapterTestSupport.subset(oldReport, report)).as(c.name() + " report has every old field, unchanged").isTrue();
            assertThat(newFields(report, oldReport)).as(c.name() + " report").isSubsetOf(NEW_IN_REPORT);
        }
    }

    private static ObjectNode withoutRunValues(JsonNode doc) {
        ObjectNode n = (ObjectNode) doc.deepCopy();
        n.remove(List.of("runId", "generatedAt", "output"));
        // a local file's version id is a fingerprint of its size and modification time, which differs on every checkout; the md5 pins the content
        ((ObjectNode) n.get("input")).remove(List.of("uri", "versionId"));
        return n;
    }

    private static List<String> csvFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".csv")).sorted().toList();
        }
    }

    /** The field paths that {@code actual} has and {@code old} has not (objects by key; arrays element by element). */
    private static Set<String> newFields(JsonNode actual, JsonNode old) {
        Set<String> added = new TreeSet<>();
        collect("", actual, old, added);
        return added;
    }

    private static void collect(String path, JsonNode actual, JsonNode old, Set<String> added) {
        if (actual.isObject() && old != null && old.isObject()) {
            actual.fieldNames().forEachRemaining(k -> {
                if (!old.has(k)) {
                    added.add(path.isEmpty() ? k : path + "." + k);
                } else {
                    collect(path.isEmpty() ? k : path + "." + k, actual.get(k), old.get(k), added);
                }
            });
        } else if (actual.isArray() && old != null && old.isArray()) {
            for (int i = 0; i < Math.min(actual.size(), old.size()); i++) {
                collect(path + "[" + i + "]", actual.get(i), old.get(i), added);
            }
            if (actual.size() > old.size()) {
                added.add(path + "[+]");
            }
        }
    }
}

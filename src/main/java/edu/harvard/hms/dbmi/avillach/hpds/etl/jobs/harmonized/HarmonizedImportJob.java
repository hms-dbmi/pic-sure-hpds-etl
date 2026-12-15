package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.DataException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.InfrastructureException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.DelimitedReader;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.AbstractJob;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobContext;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExpectations;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobType;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ParamSpec;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationReport;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.DccRelease.DataDictionary;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.DccRelease.Decoded;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.DccRelease.EavValue;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.DccRelease.Variable;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.SstrFiles;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Turns a new TOPMed DCC harmonized release into a SQL dump that harmonized-db-load loads in place of
 * the legacy {@code DCC_harmonized_backup.sql}: schema {@code decoded}, one table per data set
 * {@code (source_study_accession, dbgap_subject_id, concept_path, nval, tval)}, and {@code dict.metadata}.
 * Replaces the legacy "Curation - Import DCC Harmonized Datasets" job (which only downloaded the
 * tarballs) and the decode of {@code HarmonizedMappingGenerator}; the parsing rules are in
 * {@link DccRelease}.
 *
 * <p>The release keys each value by {@code <topmed_study>_<subject id>}. {@code --phs-mapping} (the
 * UW-GAC {@code phs-mapping.tsv}: {@code phs, topmed_study}) names each DCC study's accession(s), and
 * each accession's SSTR in its study folder ({@code {data-root}/{phs}/rawData/sstr_*}) maps its
 * {@code SUBJECT_ID} to the {@code dbgap_subject_id} harmonized-all-concepts resolves participants by.
 * No SSTR API is called. A DCC study with several accessions (parent and TOPMed) takes, per subject,
 * the first accession in the mapping whose SSTR has the subject.
 *
 * <p>{@code --documentation} (optional): the UW-GAC per-variable JSON files, for the dictionary's
 * descriptions. The dump is written whole to {@code --output}; nothing else changes.
 */
@Component
@ConditionalOnProperty(name = "etl.jobs.harmonized-import.enabled", havingValue = "true")
public class HarmonizedImportJob extends AbstractJob<HarmonizedImportJob.Output> {

    private static final String DATA_COLUMNS = String.join(", ", HarmonizedDataset.REQUIRED_COLUMNS);

    private final IoResolver io;
    private final DelimitedReader delimitedReader;
    private final ObjectMapper mapper;

    public HarmonizedImportJob(IoResolver io, DelimitedReader delimitedReader, ObjectMapper mapper) {
        this.io = io;
        this.delimitedReader = delimitedReader;
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "harmonized-import";
    }

    @Override
    public JobType type() {
        return JobType.PERMANENT;
    }

    @Override
    public JobExpectations expectations() {
        return JobExpectations.of(
                List.of(
                        ParamSpec.required("harmonization", "Which harmonization the release is for. Only dcc.", "dcc"),
                        ParamSpec.required("release",
                                "Folder holding the release: *_eav.txt and *_variable_DD.txt files, or .tar.gz "
                                        + "archives of them.", "s3://bucket/data-root/dcc_harmonized/releases/2026-11/"),
                        ParamSpec.required("phs-mapping",
                                "The UW-GAC phs-mapping.tsv: phs and topmed_study per DCC study (tab-delimited).",
                                "s3://bucket/data-root/dcc_harmonized/phs-mapping.tsv"),
                        ParamSpec.required("data-root",
                                "Root of the per-study folders: each study's SSTR is read from "
                                        + "{data-root}/{phs}/rawData/sstr_{phs}.{v}.txt.", "s3://bucket/data-root/"),
                        ParamSpec.required("output", "Where to write the SQL dump.",
                                "s3://bucket/data-root/dcc_harmonized/releases/2026-11/DCC_harmonized_2026-11.sql"),
                        ParamSpec.optional("documentation",
                                "Folder of the UW-GAC per-variable documentation JSON (searched one folder deep), "
                                        + "for the data dictionary's descriptions.",
                                "s3://bucket/data-root/dcc_harmonized/documentation/")),
                List.of("A plain SQL dump at --output: schema decoded (one table per data set) and dict.metadata"));
    }

    @Override
    protected void validateInput(JobContext ctx, ValidationReport report) {
        ctx.get("harmonization").filter(id -> !DccHarmonization.ID.equals(id)).ifPresent(id ->
                report.error("UNSUPPORTED_HARMONIZATION", "harmonized-import reads DCC releases only (dcc), not '" + id + "'",
                        "--harmonization"));
        ctx.get("output").filter(o -> o.trim().endsWith("/")).ifPresent(o ->
                report.error("BAD_OUTPUT", "--output must name the dump file, not a folder: " + o, "--output"));
        ctx.get("release").ifPresent(r -> {
            if (io.listFileNames(dir(r)).stream().noneMatch(n -> DccRelease.isEav(n) || isArchive(n))) {
                report.error("EMPTY_RELEASE", "No *_eav.txt or .tar.gz files in " + dir(r), "--release");
            }
        });
        ctx.get("phs-mapping").filter(u -> !io.exists(u)).ifPresent(u ->
                report.error("PHS_MAPPING_MISSING", "No phs mapping at " + u, "--phs-mapping"));
    }

    @Override
    protected Output execute(JobContext ctx) throws IOException {
        String release = dir(ctx.require("release"));
        String output = ctx.require("output").trim();
        Path work = Files.createTempDirectory("harmonized-import-");
        try {
            Map<String, Path> files = stageRelease(release, work);
            List<String> eavs = files.keySet().stream().filter(DccRelease::isEav).sorted().toList();
            if (eavs.isEmpty()) {
                throw new DataException("The release at " + release + " has no *_eav.txt file (archives included)");
            }
            Map<String, List<String>> phsByStudy = readPhsMapping(ctx.require("phs-mapping"));
            Map<String, String> descriptions = ctx.get("documentation").map(d -> readDocumentation(dir(d))).orElse(Map.of());
            SstrIndex sstrs = new SstrIndex(dir(ctx.require("data-root")));
            DccRelease.SubjectKeys keys = new DccRelease.SubjectKeys(phsByStudy.keySet());

            Map<String, DatasetStats> datasets = new TreeMap<>();
            Map<String, Long> rowsByAccession = new TreeMap<>();
            io.writeOutput(output, out -> writeDump(out, release, eavs, files, keys, phsByStudy, sstrs, descriptions,
                    datasets, rowsByAccession));
            log.info("Wrote {} ({} data set(s), {} row(s))", output, datasets.size(),
                    datasets.values().stream().mapToLong(d -> d.rows).sum());
            return new Output(output, datasets, rowsByAccession, sstrs.problems, phsByStudy.size(), descriptions.size());
        } finally {
            deleteRecursively(work);
        }
    }

    // ---- release files ---------------------------------------------------------------------------

    /** Copies the release's data and dictionary files (from archives too) into {@code work}, by name. */
    private Map<String, Path> stageRelease(String release, Path work) throws IOException {
        Map<String, Path> files = new TreeMap<>();
        Path extracted = work.resolve("files");
        Files.createDirectories(extracted);
        for (String name : io.listFileNames(release)) {
            if (isArchive(name)) {
                Path archive = work.resolve(name);
                io.copyToLocal(release + name, archive);
                for (Path p : TarGzReader.extract(archive, extracted, n -> DccRelease.isEav(n) || DccRelease.isDataDictionary(n))) {
                    files.put(p.getFileName().toString(), p);
                }
                Files.delete(archive);
                log.info("Extracted {}", name);
            } else if (DccRelease.isEav(name) || DccRelease.isDataDictionary(name)) {
                Path local = extracted.resolve(name);
                io.copyToLocal(release + name, local);
                files.put(name, local);
            }
        }
        return files;
    }

    private static boolean isArchive(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".tar.gz") || n.endsWith(".tgz");
    }

    /** {@code topmed_study} &rarr; its accessions, in file order. */
    private Map<String, List<String>> readPhsMapping(String uri) {
        Map<String, List<String>> byStudy = new LinkedHashMap<>();
        try (Stream<Map<String, String>> rows = delimitedReader.stream(io.openInput(uri), DelimitedReader.TAB)) {
            rows.forEach(row -> {
                String phs = trim(DccRelease.column(row, "phs"));
                String study = trim(DccRelease.column(row, "topmed_study"));
                if (phs.isEmpty() || study.isEmpty()) {
                    return;
                }
                // The mapping may give phs000280 or phs000280.v8: the participant DB keys studies by the bare id.
                String accession = phs.split("\\.")[0];
                List<String> list = byStudy.computeIfAbsent(study, s -> new ArrayList<>());
                if (!list.contains(accession)) {
                    list.add(accession);
                }
            });
        }
        if (byStudy.isEmpty()) {
            throw new DataException("The phs mapping " + uri + " has no rows with both phs and topmed_study");
        }
        return byStudy;
    }

    /** Variable name &rarr; description, from every {@code *.json} in {@code root} and its subfolders. */
    private Map<String, String> readDocumentation(String root) {
        Map<String, String> descriptions = new LinkedHashMap<>();
        List<String> files = new ArrayList<>();
        io.listFileNames(root).stream().filter(n -> n.endsWith(".json")).forEach(n -> files.add(root + n));
        for (String sub : io.listDirectoryNames(root)) {
            String subDir = root + (sub.endsWith("/") ? sub : sub + "/");
            io.listFileNames(subDir).stream().filter(n -> n.endsWith(".json")).forEach(n -> files.add(subDir + n));
        }
        for (String f : files) {
            try (InputStream in = io.openInput(f)) {
                JsonNode doc = mapper.readTree(in);
                if (doc.hasNonNull("name") && doc.hasNonNull("description")) {
                    descriptions.put(doc.get("name").asText(), doc.get("description").asText());
                }
            } catch (IOException e) {
                log.warn("Skipping documentation {}: {}", f, e.getMessage());
            }
        }
        log.info("{} variable description(s) from {}", descriptions.size(), root);
        return descriptions;
    }

    // ---- the dump --------------------------------------------------------------------------------

    private void writeDump(OutputStream out, String release, List<String> eavs, Map<String, Path> files,
                           DccRelease.SubjectKeys keys, Map<String, List<String>> phsByStudy, SstrIndex sstrs,
                           Map<String, String> descriptions, Map<String, DatasetStats> datasets,
                           Map<String, Long> rowsByAccession) throws IOException {
        Writer w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), 1 << 20);
        w.write("-- TOPMed DCC harmonized release " + release.replaceAll("[\r\n]", " ") + ", written by harmonized-import.\n");
        w.write("SET client_encoding = 'UTF8';\nSET standard_conforming_strings = on;\n");
        w.write("CREATE SCHEMA decoded;\n");
        Map<String, Variable> dictionary = new TreeMap<>();
        for (String eav : eavs) {
            String dataset = DccRelease.datasetName(eav);
            String table = "decoded." + HarmonizedDataset.quoteIdentifier(dataset);
            DatasetStats stats = datasets.get(dataset);
            if (stats == null) {
                stats = new DatasetStats();
                datasets.put(dataset, stats);
                w.write("CREATE TABLE " + table + " (source_study_accession TEXT, dbgap_subject_id TEXT, concept_path TEXT, "
                        + "nval NUMERIC, tval TEXT);\n");
            }
            stats.files.add(eav);
            String ddName = DccRelease.dataDictionaryFor(eav);
            DataDictionary dd = files.containsKey(ddName)
                    ? DccRelease.parseDataDictionary(Files.readAllLines(files.get(ddName), StandardCharsets.UTF_8))
                    : DataDictionary.EMPTY;
            if (!files.containsKey(ddName)) {
                stats.missingDictionaries.add(ddName);
            }
            stats.badCodes.addAll(dd.badCodes());
            stats.encodedTwice.addAll(dd.encodedTwice());

            w.write("COPY " + table + " (" + DATA_COLUMNS + ") FROM stdin;\n");
            try (BufferedReader r = Files.newBufferedReader(files.get(eav), StandardCharsets.UTF_8)) {
                r.readLine();   // header
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    EavValue v = DccRelease.parseEavLine(line);
                    if (v == null) {
                        stats.malformedLines++;
                        continue;
                    }
                    if (v.value().isBlank()) {
                        stats.emptyValues++;
                        continue;
                    }
                    String[] key = keys.split(v.subjectKey());
                    if (key == null) {
                        stats.unknownStudyKeys.merge(v.subjectKey().contains("_")
                                ? v.subjectKey().substring(0, v.subjectKey().lastIndexOf('_')) : v.subjectKey(), 1L, Long::sum);
                        continue;
                    }
                    String accession = null;
                    String dbgapId = null;
                    for (String phs : phsByStudy.get(key[0])) {
                        String id = sstrs.dbgapId(phs, key[1]);
                        if (id != null) {
                            if (accession == null) {
                                accession = phs;
                                dbgapId = id;
                            } else {
                                stats.ambiguousRows++;
                                break;
                            }
                        }
                    }
                    if (accession == null) {
                        stats.unresolvedByStudy.merge(key[0], 1L, Long::sum);
                        continue;
                    }
                    Variable variable = dd.variable(v.variable());
                    Decoded value = DccRelease.decode(variable, v.value());
                    if (value.undecoded()) {
                        stats.undecodedValues++;
                    }
                    String path = DccRelease.conceptPath(dataset, v.variable());
                    w.write(DccRelease.copyField(accession) + '\t' + DccRelease.copyField(dbgapId) + '\t'
                            + DccRelease.copyField(path) + '\t'
                            + DccRelease.copyField(value.nval() == null ? null : value.nval().toPlainString()) + '\t'
                            + DccRelease.copyField(value.tval()) + '\n');
                    stats.rows++;
                    stats.resolvedByStudy.merge(key[0], 1L, Long::sum);
                    rowsByAccession.merge(accession, 1L, Long::sum);
                    dictionary.putIfAbsent(dataset + "\t" + v.variable(),
                            variable != null ? variable : new Variable(v.variable(), "", Map.of()));
                }
            }
            w.write("\\.\n");
            log.info("{} -> {}: {} row(s) so far", eav, dataset, stats.rows);
        }

        w.write("CREATE SCHEMA dict;\n");
        w.write("CREATE TABLE dict.metadata (dataset_ref TEXT, name TEXT, display TEXT, concept_type TEXT, "
                + "concept_path TEXT, description TEXT);\n");
        w.write("COPY dict.metadata (dataset_ref, name, display, concept_type, concept_path, description) FROM stdin;\n");
        for (Map.Entry<String, Variable> e : dictionary.entrySet()) {
            String dataset = e.getKey().substring(0, e.getKey().indexOf('\t'));
            Variable v = e.getValue();
            String type = v.isNumeric() ? "continuous" : "categorical";
            w.write(String.join("\t", DccRelease.copyField(DccRelease.CONCEPT_ROOT), DccRelease.copyField(v.name()),
                    DccRelease.copyField(v.name()), type, DccRelease.copyField(DccRelease.conceptPath(dataset, v.name())),
                    DccRelease.copyField(descriptions.get(v.name()))) + '\n');
        }
        w.write("\\.\n");
        w.flush();
    }

    /** Each accession's SSTR, read on first use: its {@code SUBJECT_ID} &rarr; {@code dbgap_subject_id}. */
    private final class SstrIndex {

        private final String dataRoot;
        private final Map<String, Map<String, String>> byAccession = new LinkedHashMap<>();
        final Map<String, String> problems = new TreeMap<>();

        SstrIndex(String dataRoot) {
            this.dataRoot = dataRoot;
        }

        String dbgapId(String phs, String subjectId) {
            return byAccession.computeIfAbsent(phs, this::load).get(subjectId);
        }

        private Map<String, String> load(String phs) {
            String rawData = dataRoot + phs + "/rawData/";
            Optional<String> sstr = SstrFiles.pick(io.listFileNames(rawData), phs);
            if (sstr.isEmpty()) {
                problems.put(phs, "no sstr_" + phs + ".*.txt or " + phs + "*telemetry_report.tsv in " + rawData);
                return Map.of();
            }
            Map<String, String> ids = new LinkedHashMap<>();
            try (Stream<Map<String, String>> rows = delimitedReader.stream(io.openInput(rawData + sstr.get()), DelimitedReader.TAB)) {
                rows.forEach(row -> {
                    String subject = trim(DccRelease.column(row, "SUBJECT_ID"));
                    String dbgap = trim(DccRelease.column(row, "dbgap_subject_id"));
                    if (!subject.isEmpty() && !dbgap.isEmpty()) {
                        ids.putIfAbsent(subject, dbgap);
                    }
                });
            }
            if (ids.isEmpty()) {
                problems.put(phs, sstr.get() + " has no rows with both SUBJECT_ID and dbgap_subject_id");
            }
            log.info("{}: {} subject id(s) from {}", phs, ids.size(), sstr.get());
            return ids;
        }
    }


    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String dir(String uri) {
        String u = uri.trim();
        return u.endsWith("/") ? u : u + "/";
    }

    private static void deleteRecursively(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            throw new InfrastructureException("Could not remove " + root, e);
        }
    }

    // ---- validation and report -------------------------------------------------------------------

    @Override
    protected void validateOutput(Output output, JobContext ctx, ValidationReport report) {
        long rows = output.datasets().values().stream().mapToLong(d -> d.rows).sum();
        if (rows == 0) {
            report.error("NO_ROWS", "No value in the release resolved to a dbGaP subject; nothing usable was written");
        }
        output.sstrProblems().forEach((phs, why) -> report.warning("SSTR_MISSING", phs + ": " + why
                + ". Its subjects' values were left out."));
        output.datasets().forEach((name, d) -> {
            d.missingDictionaries.forEach(dd -> report.warning("NO_DATA_DICTIONARY", name + ": no " + dd
                    + ", so no value was decoded and every value is text"));
            if (!d.unknownStudyKeys.isEmpty()) {
                report.warning("UNKNOWN_DCC_STUDY", name + ": subject keys with a study name not in the phs mapping "
                        + "(rows per prefix): " + d.unknownStudyKeys);
            }
            d.unresolvedByStudy.forEach((study, n) -> {
                if (d.resolvedByStudy.getOrDefault(study, 0L) == 0) {
                    report.warning("STUDY_UNRESOLVED", name + ": none of " + study + "'s " + n + " value(s) matched a "
                            + "SUBJECT_ID in its SSTR(s); its subject ids may be another column");
                } else {
                    report.info("UNRESOLVED_SUBJECTS", name + ": " + n + " value(s) of " + study
                            + " for subjects not in its SSTR(s) were left out");
                }
            });
            if (!d.encodedTwice.isEmpty() || !d.badCodes.isEmpty()) {
                report.warning("DATA_DICTIONARY_ISSUES", name + ": encoded twice (not decoded): " + d.encodedTwice
                        + "; unreadable code=value pairs: " + d.badCodes);
            }
            if (d.undecodedValues > 0) {
                report.info("UNDECODED_VALUES", name + ": " + d.undecodedValues + " encoded value(s) had no code in the "
                        + "data dictionary and were kept as is");
            }
            if (d.ambiguousRows > 0) {
                report.info("AMBIGUOUS_SUBJECTS", name + ": " + d.ambiguousRows + " value(s) whose subject is in several of "
                        + "its study's accessions went to the first one in the phs mapping");
            }
            if (d.malformedLines > 0) {
                report.warning("MALFORMED_LINES", name + ": " + d.malformedLines + " line(s) with fewer than 3 columns skipped");
            }
        });
    }

    @Override
    protected void report(Output output, JobResult.Builder builder) {
        Map<String, Object> perDataset = new LinkedHashMap<>();
        output.datasets().forEach((name, d) -> perDataset.put(name, d.asMetric()));
        builder.metric("outputUri", output.outputUri())
                .metric("totalRows", output.datasets().values().stream().mapToLong(d -> d.rows).sum())
                .metric("datasets", perDataset)
                .metric("rowsByAccession", output.rowsByAccession())
                .metric("sstrProblems", output.sstrProblems())
                .metric("dccStudies", output.dccStudies())
                .metric("descriptions", output.descriptions());
    }

    /** What one data set's files produced. */
    static final class DatasetStats {
        final List<String> files = new ArrayList<>();
        final List<String> missingDictionaries = new ArrayList<>();
        final List<String> badCodes = new ArrayList<>();
        final Set<String> encodedTwice = new LinkedHashSet<>();
        final Map<String, Long> resolvedByStudy = new TreeMap<>();
        final Map<String, Long> unresolvedByStudy = new TreeMap<>();
        final Map<String, Long> unknownStudyKeys = new TreeMap<>();
        long rows;
        long emptyValues;
        long malformedLines;
        long undecodedValues;
        long ambiguousRows;

        Map<String, Object> asMetric() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rows", rows);
            m.put("files", files);
            m.put("rowsByDccStudy", resolvedByStudy);
            m.put("unresolvedByDccStudy", unresolvedByStudy);
            m.put("unknownStudyKeys", unknownStudyKeys);
            m.put("emptyValues", emptyValues);
            m.put("undecodedValues", undecodedValues);
            m.put("ambiguousRows", ambiguousRows);
            m.put("malformedLines", malformedLines);
            m.put("missingDictionaries", missingDictionaries);
            return m;
        }
    }

    public record Output(String outputUri, Map<String, DatasetStats> datasets, Map<String, Long> rowsByAccession,
                         Map<String, String> sstrProblems, int dccStudies, int descriptions) {
    }
}

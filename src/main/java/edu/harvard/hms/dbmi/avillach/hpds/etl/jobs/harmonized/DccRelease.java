package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules for reading a TOPMed DCC harmonized release, ported from the legacy
 * {@code HarmonizedMappingGenerator} (ETLToolSuite-EntityGenerator) so a new release decodes exactly
 * as the legacy data did. Pure functions; {@link HarmonizedImportJob} does the I/O.
 *
 * <ul>
 *   <li>A release holds, per data set, {@code topmed_dcc_harmonized_<dataset>_v<n>_<date>_eav.txt}
 *       (tab-delimited, a header line, then one value per line: the subject key in the second column,
 *       the variable and its value in the last two) and its data dictionary
 *       {@code topmed_dcc_harmonized_<dataset>_v<n>_<date>_variable_DD.txt}.</li>
 *   <li>Data set: the file name less {@code topmed_dcc_harmonized_} and from {@code _v<n>_} on.</li>
 *   <li>Concept path: {@code \DCC Harmonized data set\<dataset>\<variable>\}.</li>
 *   <li>Data dictionary: tab-delimited, a header line; per variable, its name in column 1 and its type
 *       in column 3. An {@code encoded} variable lists {@code code=value} pairs from column 9 on, and its
 *       values are decoded with them (a value with no pair is kept as is). A variable encoded twice has
 *       no decoding: the legacy job dropped it as needing curation.</li>
 *   <li>Subject key: {@code <topmed_study>_<subject id>}, the DCC's study name (as in the UW-GAC
 *       {@code phs-mapping.tsv}) and the subject's id in that study, which the study's SSTR maps to its
 *       dbGaP subject id. Study names contain {@code _} themselves ({@code HCHS_SOL}), so the longest
 *       known name the key starts with wins.</li>
 * </ul>
 */
final class DccRelease {

    static final String CONCEPT_ROOT = "DCC Harmonized data set";
    static final String FILE_PREFIX = "topmed_dcc_harmonized_";
    static final String EAV_SUFFIX = "eav.txt";
    static final String DD_SUFFIX = "_variable_DD.txt";

    private static final Pattern VERSION_AND_AFTER = Pattern.compile("_v[0-9]+_.*");
    private static final Set<String> NUMERIC_TYPES = Set.of("decimal", "integer", "int", "numeric", "double", "float", "real");

    private DccRelease() {
    }

    static boolean isEav(String fileName) {
        return fileName.endsWith(EAV_SUFFIX);
    }

    static boolean isDataDictionary(String fileName) {
        return fileName.endsWith(DD_SUFFIX);
    }

    /** {@code topmed_dcc_harmonized_demographic_v4_2020-04-24_eav.txt} &rarr; {@code demographic}. */
    static String datasetName(String eavFileName) {
        String s = eavFileName.replace(FILE_PREFIX, "");
        String stripped = VERSION_AND_AFTER.matcher(s).replaceAll("");
        if (stripped.equals(s)) {
            // No _v<n>_: fall back to the name without its _eav.txt suffix.
            stripped = s.endsWith("_" + EAV_SUFFIX) ? s.substring(0, s.length() - EAV_SUFFIX.length() - 1)
                    : s.substring(0, s.length() - EAV_SUFFIX.length());
        }
        return stripped;
    }

    /** The data dictionary a data file is decoded with: its name up to the first {@code .}, less {@code _eav}. */
    static String dataDictionaryFor(String eavFileName) {
        return eavFileName.split("\\.")[0].replace("_eav", "") + DD_SUFFIX;
    }

    /** {@code \DCC Harmonized data set\<dataset>\<variable>\}, as the legacy dump stored it. */
    static String conceptPath(String dataset, String variable) {
        return "\\" + CONCEPT_ROOT + "\\" + dataset + "\\" + variable + "\\";
    }

    /** One variable of a data dictionary. {@code codes} is empty unless it is encoded (and encoded once). */
    record Variable(String name, String type, Map<String, String> codes) {

        boolean isNumeric() {
            return NUMERIC_TYPES.contains(type);
        }

        boolean isEncoded() {
            return "encoded".equals(type);
        }
    }

    /** A parsed data dictionary, and what in it could not be used. */
    record DataDictionary(Map<String, Variable> variables, List<String> badCodes, Set<String> encodedTwice) {

        static final DataDictionary EMPTY = new DataDictionary(Map.of(), List.of(), Set.of());

        Variable variable(String name) {
            return variables.get(name);
        }
    }

    /** Parses a data dictionary's lines (its header first). */
    static DataDictionary parseDataDictionary(List<String> lines) {
        Map<String, Variable> variables = new LinkedHashMap<>();
        List<String> bad = new ArrayList<>();
        Set<String> twice = new LinkedHashSet<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = stripCr(lines.get(i));
            if (line.isBlank()) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            String name = cols[0].trim();
            String type = cols.length > 2 ? cols[2].trim().toLowerCase(Locale.ROOT) : "";
            Map<String, String> codes = new LinkedHashMap<>();
            if ("encoded".equals(type)) {
                for (int c = 8; c < cols.length; c++) {
                    String pair = cols[c].trim();
                    if (pair.isEmpty()) {
                        continue;
                    }
                    int eq = pair.indexOf('=');
                    if (eq <= 0) {
                        bad.add(name + ": " + pair);
                    } else {
                        codes.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                    }
                }
                if (variables.containsKey(name) && variables.get(name).isEncoded()) {
                    twice.add(name);
                }
            }
            variables.put(name, new Variable(name, type, codes));
        }
        // A variable encoded twice keeps its type but loses its decoding, as in the legacy job.
        for (String name : twice) {
            Variable v = variables.get(name);
            variables.put(name, new Variable(name, v.type(), Map.of()));
        }
        return new DataDictionary(variables, bad, twice);
    }

    /** One EAV value line: its subject key, variable and raw value; null for a line too short to be one. */
    record EavValue(String subjectKey, String variable, String value) {
    }

    static EavValue parseEavLine(String rawLine) {
        String line = stripCr(rawLine);
        String[] cols = line.split("\t", -1);
        if (cols.length < 3) {
            return null;
        }
        return new EavValue(cols[1].trim(), cols[cols.length - 2].trim(), cols[cols.length - 1]);
    }

    /** A value as it goes into the dump: decoded, then numeric when its variable is and it parses. */
    record Decoded(BigDecimal nval, String tval, boolean undecoded) {
    }

    static Decoded decode(Variable variable, String raw) {
        String value = raw.trim();
        boolean undecoded = false;
        if (variable != null && variable.isEncoded() && !variable.codes().isEmpty()) {
            String decoded = variable.codes().get(value);
            if (decoded == null) {
                undecoded = true;
            } else {
                value = decoded;
            }
        }
        if (variable != null && variable.isNumeric()) {
            try {
                return new Decoded(new BigDecimal(value), null, undecoded);
            } catch (NumberFormatException e) {
                // e.g. a missing-value marker: kept as text, as the legacy file had every value
            }
        }
        return new Decoded(null, value, undecoded);
    }

    /** Resolves {@code <topmed_study>_<subject id>} keys against the known DCC study names. */
    static final class SubjectKeys {

        private final List<String> studies;

        SubjectKeys(Set<String> topmedStudies) {
            List<String> sorted = new ArrayList<>(topmedStudies);
            sorted.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
            this.studies = List.copyOf(sorted);
        }

        /** {@code [topmed_study, subject id]}, or null when no known study name prefixes the key. */
        String[] split(String key) {
            for (String s : studies) {
                if (key.length() > s.length() + 1 && key.startsWith(s) && key.charAt(s.length()) == '_') {
                    return new String[] {s, key.substring(s.length() + 1)};
                }
            }
            return null;
        }
    }

    /** A COPY text-format field: backslash, tab, newline and carriage return escaped; null as {@code \N}. */
    static String copyField(String s) {
        if (s == null) {
            return "\\N";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\t' -> sb.append("\\t");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Case-insensitive lookup of a column in a delimited row. */
    static String column(Map<String, String> row, String name) {
        String v = row.get(name);
        if (v != null) {
            return v;
        }
        for (Map.Entry<String, String> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().trim().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String stripCr(String s) {
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }
}

package edu.harvard.hms.dbmi.avillach.hpds.etl.model;

import java.util.Collection;
import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;

/**
 * Which file in a study's {@code rawData/} folder is its SSTR, by name (case-insensitive): the
 * canonical {@code sstr_{phs}.{v}.txt}, the alternative {@code {phs}*telemetry_report.tsv}, and the
 * legacy folder-flattened copies {@code SSTR__sstr_*} and {@code BDC-ingestion-only__sstr_*} (an S3
 * sync collapsed the source folder into the basename). When a study has several, the canonical name
 * wins (the freshest staging convention), then the telemetry report, then the rest, then by name.
 *
 * <p>The single rule for every job that looks for an SSTR. {@code orchestrator.groovy}'s
 * {@code pickSstr} is the same rule in Groovy (the orchestrator does not load this JAR): change both.
 */
public final class SstrFiles {

    private SstrFiles() {}

    public static boolean isSstrFor(String fileName, String studyId) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return (lower.endsWith(".txt")
                && lower.contains(studyId.toLowerCase(Locale.ROOT))
                && (lower.startsWith("sstr_") || lower.startsWith("bdc-ingestion-only__sstr_")))
                || isTelemetryReportFor(fileName, studyId);
    }

    /** {@code {studyid}*telemetry_report.tsv}, case-insensitively: the SSTR under its alternative name. */
    public static boolean isTelemetryReportFor(String fileName, String studyId) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.startsWith(studyId.toLowerCase(Locale.ROOT)) && lower.endsWith("telemetry_report.tsv");
    }

    /** Which SSTR to use when a study has several: canonical (0), telemetry report (1), folder-flattened (2). */
    public static int preference(String fileName) {
        if (isCanonicalName(fileName)) {
            return 0;
        }
        return fileName.toLowerCase(Locale.ROOT).endsWith("telemetry_report.tsv") ? 1 : 2;
    }

    /** The canonical NHLBI filename shape {@code sstr_{phs}.{v}.txt} -- not a
     * folder-flattened copy ({@code SSTR__sstr_*} lowercases to {@code sstr__...}). */
    public static boolean isCanonicalName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.startsWith("sstr_") && !lower.startsWith("sstr__");
    }

    /** The study's SSTR among {@code fileNames} (a rawData listing), or empty when there is none. */
    public static Optional<String> pick(Collection<String> fileNames, String studyId) {
        return fileNames.stream()
                .filter(name -> isSstrFor(name, studyId))
                .min(Comparator.comparingInt(SstrFiles::preference).thenComparing(Comparator.naturalOrder()));
    }
}

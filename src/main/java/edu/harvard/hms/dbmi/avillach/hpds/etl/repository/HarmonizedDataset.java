package edu.harvard.hms.dbmi.avillach.hpds.etl.repository;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One data set table of a loaded harmonization ({@code harmonized_dcc."demographic"}), and the SQL
 * that reads it. Kept apart from the repository so the SQL fragments are unit-testable.
 *
 * <p>The legacy jobs used the tables as they came: {@code dbgap_subject_id} may be text or a number,
 * and {@code concept_path} {@code \}- or {@code µ}-delimited. Both are normalized here, the subject id
 * to the text the SSTR load stores ({@code participants.source_id}, source {@code DBGap}), the concept
 * path to the {@code µ} form every allConcepts file uses.
 *
 * @param schema         the harmonization's schema
 * @param table          the table's name
 * @param subjectIdType  {@code information_schema.columns.data_type} of {@code dbgap_subject_id}
 */
public record HarmonizedDataset(String schema, String table, String subjectIdType) {

    public static final String COL_STUDY = "source_study_accession";
    public static final String COL_SUBJECT = "dbgap_subject_id";
    public static final String COL_CONCEPT_PATH = "concept_path";
    public static final String COL_NVAL = "nval";
    public static final String COL_TVAL = "tval";

    /** Every data set table has these; others are ignored. */
    public static final List<String> REQUIRED_COLUMNS = List.of(COL_STUDY, COL_SUBJECT, COL_CONCEPT_PATH, COL_NVAL, COL_TVAL);

    /** Tables starting with this are the loader's own ({@code _load_state}, {@code _metadata}), not data sets. */
    public static final String RESERVED_PREFIX = "_";

    private static final Set<String> NUMERIC_TYPES =
            Set.of("smallint", "integer", "bigint", "numeric", "real", "double precision");

    /** {@code "schema"."table"}. */
    public String qualifiedName() {
        return quoteIdentifier(schema) + "." + quoteIdentifier(table);
    }

    /**
     * The row's dbGaP subject id as {@code participants.source_id} holds it. A numeric column is
     * rendered without a fraction ({@code 12345}, never {@code 12345.0}).
     */
    public String subjectIdExpression(String alias) {
        String col = alias + "." + COL_SUBJECT;
        if (NUMERIC_TYPES.contains(subjectIdType.toLowerCase(Locale.ROOT))) {
            return "(" + col + "::numeric)::bigint::text";
        }
        return "trim(" + col + "::text)";
    }

    /** The row's concept path, {@code µ}-delimited, starting and ending with {@code µ}. */
    public static String conceptPathExpression(String alias) {
        String p = "replace(trim(" + alias + "." + COL_CONCEPT_PATH + "), '\\', 'µ')";
        return "(CASE WHEN left(" + p + ", 1) = 'µ' THEN '' ELSE 'µ' END || " + p
                + " || CASE WHEN right(" + p + ", 1) = 'µ' THEN '' ELSE 'µ' END)";
    }

    /** {@code nval} as text, {@code ''} when null. */
    public static String nvalExpression(String alias) {
        return "coalesce(" + alias + "." + COL_NVAL + "::text, '')";
    }

    /** {@code tval} as text, {@code ''} when null. */
    public static String tvalExpression(String alias) {
        return "coalesce(" + alias + "." + COL_TVAL + "::text, '')";
    }

    /**
     * The legacy filter (Build Harmonized AllConcepts): a value in {@code nval} or {@code tval}, and a
     * concept path. A blank {@code tval} counts as no value: the per-study generator skips empty cells
     * too, and an empty row is no observation.
     */
    public static String hasValueCondition(String alias) {
        return "(" + alias + "." + COL_NVAL + " IS NOT NULL OR nullif(trim(" + alias + "." + COL_TVAL + "::text), '') IS NOT NULL)"
                + " AND nullif(trim(" + alias + "." + COL_CONCEPT_PATH + "), '') IS NOT NULL";
    }

    /** Whether both {@code nval} and a non-blank {@code tval} are set (the legacy file wrote both). */
    public static String bothValuesCondition(String alias) {
        return "(" + alias + "." + COL_NVAL + " IS NOT NULL AND nullif(trim(" + alias + "." + COL_TVAL + "::text), '') IS NOT NULL)";
    }

    /** A SQL identifier, double-quoted. */
    public static String quoteIdentifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    /** A SQL string literal. */
    public static String literal(String s) {
        return "'" + s.replace("'", "''") + "'";
    }
}

package edu.harvard.hms.dbmi.avillach.hpds.etl.repository;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.InfrastructureException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.participants.SstrPopulateRdsParticipantsJob;
import org.postgresql.PGConnection;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset.COL_STUDY;
import static edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset.literal;
import static edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset.quoteIdentifier;

/**
 * Reads a harmonization's source data, loaded into the participant DB as its own schema (see
 * {@code etl-runners/participant-db/harmonized-load.sh}), and resolves its rows to participants:
 * a row's {@code (source_study_accession, dbgap_subject_id)} is the participant whose
 * {@code DBGap} source id that is, consented in that study. That is the legacy jobs' join on
 * {@code hpds_mappings.merged_mappings (dbgap_id, phs)}, with the participant DB in its place.
 *
 * <p>A {@link Session} holds one connection for its temp table of the studies' participants. Close it
 * to drop the table; the pooled connection outlives the session.
 */
@Repository
public class HarmonizedDataRepository {

    /** The loader's record of what it loaded: one row. */
    public static final String LOAD_STATE_TABLE = "_load_state";
    /** The source's data dictionary (the legacy {@code dict.metadata}), when the dump had one. */
    public static final String METADATA_TABLE = "_metadata";

    private final DataSource dataSource;

    public HarmonizedDataRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** What the loader loaded into a harmonization's schema. */
    public record LoadState(String dumpUri, String versionId, OffsetDateTime loadedAt) {
    }

    /**
     * The schema's data set tables, and the tables that lack a required column.
     *
     * @param missingColumns table &rarr; the {@link HarmonizedDataset#REQUIRED_COLUMNS} it lacks
     */
    public record DatasetScan(List<HarmonizedDataset> datasets, Map<String, List<String>> missingColumns) {
    }

    /** One study's source rows (those with a value), and how many resolved to its participants. */
    public record StudyStats(long rows, long resolvedRows, long unresolvedRows, long unresolvedSubjects,
                             long bothValueRows) {
    }

    /**
     * One concept path's rows in two allConcepts sources, for the parity check.
     *
     * @param numericSum    sum of the numeric values (null when there are none)
     * @param textDigest    md5 over the sorted text values (null when there are none)
     */
    public record ConceptAggregate(long rows, long participants, long numericRows, java.math.BigDecimal numericSum,
                                   long textValues, String textDigest) {
    }

    public record ConceptParity(String conceptPath, ConceptAggregate legacy, ConceptAggregate current) {
    }

    /** Opens a session on harmonization schema {@code schema}. */
    public Session open(String schema) {
        try {
            return new Session(dataSource.getConnection(), schema);
        } catch (SQLException e) {
            throw new InfrastructureException("Could not connect to the participant DB: " + e.getMessage(), e);
        }
    }

    public static final class Session implements AutoCloseable {

        private static final String SUBJECTS = "hrmn_subjects";
        private static final String LEGACY = "hrmn_legacy";

        private final Connection conn;
        private final String schema;
        private List<HarmonizedDataset> datasets = List.of();

        private Session(Connection conn, String schema) {
            this.conn = conn;
            this.schema = schema;
        }

        /** The loader's record, or null when the schema (or its record) is not there: nothing is loaded. */
        public LoadState loadState() {
            if (!tableExists(LOAD_STATE_TABLE)) {
                return null;
            }
            String sql = "SELECT dump_uri, version_id, loaded_at FROM " + quoteIdentifier(schema) + "."
                    + quoteIdentifier(LOAD_STATE_TABLE) + " ORDER BY loaded_at DESC LIMIT 1";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                return rs.next()
                        ? new LoadState(rs.getString(1), rs.getString(2), rs.getObject(3, OffsetDateTime.class))
                        : null;
            } catch (SQLException e) {
                throw new InfrastructureException("Could not read " + schema + "." + LOAD_STATE_TABLE + ": " + e.getMessage(), e);
            }
        }

        /**
         * Finds the data set tables and keeps those with every required column for the later queries.
         * Tables whose name starts with {@code _} are the loader's own.
         */
        public DatasetScan scanDatasets() {
            String sql = "SELECT c.table_name, c.column_name, c.data_type "
                    + "FROM information_schema.columns c JOIN information_schema.tables t "
                    + "  ON t.table_schema = c.table_schema AND t.table_name = c.table_name "
                    + "WHERE c.table_schema = ? AND t.table_type = 'BASE TABLE' "
                    + "ORDER BY c.table_name, c.ordinal_position";
            Map<String, Map<String, String>> columns = new TreeMap<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String table = rs.getString(1);
                        if (table.startsWith(HarmonizedDataset.RESERVED_PREFIX)) {
                            continue;
                        }
                        columns.computeIfAbsent(table, t -> new LinkedHashMap<>())
                                .put(rs.getString(2).toLowerCase(), rs.getString(3));
                    }
                }
            } catch (SQLException e) {
                throw new InfrastructureException("Could not list the tables of schema " + schema + ": " + e.getMessage(), e);
            }
            List<HarmonizedDataset> found = new ArrayList<>();
            Map<String, List<String>> missing = new TreeMap<>();
            columns.forEach((table, cols) -> {
                List<String> lacking = HarmonizedDataset.REQUIRED_COLUMNS.stream()
                        .filter(c -> !cols.containsKey(c)).toList();
                if (lacking.isEmpty()) {
                    found.add(new HarmonizedDataset(schema, table, cols.get(HarmonizedDataset.COL_SUBJECT)));
                } else {
                    missing.put(table, lacking);
                }
            });
            datasets = List.copyOf(found);
            return new DatasetScan(datasets, missing);
        }

        /**
         * (Re)builds the temp table of every {@code DBGap} participant consented in one of {@code studyIds}:
         * {@code (study_id, source_id, hpds_id, consent_code)}. One row per participant and study: a
         * participant is in one consent group per study.
         */
        public void prepareSubjects(Collection<String> studyIds) {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS pg_temp." + SUBJECTS);
                st.execute("CREATE TEMP TABLE " + SUBJECTS
                        + " (study_id TEXT NOT NULL, source_id TEXT NOT NULL, hpds_id BIGINT NOT NULL, consent_code TEXT NOT NULL)");
                if (!studyIds.isEmpty()) {
                    st.execute("INSERT INTO " + SUBJECTS + " (study_id, source_id, hpds_id, consent_code) "
                            + "SELECT c.study_id, p.source_id, c.hpds_id, c.consent_code "
                            + "FROM consents c JOIN participants p ON p.hpds_id = c.hpds_id "
                            + "WHERE p.source = " + literal(SstrPopulateRdsParticipantsJob.SOURCE)
                            + " AND c.study_id IN (" + studyIds.stream().map(HarmonizedDataset::literal)
                            .collect(Collectors.joining(", ")) + ")");
                }
                st.execute("CREATE INDEX ON " + SUBJECTS + " (study_id, source_id)");
                st.execute("ANALYZE " + SUBJECTS);
            } catch (SQLException e) {
                throw new InfrastructureException("Could not collect the studies' participants: " + e.getMessage(), e);
            }
        }

        /** A prepared study's consent codes &rarr; its DBGap participants in each, in code order. */
        public Map<String, Long> consentGroups(String studyId) {
            String sql = "SELECT consent_code, count(*) FROM " + SUBJECTS + " WHERE study_id = ? "
                    + "GROUP BY consent_code ORDER BY length(consent_code), consent_code";
            Map<String, Long> groups = new LinkedHashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, studyId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        groups.put(rs.getString(1), rs.getLong(2));
                    }
                }
                return groups;
            } catch (SQLException e) {
                throw new InfrastructureException("Could not read the consent groups of " + studyId + ": " + e.getMessage(), e);
            }
        }

        /** How a prepared study's source rows resolve to its participants. */
        public StudyStats studyStats(String studyId) {
            String sql = "SELECT count(*), count(s.hpds_id), count(*) FILTER (WHERE s.hpds_id IS NULL), "
                    + "       count(DISTINCT x.subj) FILTER (WHERE s.hpds_id IS NULL), count(*) FILTER (WHERE x.both_values) "
                    + "FROM (" + rowsOf(List.of(studyId), false) + ") x "
                    + "LEFT JOIN " + SUBJECTS + " s ON s.study_id = x.study AND s.source_id = x.subj";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                return new StudyStats(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
            } catch (SQLException e) {
                throw new InfrastructureException("Could not count the harmonized rows of " + studyId + ": " + e.getMessage(), e);
            }
        }

        /**
         * Writes a prepared study's rows for one consent group as allConcepts CSV (every field quoted,
         * no header: {@code hpds_id, concept_path, nval, tval, 0}) and returns how many.
         */
        public long copyConsentGroup(String studyId, String consentCode, OutputStream out) throws IOException {
            return copy("COPY (SELECT s.hpds_id, x.path, x.nval, x.tval, '0' "
                    + "FROM (" + rowsOf(List.of(studyId), true) + ") x "
                    + "JOIN " + SUBJECTS + " s ON s.study_id = x.study AND s.source_id = x.subj "
                    + "WHERE s.consent_code = " + literal(consentCode)
                    + ") TO STDOUT WITH (FORMAT csv, FORCE_QUOTE *)", out);
        }

        /** Every study accession in the data, with its rows (those with a value). */
        public Map<String, Long> accessions() {
            if (datasets.isEmpty()) {
                return Map.of();
            }
            String sql = "SELECT study, sum(n) FROM (" + datasets.stream()
                    .map(d -> "SELECT d." + COL_STUDY + " AS study, count(*) AS n FROM " + d.qualifiedName() + " d WHERE "
                            + HarmonizedDataset.hasValueCondition("d") + " GROUP BY 1")
                    .collect(Collectors.joining(" UNION ALL ")) + ") x GROUP BY study ORDER BY study";
            Map<String, Long> counts = new LinkedHashMap<>();
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    counts.put(rs.getString(1) == null ? "" : rs.getString(1), rs.getLong(2));
                }
                return counts;
            } catch (SQLException e) {
                throw new InfrastructureException("Could not list the study accessions in " + schema + ": " + e.getMessage(), e);
            }
        }

        /**
         * The source's data dictionary as the legacy {@code hrmn_metadata.json}: a JSON array of
         * {@code {dataset_ref, name, display, concept_type, concept_path, metadata: {description}}}.
         * Null when the dump had no {@code dict.metadata}.
         */
        public String metadataJson() {
            if (!tableExists(METADATA_TABLE)) {
                return null;
            }
            String sql = "SELECT coalesce(json_agg(meta), '[]'::json)::text FROM (SELECT dataset_ref, name, display, "
                    + "concept_type, concept_path, json_build_object('description', description) AS metadata FROM "
                    + quoteIdentifier(schema) + "." + quoteIdentifier(METADATA_TABLE) + ") meta";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                return rs.getString(1);
            } catch (SQLException e) {
                throw new InfrastructureException("Could not read " + schema + "." + METADATA_TABLE + ": " + e.getMessage(), e);
            }
        }

        // ---- parity check ---------------------------------------------------------------------------

        /** Loads a legacy allConcepts CSV ({@code hpds_id, concept_path, nval, tval, start}) and returns its rows. */
        public long loadLegacy(InputStream csv) throws IOException {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS pg_temp." + LEGACY);
                st.execute("CREATE TEMP TABLE " + LEGACY
                        + " (hpds_id TEXT, concept_path TEXT, nval TEXT, tval TEXT, start_time TEXT)");
                return conn.unwrap(PGConnection.class).getCopyAPI()
                        .copyIn("COPY " + LEGACY + " FROM STDIN WITH (FORMAT csv)", csv);
            } catch (SQLException e) {
                throw new InfrastructureException("Could not load the legacy allConcepts file: " + e.getMessage(), e);
            }
        }

        /**
         * Per concept path, the loaded legacy file against what the prepared studies' rows produce now.
         * Ordered by path; a path on one side only has null for the other.
         */
        public List<ConceptParity> compareWithLegacy(Collection<String> studyIds) {
            String legacyRows = "SELECT l.hpds_id, " + HarmonizedDataset.conceptPathExpression("l") + " AS path, "
                    + "coalesce(l.nval, '') AS nval, coalesce(l.tval, '') AS tval FROM " + LEGACY + " l "
                    + "WHERE nullif(trim(l.concept_path), '') IS NOT NULL";
            String currentRows = "SELECT s.hpds_id::text AS hpds_id, x.path, x.nval, x.tval FROM ("
                    + rowsOf(studyIds, true) + ") x JOIN " + SUBJECTS + " s ON s.study_id = x.study AND s.source_id = x.subj";
            String sql = "WITH cur AS (" + aggregate(currentRows) + "), leg AS (" + aggregate(legacyRows) + ") "
                    + "SELECT coalesce(cur.path, leg.path), "
                    + "leg.n, leg.participants, leg.numeric_rows, leg.numeric_sum, leg.text_values, leg.text_digest, "
                    + "cur.n, cur.participants, cur.numeric_rows, cur.numeric_sum, cur.text_values, cur.text_digest "
                    + "FROM cur FULL JOIN leg ON leg.path = cur.path ORDER BY 1";
            List<ConceptParity> out = new ArrayList<>();
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    out.add(new ConceptParity(rs.getString(1), aggregateAt(rs, 2), aggregateAt(rs, 8)));
                }
                return out;
            } catch (SQLException e) {
                throw new InfrastructureException("Could not compare with the legacy allConcepts: " + e.getMessage(), e);
            }
        }

        private static String aggregate(String rows) {
            String numeric = "CASE WHEN r.nval ~ '^\\s*[-+]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][-+]?[0-9]+)?\\s*$' "
                    + "THEN r.nval::numeric END";
            return "SELECT r.path, count(*) AS n, count(DISTINCT r.hpds_id) AS participants, "
                    + "count(" + numeric + ") AS numeric_rows, sum(" + numeric + ") AS numeric_sum, "
                    + "count(*) FILTER (WHERE r.tval <> '') AS text_values, "
                    + "md5(string_agg(r.tval, E'\\n' ORDER BY r.tval) FILTER (WHERE r.tval <> '')) AS text_digest "
                    + "FROM (" + rows + ") r GROUP BY r.path";
        }

        private static ConceptAggregate aggregateAt(ResultSet rs, int first) throws SQLException {
            if (rs.getObject(first) == null) {
                return null;
            }
            return new ConceptAggregate(rs.getLong(first), rs.getLong(first + 1), rs.getLong(first + 2),
                    rs.getBigDecimal(first + 3), rs.getLong(first + 4), rs.getString(first + 5));
        }

        // ---------------------------------------------------------------------------------------------

        /**
         * Every data set's rows for {@code studyIds} that pass the legacy filter, as
         * {@code (study, subj, path, nval, tval, both_values)}; with {@code formatted}, the path and
         * values in their allConcepts form.
         */
        private String rowsOf(Collection<String> studyIds, boolean formatted) {
            if (datasets.isEmpty()) {
                throw new IllegalStateException("scanDatasets() found no data set tables in " + schema);
            }
            String studies = studyIds.stream().map(HarmonizedDataset::literal).collect(Collectors.joining(", "));
            return datasets.stream().map(d -> "SELECT d." + COL_STUDY + " AS study, " + d.subjectIdExpression("d") + " AS subj, "
                            + (formatted
                                ? HarmonizedDataset.conceptPathExpression("d") + " AS path, "
                                    + HarmonizedDataset.nvalExpression("d") + " AS nval, "
                                    + HarmonizedDataset.tvalExpression("d") + " AS tval, "
                                : "")
                            + HarmonizedDataset.bothValuesCondition("d") + " AS both_values "
                            + "FROM " + d.qualifiedName() + " d "
                            + "WHERE d." + COL_STUDY + " IN (" + studies + ") AND " + HarmonizedDataset.hasValueCondition("d"))
                    .collect(Collectors.joining(" UNION ALL "));
        }

        private boolean tableExists(String table) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM information_schema.tables WHERE table_schema = ? AND table_name = ?")) {
                ps.setString(1, schema);
                ps.setString(2, table);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            } catch (SQLException e) {
                throw new InfrastructureException("Could not look up " + schema + "." + table + ": " + e.getMessage(), e);
            }
        }

        private long copy(String sql, OutputStream out) throws IOException {
            try {
                return conn.unwrap(PGConnection.class).getCopyAPI().copyOut(sql, out);
            } catch (SQLException e) {
                throw new InfrastructureException("COPY from the participant DB failed: " + e.getMessage(), e);
            }
        }

        /** Drops the temp tables and returns the connection to the pool. */
        @Override
        public void close() {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS pg_temp." + SUBJECTS + ", pg_temp." + LEGACY);
            } catch (SQLException ignored) {
                // The connection may be broken; closing it below is what matters.
            } finally {
                try {
                    conn.close();
                } catch (SQLException ignored) {
                    // Nothing more to release.
                }
            }
        }
    }
}

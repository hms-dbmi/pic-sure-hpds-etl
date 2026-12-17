package edu.harvard.hms.dbmi.avillach.hpds.etl.repository;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The SQL fragments; {@link edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.HarmonizedAllConceptsJobIT} runs them. */
class HarmonizedDatasetTest {

    @Test
    void a_numeric_subject_id_is_rendered_without_a_fraction() {
        assertThat(new HarmonizedDataset("s", "t", "numeric").subjectIdExpression("d"))
                .isEqualTo("(d.dbgap_subject_id::numeric)::bigint::text");
        assertThat(new HarmonizedDataset("s", "t", "integer").subjectIdExpression("d"))
                .isEqualTo("(d.dbgap_subject_id::numeric)::bigint::text");
    }

    @Test
    void a_text_subject_id_is_trimmed() {
        assertThat(new HarmonizedDataset("s", "t", "text").subjectIdExpression("d")).isEqualTo("trim(d.dbgap_subject_id::text)");
        assertThat(new HarmonizedDataset("s", "t", "character varying").subjectIdExpression("d"))
                .isEqualTo("trim(d.dbgap_subject_id::text)");
    }

    @Test
    void identifiers_and_literals_are_quoted() {
        assertThat(new HarmonizedDataset("harmonized_dcc", "blood \"pressure\"", "text").qualifiedName())
                .isEqualTo("\"harmonized_dcc\".\"blood \"\"pressure\"\"\"");
        assertThat(HarmonizedDataset.literal("it's")).isEqualTo("'it''s'");
    }

    @Test
    void the_concept_path_has_its_backslashes_replaced_and_both_ends_closed() {
        String expr = HarmonizedDataset.conceptPathExpression("d");

        assertThat(expr).contains("replace(trim(d.concept_path), '\\', 'µ')").startsWith("(CASE").endsWith("END)");
    }
}

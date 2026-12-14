package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.DccRelease.DataDictionary;
import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.DccRelease.Decoded;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The release-reading rules ported from the legacy HarmonizedMappingGenerator. */
class DccReleaseTest {

    private static final String EAV = "topmed_dcc_harmonized_demographic_v4_2020-04-24_eav.txt";

    @Test
    void names_the_data_set_and_its_dictionary_as_the_legacy_job_did() {
        assertThat(DccRelease.datasetName(EAV)).isEqualTo("demographic");
        assertThat(DccRelease.datasetName("topmed_dcc_harmonized_atherosclerosis_events_prior_v1_2020-04-24_eav.txt"))
                .isEqualTo("atherosclerosis_events_prior");
        assertThat(DccRelease.datasetName("topmed_dcc_harmonized_lipids_v12_2019-06-28_eav.txt")).isEqualTo("lipids");
        assertThat(DccRelease.datasetName("topmed_dcc_harmonized_sleep_eav.txt")).isEqualTo("sleep");
        assertThat(DccRelease.dataDictionaryFor(EAV)).isEqualTo("topmed_dcc_harmonized_demographic_v4_2020-04-24_variable_DD.txt");
        assertThat(DccRelease.conceptPath("demographic", "sex")).isEqualTo("\\DCC Harmonized data set\\demographic\\sex\\");
    }

    @Test
    void reads_encodings_from_column_nine_on_and_drops_a_variable_encoded_twice() {
        DataDictionary dd = DccRelease.parseDataDictionary(List.of(
                "variable\tdescription\ttype",
                "sex\tSex\tENCODED\ta\tb\tc\td\te\t1=Male\t2=Female\r",
                "age\tAge\tdecimal",
                "race\tRace\tencoded\ta\tb\tc\td\te\t1=White\tbroken",
                "race\tRace\tencoded\ta\tb\tc\td\te\t1=Black",
                ""));

        assertThat(dd.variable("sex").codes()).isEqualTo(Map.of("1", "Male", "2", "Female"));
        assertThat(dd.variable("age").isNumeric()).isTrue();
        assertThat(dd.variable("race").isEncoded()).isTrue();
        assertThat(dd.variable("race").codes()).isEmpty();
        assertThat(dd.encodedTwice()).isEqualTo(Set.of("race"));
        assertThat(dd.badCodes()).containsExactly("race: broken");
    }

    @Test
    void decodes_then_keeps_numbers_numeric_and_anything_else_as_text() {
        DataDictionary dd = DccRelease.parseDataDictionary(List.of("h",
                "sex\tSex\tencoded\ta\tb\tc\td\te\t1=Male", "age\tAge\tdecimal"));

        assertThat(DccRelease.decode(dd.variable("sex"), " 1 ")).isEqualTo(new Decoded(null, "Male", false));
        assertThat(DccRelease.decode(dd.variable("sex"), "9")).isEqualTo(new Decoded(null, "9", true));
        assertThat(DccRelease.decode(dd.variable("age"), "54.50").nval()).isEqualByComparingTo(new BigDecimal("54.5"));
        assertThat(DccRelease.decode(dd.variable("age"), "NA")).isEqualTo(new Decoded(null, "NA", false));
        assertThat(DccRelease.decode(null, "120")).isEqualTo(new Decoded(null, "120", false));
    }

    @Test
    void the_longest_known_study_name_wins_a_subject_key() {
        var keys = new DccRelease.SubjectKeys(Set.of("HCHS", "HCHS_SOL", "FHS"));

        assertThat(keys.split("HCHS_SOL_1234")).containsExactly("HCHS_SOL", "1234");
        assertThat(keys.split("HCHS_9")).containsExactly("HCHS", "9");
        assertThat(keys.split("FHS_A_B")).containsExactly("FHS", "A_B");
        assertThat(keys.split("ARIC_1")).isNull();
        assertThat(keys.split("FHS_")).isNull();
    }

    @Test
    void takes_the_key_from_column_two_and_the_variable_and_value_from_the_last_two() {
        assertThat(DccRelease.parseEavLine("x\tFHS_1\tmore\tsex\t2\r"))
                .isEqualTo(new DccRelease.EavValue("FHS_1", "sex", "2"));
        assertThat(DccRelease.parseEavLine("short")).isNull();
    }

    @Test
    void escapes_copy_fields() {
        assertThat(DccRelease.copyField("\\a\tb\nc\rd")).isEqualTo("\\\\a\\tb\\nc\\rd");
        assertThat(DccRelease.copyField(null)).isEqualTo("\\N");
    }

    @Test
    void looks_up_columns_ignoring_case() {
        assertThat(DccRelease.column(Map.of("SUBJECT_ID", "S1"), "subject_id")).isEqualTo("S1");
        assertThat(DccRelease.column(Map.of("x", "1"), "subject_id")).isNull();
    }
}

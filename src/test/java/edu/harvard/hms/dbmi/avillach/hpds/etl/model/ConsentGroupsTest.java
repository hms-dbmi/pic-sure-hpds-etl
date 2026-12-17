package edu.harvard.hms.dbmi.avillach.hpds.etl.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConsentGroupsTest {

    @Test
    void a_dbgap_consent_groups_partition_is_the_study_and_its_code() {
        assertThat(ConsentGroups.partition("phs000001", "1")).isEqualTo("phs000001.c1");
        assertThat(ConsentGroups.isPublic("1")).isFalse();
    }

    @Test
    void a_public_studys_partition_is_its_study_id() {
        assertThat(ConsentGroups.partition("ORCHID", ConsentGroups.PUBLIC_CONSENT_CODE)).isEqualTo("ORCHID");
        assertThat(ConsentGroups.isPublic("public")).isTrue();
    }

    @Test
    void only_a_public_study_may_have_a_non_phs_id() {
        assertThat(StudyIds.isValid("phs000001", false)).isTrue();
        assertThat(StudyIds.isValid("ORCHID", false)).isFalse();
        assertThat(StudyIds.isValid("ORCHID_1-a", true)).isTrue();
        assertThat(StudyIds.isValid("phs000001", true)).isTrue();
        assertThat(StudyIds.isValid("ORCHID.v1", true)).isFalse();
        assertThat(StudyIds.isValid("_global", true)).isFalse();
        assertThat(StudyIds.isWellFormed("ORCHID")).isTrue();
        assertThat(StudyIds.isWellFormed("a/b")).isFalse();
    }
}

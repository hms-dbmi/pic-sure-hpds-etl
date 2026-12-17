package edu.harvard.hms.dbmi.avillach.hpds.etl.model;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SstrFilesTest {

    @Test
    void sstr_discovery_accepts_all_three_naming_families_case_insensitively() {
        assertThat(SstrFiles.isSstrFor("sstr_phs000200.v13.txt", "phs000200")).isTrue();
        assertThat(SstrFiles.isSstrFor("SSTR__sstr_phs000281.v8.txt", "phs000281")).isTrue();
        assertThat(SstrFiles.isSstrFor("BDC-ingestion-only__sstr_phs000675.v4.txt", "phs000675")).isTrue();
        assertThat(SstrFiles.isSstrFor("SSTR_phs000557.v7.txt", "phs000557")).isTrue();
        // wrong study, wrong extension, unrelated names
        assertThat(SstrFiles.isSstrFor("sstr_phs000200.v13.txt", "phs000999")).isFalse();
        assertThat(SstrFiles.isSstrFor("sstr_phs000200.v13.csv", "phs000200")).isFalse();
        assertThat(SstrFiles.isSstrFor("notes_phs000200.txt", "phs000200")).isFalse();
    }

    @Test
    void sstr_discovery_accepts_a_telemetry_report_named_for_the_study() {
        assertThat(SstrFiles.isSstrFor("phs000200.v13_telemetry_report.tsv", "phs000200")).isTrue();
        assertThat(SstrFiles.isSstrFor("PHS000200_Telemetry_Report.TSV", "phs000200")).isTrue();
        // must start with the study id, and be the .tsv
        assertThat(SstrFiles.isSstrFor("x_phs000200_telemetry_report.tsv", "phs000200")).isFalse();
        assertThat(SstrFiles.isSstrFor("phs000200_telemetry_report.tsv", "phs000999")).isFalse();
        assertThat(SstrFiles.isSstrFor("phs000200_telemetry_report.txt", "phs000200")).isFalse();
    }

    @Test
    void the_canonical_sstr_is_preferred_then_the_telemetry_report_then_flattened_copies() {
        assertThat(SstrFiles.preference("sstr_phs000200.v13.txt")).isEqualTo(0);
        assertThat(SstrFiles.preference("phs000200.v13_telemetry_report.tsv")).isEqualTo(1);
        assertThat(SstrFiles.preference("SSTR__sstr_phs000200.v13.txt")).isEqualTo(2);
        assertThat(SstrFiles.preference("BDC-ingestion-only__sstr_phs000200.v13.txt")).isEqualTo(2);
    }

    @Test
    void canonical_sstr_name_is_preferred_over_flattened_copies() {
        assertThat(SstrFiles.isCanonicalName("sstr_phs000557.v8.txt")).isTrue();
        assertThat(SstrFiles.isCanonicalName("SSTR__phs000557.v7.txt")).isFalse();
        assertThat(SstrFiles.isCanonicalName("BDC-ingestion-only__sstr_phs000675.v4.txt")).isFalse();
    }

    @Test
    void pick_takes_the_preferred_name_then_the_first_by_name() {
        assertThat(SstrFiles.pick(List.of("SSTR__sstr_phs000200.v13.txt", "phs000200.v13_telemetry_report.tsv",
                "sstr_phs000200.v14.txt", "sstr_phs000200.v13.txt", "notes.txt"), "phs000200"))
                .contains("sstr_phs000200.v13.txt");
        assertThat(SstrFiles.pick(List.of("SSTR__sstr_phs000200.v13.txt", "BDC-ingestion-only__sstr_phs000200.v13.txt"),
                "phs000200")).contains("BDC-ingestion-only__sstr_phs000200.v13.txt");
        assertThat(SstrFiles.pick(List.of("notes.txt"), "phs000200")).isEmpty();
    }
}

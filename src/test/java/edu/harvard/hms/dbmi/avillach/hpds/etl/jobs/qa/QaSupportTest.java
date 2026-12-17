package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.qa;

import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputRow;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class QaSupportTest {

    private static ManagedInputRow row(String studyId, String studyType, boolean ready) {
        return new ManagedInputRow("ABV", studyId, "", "", "", "", "", "", studyType, "", "", "", "", "", "", "", "",
                "", "", "", "", "", "", ready, false);
    }

    @Test
    void selects_ready_studies_but_never_a_public_one() {
        List<ManagedInputRow> rows = List.of(row("phs000001", "", true), row("ORCHID", "Public", true),
                row("phs000002", "", false));

        assertThat(QaSupport.select(rows, Set.of())).extracting(ManagedInputRow::studyId).containsExactly("phs000001");
        assertThat(QaSupport.select(rows, Set.of("ORCHID"))).isEmpty();
    }
}

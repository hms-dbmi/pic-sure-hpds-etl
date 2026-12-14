package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputRow;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * The TOPMed DCC harmonized phenotypes ({@code \DCC Harmonized data set\}): studies marked
 * {@code DCC Harmonized = Yes} in managed inputs. Source data:
 * {@code {DATA_ROOT}/dcc_harmonized/DCC_harmonized_backup.sql}, the legacy {@code dccharmonized}
 * database, whose {@code decoded.*} tables hold one row per value keyed by
 * {@code (source_study_accession, dbgap_subject_id)}.
 *
 * <p>MAYOVTE (phs000289, phs001402) is never harmonized: its consents are not compatible, so the
 * legacy jobs skipped it everywhere.
 */
@Component
public class DccHarmonization implements HarmonizationSource {

    public static final String ID = "dcc";

    private static final Set<String> MAYOVTE = Set.of("phs000289", "phs001402");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String managedInputsColumn() {
        return "DCC Harmonized";
    }

    @Override
    public boolean isFlagged(ManagedInputRow row) {
        return row.dccHarmonized() != null && row.dccHarmonized().trim().equalsIgnoreCase("yes");
    }

    @Override
    public Set<String> excludedStudies() {
        return MAYOVTE;
    }

    @Override
    public String rootDirName() {
        return "dcc_harmonized";
    }
}

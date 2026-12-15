package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputRow;

import java.util.Set;

/**
 * One harmonization methodology: a data set built across studies whose rows are written into each
 * source study's own consent partitions, so they share that study's consents. DCC is the first
 * ({@link DccHarmonization}); a new methodology is a new bean implementing this, and the jobs and
 * pipelines pick it up by {@link #id()}.
 *
 * <p>Its source data is loaded into the participant DB as schema {@link #schema()} by
 * {@code etl-runners/participant-db/harmonized-load.sh}. Every table in that schema whose name does
 * not start with {@code _} is a data set with the columns in {@link edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataset#REQUIRED_COLUMNS}.
 */
public interface HarmonizationSource {

    /** Short id, as {@code --harmonization} takes it: lowercase letters, digits and {@code _}. */
    String id();

    /** The managed-inputs column marking a study as part of this harmonization ({@code Yes}). */
    String managedInputsColumn();

    /** Whether managed inputs mark {@code row} as part of this harmonization. */
    boolean isFlagged(ManagedInputRow row);

    /** Studies never harmonized, whatever managed inputs say. */
    Set<String> excludedStudies();

    /** The participant-DB schema holding the loaded source data. */
    default String schema() {
        return "harmonized_" + id();
    }

    /**
     * Suffix of the source file this harmonization writes into each consent folder:
     * {@code {study}_allConcepts_c{code}_{suffix}.csv}.
     */
    default String outputSuffix() {
        return id();
    }

    /** Folder under DATA_ROOT holding the harmonization's own files (source dump, metadata, releases). */
    String rootDirName();
}

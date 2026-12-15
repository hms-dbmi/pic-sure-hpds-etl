package edu.harvard.hms.dbmi.avillach.hpds.etl.model;

public final class ConceptPaths {

    private ConceptPaths() {}

    public static final String CONSENTS = "µ_consentsµ";
    public static final String SOURCE_SUBJECT_ID = "µ_source_subject_idµ";
    public static final String SOURCE_SAMPLE_ID = "µ_source_sample_idµ";
    /** The root every indexed participant has (value {@code TRUE}); also the prefix of the per-study paths. */
    public static final String STUDIES_CONSENTS = "µ_studies_consentsµ";
}

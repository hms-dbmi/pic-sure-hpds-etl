package edu.harvard.hms.dbmi.avillach.hpds.etl.model;

/**
 * How a study's consent groups are named downstream. A dbGaP study's consent group is
 * {@code {study_id}.c{code}}. A public study (managed-inputs Study Type {@code public}) has no
 * consent groups: all its participants hold the one consent code {@value #PUBLIC_CONSENT_CODE},
 * with a blank abbreviation, and its partition is the study id alone.
 *
 * <p>The consent code, not managed inputs, is what marks a public study from the participant DB
 * on, so every job that names partitions reads it from the {@code consents} rows it already has.
 * Its allConcepts folder follows the ordinary {@code c{code}} rule ({@code cpublic}).
 */
public final class ConsentGroups {

    /** The consent code every participant of a public study holds. */
    public static final String PUBLIC_CONSENT_CODE = "public";

    private ConsentGroups() {
    }

    /** Whether a consent code is a public study's. */
    public static boolean isPublic(String consentCode) {
        return PUBLIC_CONSENT_CODE.equals(consentCode);
    }

    /**
     * The partition, and {@code _consents} value, of a consent group: {@code {study_id}.c{code}}, or
     * the study id alone for a public study.
     */
    public static String partition(String studyId, String consentCode) {
        return isPublic(consentCode) ? studyId : studyId + ".c" + consentCode;
    }
}

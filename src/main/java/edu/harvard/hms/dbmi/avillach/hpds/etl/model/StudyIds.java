package edu.harvard.hms.dbmi.avillach.hpds.etl.model;

import java.util.regex.Pattern;

/**
 * Which study ids are valid. A dbGaP study's id is {@code phs} and six digits. A public study's
 * (managed-inputs Study Type {@code public}) can be any id that is safe as a folder name, an S3 key
 * part and a partition: letters, digits, {@code _} and {@code -}, starting with a letter or digit.
 * It has no period: its partition is the id alone, where a dbGaP study's is {@code {id}.c{code}}.
 *
 * <p>The shell and Terraform guards mirror these two patterns.
 */
public final class StudyIds {

    public static final Pattern DBGAP = Pattern.compile("phs\\d{6}");
    public static final Pattern PUBLIC = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*");

    private StudyIds() {
    }

    /** Whether {@code studyId} is valid for a study that is, or is not, public. */
    public static boolean isValid(String studyId, boolean isPublic) {
        return studyId != null && (isPublic ? PUBLIC : DBGAP).matcher(studyId).matches();
    }

    /**
     * Whether {@code studyId} could name any study, public or not. For a job that learns whether
     * its study is public only from the participant DB, which then checks {@link #isValid}.
     */
    public static boolean isWellFormed(String studyId) {
        return studyId != null && (DBGAP.matcher(studyId).matches() || PUBLIC.matcher(studyId).matches());
    }

    /** What {@link #isValid} requires, for messages. */
    public static String describe(boolean isPublic) {
        return isPublic ? "letters, digits, _ and - (starting with a letter or digit)" : "phs###### (6 digits)";
    }
}

package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.participants;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.DataException;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.DelimitedReader;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.AbstractJob;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobContext;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExpectations;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobType;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ParamSpec;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.util.BatchOps;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.util.Strings;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.validation.ValidationReport;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.Consent;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.ConsentGroups;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.Sample;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.StudyIds;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.ConsentRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.ParticipantRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.SampleRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * PERMANENT. Loads a public study's participants (managed-inputs Study Type {@code public}) into the
 * {@code participants}, {@code consents} and {@code samples} RDS tables. A public study aligns to
 * nothing else, so its participants are indexed straight from its own patient ids:
 *
 * <ul>
 *   <li>one {@code participants} row per distinct id in the first column of {@code --input}, with
 *       {@code source} = the study id (reusing the HPDS id a previous load gave it);</li>
 *   <li>one {@code consents} row per participant, consent code
 *       {@value ConsentGroups#PUBLIC_CONSENT_CODE} and a blank abbreviation: the study has no
 *       consent groups, and its partition is the study id alone;</li>
 *   <li>with {@code --genomic true} (managed-inputs Data Type {@code P/G}), one {@code samples} row
 *       per participant whose sample id is its subject id, with {@code sample_source} = the study id.</li>
 * </ul>
 *
 * <p>The permanent pipeline passes the study's single decoded data CSV, whose first column holds
 * the patient ids; the migration passes its legacy patient mapping ({@code --header false}).
 * Blank ids and rows starting with {@code #} are skipped, as all-concepts-data-generator skips them.
 *
 * <p>Like the SSTR load, every run purges the study's {@code consents} and {@code samples} first,
 * in the same transaction as the load, so a failure leaves RDS unchanged.
 *
 * <p>Enabled by {@code etl.jobs.public-populate-rds-participants.enabled=true}.
 */
@Component
@ConditionalOnProperty(name = "etl.jobs.public-populate-rds-participants.enabled", havingValue = "true")
public class PublicPopulateRdsParticipantsJob extends AbstractJob<PublicPopulateRdsParticipantsJob.Output> {

    /** Whether the first line of {@code --input} is a header. */
    public static final String PARAM_HEADER = "header";
    private static final int DEFAULT_BATCH_SIZE = 1000;

    private final IoResolver io;
    private final DelimitedReader delimitedReader;
    private final ParticipantRepository participants;
    private final ConsentRepository consents;
    private final SampleRepository samples;
    private final TransactionTemplate tx;

    public PublicPopulateRdsParticipantsJob(IoResolver io,
                                            DelimitedReader delimitedReader,
                                            ParticipantRepository participants,
                                            ConsentRepository consents,
                                            SampleRepository samples,
                                            PlatformTransactionManager txManager) {
        this.io = io;
        this.delimitedReader = delimitedReader;
        this.participants = participants;
        this.consents = consents;
        this.samples = samples;
        this.tx = new TransactionTemplate(txManager);
    }

    @Override
    public String name() {
        return "public-populate-rds-participants";
    }

    @Override
    public JobType type() {
        return JobType.PERMANENT;
    }

    @Override
    public JobExpectations expectations() {
        return JobExpectations.of(
                List.of(
                        ParamSpec.required("input",
                                "Comma-delimited CSV whose first column holds the study's patient ids "
                                        + "(local path or s3:// URI)",
                                "s3://bucket/ORCHID/decoded_data/ORCHID.csv"),
                        ParamSpec.required("study-id",
                                "The public study's id: " + StudyIds.describe(true), "ORCHID"),
                        ParamSpec.optional("batch-size", "Rows per batch insert", "1000"),
                        ParamSpec.optional(SstrPopulateRdsParticipantsJob.PARAM_GENOMIC,
                                "true when the study's managed-inputs Data Type includes G (P/G): each "
                                        + "participant then gets a sample whose id is its subject id. Default false",
                                "true"),
                        ParamSpec.optional(PARAM_HEADER,
                                "Whether the input's first line is a header (default true)", "false")),
                List.of("participants/consents/samples upserted in RDS from the input's first column; "
                        + "existing consents and samples for --study-id are purged and repopulated"));
    }

    @Override
    protected void validateInput(JobContext ctx, ValidationReport report) {
        ctx.get("study-id").ifPresent(studyId -> {
            if (!StudyIds.isValid(studyId, true)) {
                report.error("BAD_STUDY_ID",
                        "study-id must be " + StudyIds.describe(true) + ", got: " + studyId, "--study-id");
            }
        });
        ctx.get("batch-size").ifPresent(bs -> {
            try {
                if (Integer.parseInt(bs) <= 0) {
                    report.error("BAD_BATCH_SIZE", "batch-size must be positive, got: " + bs, "--batch-size");
                }
            } catch (NumberFormatException e) {
                report.error("BAD_BATCH_SIZE", "batch-size must be an integer, got: " + bs, "--batch-size");
            }
        });
        validateBooleanParam(ctx, report, SstrPopulateRdsParticipantsJob.PARAM_GENOMIC);
        validateBooleanParam(ctx, report, PARAM_HEADER);
    }

    @Override
    protected Output execute(JobContext ctx) {
        String input = ctx.require("input");
        String studyId = ctx.require("study-id");
        int batchSize = Integer.parseInt(ctx.get("batch-size", String.valueOf(DEFAULT_BATCH_SIZE)));
        boolean genomic = ctx.getBoolean(SstrPopulateRdsParticipantsJob.PARAM_GENOMIC, false);
        boolean header = ctx.getBoolean(PARAM_HEADER, true);

        // The whole purge + load is one transaction: any DataException rolls it all back.
        return tx.execute(status -> load(input, studyId, batchSize, genomic, header));
    }

    private Output load(String input, String studyId, int batchSize, boolean genomic, boolean header) {
        Set<String> subjectIds = new LinkedHashSet<>();
        long rowsRead = 0;
        long rowsSkipped = 0;

        InputStream in = io.openInput(input);
        try (Stream<List<String>> rows = delimitedReader.streamRows(in, DelimitedReader.COMMA)) {
            boolean first = true;
            for (List<String> row : (Iterable<List<String>>) rows::iterator) {
                if (first && header) {
                    first = false;
                    continue;
                }
                first = false;
                rowsRead++;
                String id = row.isEmpty() ? null : Strings.trimToNull(row.get(0));
                if (id == null || id.charAt(0) == '#') {
                    rowsSkipped++;
                    continue;
                }
                subjectIds.add(id);
            }
        }

        if (subjectIds.isEmpty()) {
            throw new DataException("Input yielded no patient ids (" + rowsRead + " data row(s) read); refusing to "
                    + "purge existing consents for study " + studyId + ". Check that the file is complete.");
        }

        consents.deleteByStudyId(studyId);
        samples.deleteByStudyId(studyId);

        // The study is its participants' alignment source: their ids are unique only within it.
        ParticipantRepository.Resolution resolution = participants.resolveOrCreate(subjectIds, studyId, batchSize);
        Map<String, Long> idBySubject = resolution.idsBySourceId();

        List<Consent> consentRows = subjectIds.stream()
                .map(id -> new Consent(idBySubject.get(id), studyId, ConsentGroups.PUBLIC_CONSENT_CODE, ""))
                .toList();
        long consentsWritten = BatchOps.upsertInChunks(consents::batchUpsert, consentRows, batchSize,
                ConsentRepository.KEY_ORDER);

        long samplesInserted = 0;
        if (genomic) {
            // A public genomic study's sample ids are its subject ids.
            List<Sample> sampleRows = subjectIds.stream()
                    .map(id -> new Sample(idBySubject.get(id), studyId, id, studyId))
                    .toList();
            samplesInserted = BatchOps.upsertInChunks(samples::batchUpsert, sampleRows, batchSize,
                    SampleRepository.KEY_ORDER);
        }

        log.info("Read {} row(s) for {} participant(s) ({} skipped); {} new participant(s), {} consent row(s), "
                        + "{} sample row(s) inserted",
                rowsRead, subjectIds.size(), rowsSkipped, resolution.inserted(), consentsWritten, samplesInserted);
        return new Output(rowsRead, rowsSkipped, subjectIds.size(), resolution.inserted(), consentsWritten,
                genomic ? subjectIds.size() : 0, samplesInserted, genomic,
                Map.of(ConsentGroups.PUBLIC_CONSENT_CODE, (long) subjectIds.size()));
    }

    @Override
    protected void validateOutput(Output output, JobContext ctx, ValidationReport report) {
        // An empty input never gets here: load() throws before the purge.
        output.countsByConsentGroup().forEach((group, count) ->
                report.info("CONSENT_CODE_COUNT", group + ": " + count + " participant(s)"));
        if (output.rowsSkipped() > 0) {
            report.warning("BLANK_PATIENT_IDS", output.rowsSkipped()
                    + " row(s) had a blank first column, or one starting with #, and were skipped");
        }
    }

    /**
     * The same metrics as sstr-populate-rds-participants, so its runner's validate.sh checks both:
     * {@code samplesSeen} and {@code sampleIdColumn} describe the subject ids used as sample ids.
     */
    @Override
    protected void report(Output output, JobResult.Builder builder) {
        builder.metric("rowsRead", output.rowsRead())
                .metric("rowsSkipped", output.rowsSkipped())
                .metric("distinctParticipants", output.distinctParticipants())
                .metric("participantsInserted", output.participantsInserted())
                .metric("consentsWritten", output.consentsWritten())
                .metric("samplesSeen", output.samplesSeen())
                .metric("samplesInserted", output.samplesInserted())
                .metric("sampleIdColumn", output.sampleIdColumn())
                .metric("countsByConsentGroup", output.countsByConsentGroup());
    }

    /** Immutable result of {@link #execute}; inspected by {@link #validateOutput}/{@link #report}. */
    public record Output(long rowsRead,
                         // rows with a blank first column, or one starting with #
                         long rowsSkipped,
                         long distinctParticipants,
                         long participantsInserted,
                         long consentsWritten,
                         // samples to write: one per participant for a genomic study, else 0
                         long samplesSeen,
                         long samplesInserted,
                         // whether the study has sample ids at all (it is genomic)
                         boolean sampleIdColumn,
                         Map<String, Long> countsByConsentGroup) {
    }
}

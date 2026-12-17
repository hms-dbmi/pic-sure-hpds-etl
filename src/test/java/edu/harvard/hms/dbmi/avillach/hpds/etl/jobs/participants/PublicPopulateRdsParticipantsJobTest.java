package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.participants;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.harvard.hms.dbmi.avillach.hpds.etl.config.EtlProperties;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.DelimitedReader;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.report.ReportWriter;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.Consent;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.ConsentGroups;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.Sample;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.ConsentRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.ParticipantRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.SampleRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.support.JobTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link PublicPopulateRdsParticipantsJob}: the patient ids it indexes, the one
 * {@code public} consent per participant, a genomic study's subject ids as sample ids, and its
 * checks. The repositories are mocked; the purge-and-load transaction is the SSTR job's, covered
 * by {@link SstrPopulateRdsParticipantsJobIT}.
 */
class PublicPopulateRdsParticipantsJobTest {

    private ParticipantRepository participants;
    private ConsentRepository consents;
    private SampleRepository samples;
    private final List<Consent> consentRows = new ArrayList<>();
    private final List<Sample> sampleRows = new ArrayList<>();
    private JobExecutor executor;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        participants = mock(ParticipantRepository.class);
        consents = mock(ConsentRepository.class);
        samples = mock(SampleRepository.class);
        when(participants.resolveOrCreate(any(), anyString(), anyInt())).thenAnswer(inv -> {
            Map<String, Long> ids = new LinkedHashMap<>();
            for (String id : (Collection<String>) inv.getArgument(0)) {
                ids.put(id, (long) ids.size() + 1);
            }
            return new ParticipantRepository.Resolution(ids, ids.size());
        });
        when(consents.batchUpsert(anyList())).thenAnswer(inv -> {
            consentRows.addAll(inv.getArgument(0));
            return ((List<?>) inv.getArgument(0)).size();
        });
        when(samples.batchUpsert(anyList())).thenAnswer(inv -> {
            sampleRows.addAll(inv.getArgument(0));
            return ((List<?>) inv.getArgument(0)).size();
        });

        EtlProperties properties = new EtlProperties();
        properties.getReports().setDir(Files.createTempDirectory("public-reports").toString());
        executor = new JobExecutor(new ReportWriter(new ObjectMapper().registerModule(new JavaTimeModule())), properties);
    }

    private JobResult run(String content, String... extra) {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());
        PublicPopulateRdsParticipantsJob job = new PublicPopulateRdsParticipantsJob(new IoResolver(null),
                new DelimitedReader(), participants, consents, samples, txManager);
        Map<String, String> params = new LinkedHashMap<>(Map.of(
                "input", JobTestSupport.tempFile("data.csv", content), "study-id", "ORCHID"));
        for (int i = 0; i < extra.length; i += 2) {
            params.put(extra[i], extra[i + 1]);
        }
        return executor.run(job, params, "unit-public");
    }

    @Test
    void indexes_the_first_column_with_the_study_as_source_and_one_public_consent_each() {
        JobResult result = run("patient_id,age\nP1,40\nP2,50\nP1,41\n");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(participants).resolveOrCreate(ids.capture(), eq("ORCHID"), anyInt());
        assertThat(ids.getValue()).containsExactly("P1", "P2");
        assertThat(consentRows).containsExactlyInAnyOrder(
                new Consent(1, "ORCHID", ConsentGroups.PUBLIC_CONSENT_CODE, ""),
                new Consent(2, "ORCHID", ConsentGroups.PUBLIC_CONSENT_CODE, ""));
        assertThat(sampleRows).isEmpty();
        verify(consents).deleteByStudyId("ORCHID");
        verify(samples).deleteByStudyId("ORCHID");
        assertThat(result.getMetrics())
                .containsEntry("rowsRead", 3L)
                .containsEntry("distinctParticipants", 2L)
                .containsEntry("consentsWritten", 2L)
                .containsEntry("countsByConsentGroup", Map.of("public", 2L));
    }

    @Test
    void a_genomic_study_gets_each_subject_id_as_a_sample_id() {
        JobResult result = run("P1\nP2\n", "genomic", "true", "header", "false");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(sampleRows).containsExactlyInAnyOrder(
                new Sample(1, "ORCHID", "P1", "ORCHID"),
                new Sample(2, "ORCHID", "P2", "ORCHID"));
        assertThat(result.getMetrics()).containsEntry("samplesInserted", 2L).containsEntry("sampleIdColumn", true);
    }

    @Test
    void skips_blank_and_comment_ids_with_a_warning() {
        JobResult result = run("patient_id,age\n,40\n#note,1\nP1,50\n");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        assertThat(consentRows).hasSize(1);
        assertThat(result.getOutputValidation().getIssues()).anyMatch(i -> i.code().equals("BLANK_PATIENT_IDS"));
    }

    @Test
    void does_not_purge_when_the_input_has_no_ids() {
        JobResult result = run("patient_id,age\n");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.DATA_ERROR);
        verify(consents, never()).deleteByStudyId(anyString());
    }

    @Test
    void rejects_a_study_id_with_a_period() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        PublicPopulateRdsParticipantsJob job = new PublicPopulateRdsParticipantsJob(new IoResolver(null),
                new DelimitedReader(), participants, consents, samples, txManager);

        JobResult result = executor.run(job, Map.of("input", JobTestSupport.tempFile("d.csv", "P1\n"),
                "study-id", "ORCHID.v1"), "unit-public-bad-id");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getInputValidation().getIssues()).anyMatch(i -> i.code().equals("BAD_STUDY_ID"));
    }
}

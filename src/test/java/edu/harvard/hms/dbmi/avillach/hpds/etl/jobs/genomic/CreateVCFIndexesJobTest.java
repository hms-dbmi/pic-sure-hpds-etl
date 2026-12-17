package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.genomic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.harvard.hms.dbmi.avillach.hpds.etl.config.EtlProperties;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.io.IoResolver;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.ExitCode;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobExecutor;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.job.JobResult;
import edu.harvard.hms.dbmi.avillach.hpds.etl.core.report.ReportWriter;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.Consent;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.ConsentGroups;
import edu.harvard.hms.dbmi.avillach.hpds.etl.model.Sample;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.ConsentRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.SampleRepository;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputRow;
import edu.harvard.hms.dbmi.avillach.hpds.etl.service.ManagedInputsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CreateVCFIndexesJobTest {

    @TempDir
    Path tempDir;

    private ManagedInputsService managedInputsService;
    private ConsentRepository consentRepository;
    private SampleRepository sampleRepository;
    private IoResolver ioResolver;

    private CreateVCFIndexesJob job;
    private JobExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        managedInputsService = mock(ManagedInputsService.class);
        consentRepository = mock(ConsentRepository.class);
        sampleRepository = mock(SampleRepository.class);
        ioResolver = mock(IoResolver.class);

        job = new CreateVCFIndexesJob(managedInputsService, consentRepository, sampleRepository, ioResolver);

        EtlProperties properties = new EtlProperties();
        properties.getReports().setDir(tempDir.resolve("reports").toString());
        Files.createDirectories(tempDir.resolve("reports"));
        executor = new JobExecutor(
                new ReportWriter(new ObjectMapper().registerModule(new JavaTimeModule())), properties);
    }

    private static ManagedInputRow genomicStudy(String abv, String studyId) {
        return new ManagedInputRow(abv, studyId, "", "", "", "", "", "", "", "", "P/G", "", "", "", "", "", "", "", "", "", "", "", "", true, false);
    }

    private static ManagedInputRow nonGenomicStudy(String abv, String studyId) {
        return new ManagedInputRow(abv, studyId, "", "", "", "", "", "", "", "", "P", "", "", "", "", "", "", "", "", "", "", "", "", true, false);
    }

    private static ManagedInputRow processedGenomicStudy(String abv, String studyId) {
        return new ManagedInputRow(abv, studyId, "", "", "", "", "", "", "", "", "P/G", "", "", "", "", "", "", "", "", "", "", "", "", true, true);
    }

    @Test
    void generates_vcf_index_and_sample_ids_for_genomic_study() {
        long id1 = 1L;
        long id2 = 2L;
        String studyId = "phs000123";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, "1", "GRU"),
                new Consent(id2, studyId, "2", "HMB")));

        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(id1, studyId, "NWD100001", "TOPMed"),
                new Sample(id2, studyId, "NWD100002", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-happy");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);

        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(ioResolver, org.mockito.Mockito.atLeast(4)).writeOutput(uriCaptor.capture(), contentCaptor.capture());

        List<String> uris = uriCaptor.getAllValues();
        assertThat(uris).contains(
                outputPath + "phs000123.c1_vcfIndex.tsv",
                outputPath + "phs000123.c1_SampleIds.csv",
                outputPath + "phs000123.c2_vcfIndex.tsv",
                outputPath + "phs000123.c2_SampleIds.csv");

        int vcfIdx = uris.indexOf(outputPath + "phs000123.c1_vcfIndex.tsv");
        String vcfContent = new String(contentCaptor.getAllValues().get(vcfIdx), StandardCharsets.UTF_8);
        assertThat(vcfContent).startsWith("phs000123.c1\n");
        assertThat(vcfContent).contains("vcf_path\tchromosome\tisAnnotated");
        assertThat(vcfContent).contains("NWD100001");
        assertThat(vcfContent).contains(String.valueOf(id1));

        int csvIdx = uris.indexOf(outputPath + "phs000123.c1_SampleIds.csv");
        String csvContent = new String(contentCaptor.getAllValues().get(csvIdx), StandardCharsets.UTF_8);
        assertThat(csvContent).contains(id1 + ",TST,NWD100001");
    }

    @Test
    void indexes_every_sample_of_a_public_study_under_its_study_id() {
        long id1 = 1L;
        String studyId = "ORCHID";
        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("ORCH", studyId)));
        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, ConsentGroups.PUBLIC_CONSENT_CODE, "")));
        // A public study's sample ids are its subject ids: no NWD prefix.
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(new Sample(id1, studyId, "P1", studyId)));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-public");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(ioResolver, org.mockito.Mockito.atLeast(2)).writeOutput(uriCaptor.capture(), contentCaptor.capture());
        assertThat(uriCaptor.getAllValues()).containsExactly(
                outputPath + "ORCHID_vcfIndex.tsv", outputPath + "ORCHID_SampleIds.csv");
        assertThat(new String(contentCaptor.getAllValues().get(0), StandardCharsets.UTF_8)).startsWith("ORCHID\n");
        assertThat(new String(contentCaptor.getAllValues().get(1), StandardCharsets.UTF_8)).contains(id1 + ",ORCH,P1");
    }

    @Test
    void skips_non_genomic_studies() {
        long id1 = 1L;
        String genomicId = "phs000001";
        String phenoId = "phs000002";

        when(managedInputsService.read()).thenReturn(List.of(
                genomicStudy("GEN", genomicId),
                nonGenomicStudy("PHE", phenoId)));

        when(consentRepository.findByStudyId(genomicId)).thenReturn(List.of(
                new Consent(id1, genomicId, "1", "GRU")));
        when(sampleRepository.findByStudyId(genomicId)).thenReturn(List.of(
                new Sample(id1, genomicId, "NWD200001", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-skip-pheno");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        verify(consentRepository, never()).findByStudyId(phenoId);
    }

    @Test
    void skips_already_processed_studies() {
        long id1 = 1L;
        String unprocessedId = "phs000001";
        String processedId = "phs000002";

        when(managedInputsService.read()).thenReturn(List.of(
                genomicStudy("NEW", unprocessedId),
                processedGenomicStudy("OLD", processedId)));

        when(consentRepository.findByStudyId(unprocessedId)).thenReturn(List.of(
                new Consent(id1, unprocessedId, "1", "GRU")));
        when(sampleRepository.findByStudyId(unprocessedId)).thenReturn(List.of(
                new Sample(id1, unprocessedId, "NWD700001", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-skip-processed");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        verify(consentRepository, never()).findByStudyId(processedId);
    }

    @Test
    void include_processed_flag_indexes_processed_studies() {
        long id1 = 1L;
        String processedId = "phs000002";

        when(managedInputsService.read()).thenReturn(List.of(
                processedGenomicStudy("OLD", processedId)));
        when(consentRepository.findByStudyId(processedId)).thenReturn(List.of(
                new Consent(id1, processedId, "1", "GRU")));
        when(sampleRepository.findByStudyId(processedId)).thenReturn(List.of(
                new Sample(id1, processedId, "NWD700002", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job,
                Map.of("output", outputPath, "include-processed", "true"),
                "test-include-processed");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(result.getMetrics()).containsEntry("studiesProcessed", 1);
        verify(consentRepository).findByStudyId(processedId);
    }

    @Test
    void excludes_c0_consent_group() {
        long id1 = 1L;
        long id2 = 2L;
        String studyId = "phs000456";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, "0", "NONE"),
                new Consent(id2, studyId, "1", "GRU")));

        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(id1, studyId, "NWD300001", "TOPMed"),
                new Sample(id2, studyId, "NWD300002", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-c0");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);

        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(ioResolver, org.mockito.Mockito.atLeast(2)).writeOutput(uriCaptor.capture(), any(byte[].class));

        List<String> uris = uriCaptor.getAllValues();
        assertThat(uris).noneMatch(u -> u.contains(".c0_"));
        assertThat(uris).anyMatch(u -> u.contains(".c1_"));
    }

    @Test
    void excludes_non_nwd_samples() {
        long id1 = 1L;
        long id2 = 2L;
        String studyId = "phs000789";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, "1", "GRU"),
                new Consent(id2, studyId, "1", "GRU")));

        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(id1, studyId, "NWD400001", "TOPMed"),
                new Sample(id2, studyId, "OTHER123", "Other")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-non-nwd");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);

        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(ioResolver, org.mockito.Mockito.atLeast(1)).writeOutput(uriCaptor.capture(), contentCaptor.capture());

        int vcfIdx = uriCaptor.getAllValues().indexOf(outputPath + "phs000789.c1_vcfIndex.tsv");
        String vcfContent = new String(contentCaptor.getAllValues().get(vcfIdx), StandardCharsets.UTF_8);
        assertThat(vcfContent).contains("NWD400001");
        assertThat(vcfContent).doesNotContain("OTHER123");
    }

    @Test
    void warns_and_succeeds_when_no_genomic_studies_found() {
        when(managedInputsService.read()).thenReturn(List.of(nonGenomicStudy("PHE", "phs000999")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-no-genomic");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        assertThat(result.getInputValidation().hasErrors()).isFalse();
        assertThat(result.getInputValidation().getIssues())
                .anyMatch(i -> "NO_GENOMIC_STUDIES".equals(i.code()));
    }

    @Test
    void skips_study_with_no_consents() {
        long id1 = 1L;
        String studyWithConsents = "phs000001";
        String studyNoConsents = "phs000002";

        when(managedInputsService.read()).thenReturn(List.of(
                genomicStudy("S1", studyWithConsents),
                genomicStudy("S2", studyNoConsents)));

        when(consentRepository.findByStudyId(studyWithConsents)).thenReturn(List.of(
                new Consent(id1, studyWithConsents, "1", "GRU")));
        when(consentRepository.findByStudyId(studyNoConsents)).thenReturn(List.of());

        when(sampleRepository.findByStudyId(studyWithConsents)).thenReturn(List.of(
                new Sample(id1, studyWithConsents, "NWD500001", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-no-consents");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        assertThat(result.getOutputValidation().getIssues())
                .anyMatch(i -> i.message().contains(studyNoConsents));
    }

    @Test
    void fails_when_only_genomic_study_has_no_samples() {
        String studyId = "phs000333";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(99L, studyId, "1", "GRU")));
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of());

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-no-samples");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getOutputValidation().hasErrors()).isTrue();
    }

    @Test
    void does_not_match_non_genomic_data_types_containing_letter_g() {
        when(managedInputsService.read()).thenReturn(List.of(
                new ManagedInputRow("IMG", "phs000444", "", "", "", "", "", "", "", "", "Imaging", "", "", "", "", "", "", "", "", "", "", "", "", true, false)));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-imaging");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS_WITH_WARNINGS);
        assertThat(result.getInputValidation().hasErrors()).isFalse();
        assertThat(result.getInputValidation().getIssues())
                .anyMatch(i -> "NO_GENOMIC_STUDIES".equals(i.code()));
    }

    @Test
    void vcf_index_has_23_chromosome_rows() {
        long id1 = 1L;
        String studyId = "phs000111";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, "1", "GRU")));
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(id1, studyId, "NWD600001", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-chroms");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);

        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(ioResolver, org.mockito.Mockito.atLeast(1)).writeOutput(uriCaptor.capture(), contentCaptor.capture());

        int vcfIdx = uriCaptor.getAllValues().indexOf(outputPath + "phs000111.c1_vcfIndex.tsv");
        String vcfContent = new String(contentCaptor.getAllValues().get(vcfIdx), StandardCharsets.UTF_8);
        String[] lines = vcfContent.split("\n");

        // Line 1: consent group name, Line 2: header, Lines 3-25: 23 chromosome rows
        assertThat(lines).hasSize(25);
        assertThat(lines[0]).isEqualTo("phs000111.c1");
        assertThat(lines[1]).startsWith("vcf_path\tchromosome");

        // Verify chromosome range
        for (int i = 1; i <= 22; i++) {
            assertThat(lines[i + 1]).contains("\t" + i + "\t");
        }
        assertThat(lines[24]).contains("\tX\t");

        // Verify VCF path format
        assertThat(lines[2]).contains("data/vcfInput/phs000111.c1.chr1.annotated_remove_modifiers.hpds.vcf.gz");
        assertThat(lines[24]).contains("data/vcfInput/phs000111.c1.chrX.annotated_remove_modifiers.hpds.vcf.gz");

        // Verify isAnnotated and isGzipped
        for (int i = 2; i < 25; i++) {
            String[] fields = lines[i].split("\t", -1);
            assertThat(fields[2]).isEqualTo("TRUE");
            assertThat(fields[3]).isEqualTo("TRUE");
            assertThat(fields[6]).isEmpty();
            assertThat(fields[7]).isEmpty();
        }
    }

    @Test
    void sample_ids_and_patient_ids_counts_match_on_every_row() {
        long id1 = 1L;
        long id2 = 2L;
        long id3 = 3L;
        String studyId = "phs000222";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, "1", "GRU"),
                new Consent(id2, studyId, "1", "GRU"),
                new Consent(id3, studyId, "1", "GRU")));

        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(id1, studyId, "NWD800001", "TOPMed"),
                new Sample(id2, studyId, "NWD800002", "TOPMed"),
                new Sample(id3, studyId, "NWD800003", "TOPMed")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-id-counts");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);

        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(ioResolver, org.mockito.Mockito.atLeast(1)).writeOutput(uriCaptor.capture(), contentCaptor.capture());

        int vcfIdx = uriCaptor.getAllValues().indexOf(outputPath + "phs000222.c1_vcfIndex.tsv");
        String vcfContent = new String(contentCaptor.getAllValues().get(vcfIdx), StandardCharsets.UTF_8);
        String[] lines = vcfContent.split("\n");

        for (int i = 2; i < lines.length; i++) {
            String[] fields = lines[i].split("\t", -1);
            String[] sampleIds = fields[4].split(",", -1);
            String[] patientIds = fields[5].split(",", -1);

            assertThat(sampleIds)
                    .as("row %d: sample_ids count must match patient_ids count", i)
                    .hasSameSizeAs(patientIds);
            assertThat(sampleIds).hasSize(3);

            for (String sid : sampleIds) {
                assertThat(sid).startsWith("NWD");
            }
            for (String pid : patientIds) {
                assertThat(pid).matches("\\d+");
            }
        }
    }

    @Test
    void an_nwd_id_loaded_under_both_sample_sources_is_indexed_once() {
        long id1 = 1L;
        long id2 = 2L;
        String studyId = "phs000901";

        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TST", studyId)));

        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(id1, studyId, "1", "GRU"),
                new Consent(id2, studyId, "1", "GRU")));

        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(id1, studyId, "NWD900001", "DBGap"),
                new Sample(id1, studyId, "NWD900001", "submitted"),
                new Sample(id2, studyId, "NWD900002", "submitted")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-nwd-dedupe");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        assertThat(result.getMetrics()).containsEntry("totalSamples", 2L);

        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> uriCaptor = ArgumentCaptor.forClass(String.class);
        verify(ioResolver, org.mockito.Mockito.atLeast(1)).writeOutput(uriCaptor.capture(), contentCaptor.capture());

        int vcfIdx = uriCaptor.getAllValues().indexOf(outputPath + "phs000901.c1_vcfIndex.tsv");
        String[] fields = new String(contentCaptor.getAllValues().get(vcfIdx), StandardCharsets.UTF_8)
                .split("\n")[2].split("\t", -1);
        assertThat(fields[4]).isEqualTo("NWD900001,NWD900002");
        assertThat(fields[5]).isEqualTo("1,2");

        int csvIdx = uriCaptor.getAllValues().indexOf(outputPath + "phs000901.c1_SampleIds.csv");
        assertThat(new String(contentCaptor.getAllValues().get(csvIdx), StandardCharsets.UTF_8))
                .isEqualTo("1,TST,NWD900001\n2,TST,NWD900002\n");
    }

    @Test
    void rejects_a_misspelt_include_processed_flag_instead_of_reading_it_as_false() {
        when(managedInputsService.read()).thenReturn(List.of(processedGenomicStudy("TST", "phs000555")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job,
                Map.of("output", outputPath, "include-processed", "ture"), "test-bad-include-processed");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getInputValidation().getIssues())
                .anyMatch(i -> i.code().equals("BAD_BOOLEAN") && "--include-processed".equals(i.location()));
    }

    @ParameterizedTest(name = "separator {0}")
    @ValueSource(strings = {",", "\t", "\n", "\r"})
    void a_sample_id_containing_a_separator_holds_back_only_its_group_and_fails_the_run(String separator) {
        String studyId = "phs000666";
        String goodStudyId = "phs000777";
        String badId = "NWD000002" + separator + "NWD000003";
        when(managedInputsService.read()).thenReturn(List.of(
                genomicStudy("TST", studyId), genomicStudy("GOOD", goodStudyId)));
        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(1L, studyId, "1", "GRU"),
                new Consent(2L, studyId, "1", "GRU"),
                new Consent(5L, studyId, "2", "HMB")));
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(1L, studyId, "NWD000001", "submitted"),
                new Sample(2L, studyId, badId, "submitted"),
                new Sample(5L, studyId, "NWD000005", "submitted")));
        when(consentRepository.findByStudyId(goodStudyId)).thenReturn(List.of(
                new Consent(3L, goodStudyId, "1", "GRU")));
        when(sampleRepository.findByStudyId(goodStudyId)).thenReturn(List.of(
                new Sample(3L, goodStudyId, "NWD000004", "submitted")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        // Every group was published by an earlier run.
        when(ioResolver.exists(startsWith(outputPath))).thenReturn(true);
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-separator-in-sample-id");

        // The bad data still fails the run...
        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getOutputValidation().getIssues())
                .anyMatch(i -> i.code().equals("ID_COUNT_MISMATCH")
                        && i.message().contains("NWD000002")
                        && !i.message().contains("\n") && !i.message().contains("\r") && !i.message().contains("\t")
                        && (studyId + ".c1").equals(i.location())
                        && studyId.equals(i.context().get("studyId"))
                        && "1".equals(i.context().get("consent"))
                        && "ID_COUNT_MISMATCH".equals(i.context().get("reason"))
                        && List.of(badId).equals(i.context().get("badSampleIds"))
                        && i.message().contains("previously published files were deleted")
                        && List.of(outputPath + studyId + ".c1_vcfIndex.tsv", outputPath + studyId + ".c1_SampleIds.csv")
                                .equals(i.context().get("deletedFiles")))
                .noneMatch(i -> i.code().equals("NO_FILES_WRITTEN"));
        // ...but only the bad group is held back: not written, and its previously published files are
        // deleted so they cannot be read beside this run's groups...
        verify(ioResolver, never()).writeOutput(startsWith(outputPath + studyId + ".c1_"), any(byte[].class));
        verify(ioResolver).delete(outputPath + studyId + ".c1_vcfIndex.tsv");
        verify(ioResolver).delete(outputPath + studyId + ".c1_SampleIds.csv");
        verify(ioResolver, never()).delete(startsWith(outputPath + studyId + ".c2_"));
        verify(ioResolver, never()).delete(startsWith(outputPath + goodStudyId));
        // ...while the study's other group and the other study are still written.
        assertThat(result.getMetrics().get("outputFiles")).isEqualTo(List.of(
                outputPath + studyId + ".c2_vcfIndex.tsv",
                outputPath + studyId + ".c2_SampleIds.csv",
                outputPath + goodStudyId + ".c1_vcfIndex.tsv",
                outputPath + goodStudyId + ".c1_SampleIds.csv"));
        verify(ioResolver).writeOutput(org.mockito.ArgumentMatchers.eq(outputPath + studyId + ".c2_vcfIndex.tsv"),
                any(byte[].class));
        verify(ioResolver).writeOutput(org.mockito.ArgumentMatchers.eq(outputPath + goodStudyId + ".c1_SampleIds.csv"),
                any(byte[].class));
        assertThat(result.getMetrics()).containsEntry("consentGroupsProcessed", 2);
        assertThat(result.getMetrics().get("heldBackGroups")).isEqualTo(List.of(
                new CreateVCFIndexesJob.HeldBackGroup(studyId + ".c1", studyId, "1", "TST",
                        List.of("ID_COUNT_MISMATCH"), 1, List.of(badId),
                        List.of(outputPath + studyId + ".c1_vcfIndex.tsv", outputPath + studyId + ".c1_SampleIds.csv"))));
        assertThat(result.getMetrics()).containsEntry("heldBackFilesDeleted", 2);
    }

    @ParameterizedTest(name = "abv separator {0}")
    @ValueSource(strings = {",", "\n", "\r"})
    void a_study_abbreviation_containing_a_comma_or_line_break_holds_back_every_group_of_that_study(String separator) {
        String studyId = "phs000888";
        String goodStudyId = "phs000777";
        String badAbv = "TS" + separator + "T";
        when(managedInputsService.read()).thenReturn(List.of(
                genomicStudy(badAbv, studyId), genomicStudy("GOOD", goodStudyId)));
        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Consent(1L, studyId, "1", "GRU"),
                new Consent(2L, studyId, "2", "HMB")));
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(1L, studyId, "NWD000001", "submitted"),
                new Sample(2L, studyId, "NWD000002", "submitted")));
        when(consentRepository.findByStudyId(goodStudyId)).thenReturn(List.of(
                new Consent(3L, goodStudyId, "1", "GRU")));
        when(sampleRepository.findByStudyId(goodStudyId)).thenReturn(List.of(
                new Sample(3L, goodStudyId, "NWD000003", "submitted")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-separator-in-abv");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getOutputValidation().getIssues())
                .anyMatch(i -> i.code().equals("BAD_STUDY_ABV") && (studyId + ".c1").equals(i.location())
                        && studyId.equals(i.context().get("studyId")) && "1".equals(i.context().get("consent")))
                .anyMatch(i -> i.code().equals("BAD_STUDY_ABV") && (studyId + ".c2").equals(i.location())
                        && "2".equals(i.context().get("consent")))
                .noneMatch(i -> i.code().equals("NO_FILES_WRITTEN"));
        // The abv is on every _SampleIds.csv line of the study, so none of its groups is written. Neither
        // had been published before, so nothing is deleted.
        verify(ioResolver, never()).writeOutput(startsWith(outputPath + studyId), any(byte[].class));
        verify(ioResolver, never()).delete(any());
        assertThat(result.getOutputValidation().getIssues())
                .filteredOn(i -> i.code().equals("BAD_STUDY_ABV"))
                .allMatch(i -> i.message().contains("no previously published files to delete")
                        && List.of().equals(i.context().get("deletedFiles")));
        assertThat(result.getMetrics().get("outputFiles")).isEqualTo(List.of(
                outputPath + goodStudyId + ".c1_vcfIndex.tsv",
                outputPath + goodStudyId + ".c1_SampleIds.csv"));
        assertThat(result.getMetrics().get("heldBackGroups")).isEqualTo(List.of(
                new CreateVCFIndexesJob.HeldBackGroup(studyId + ".c1", studyId, "1", badAbv,
                        List.of("BAD_STUDY_ABV"), 0, List.of(), List.of()),
                new CreateVCFIndexesJob.HeldBackGroup(studyId + ".c2", studyId, "2", badAbv,
                        List.of("BAD_STUDY_ABV"), 0, List.of(), List.of())));
        assertThat(result.getMetrics()).containsEntry("heldBackFilesDeleted", 0);
    }

    @Test
    void every_group_held_back_reports_no_files_written() {
        String studyId = "phs000888";
        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TS,T", studyId)));
        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(new Consent(1L, studyId, "1", "GRU")));
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(
                new Sample(1L, studyId, "NWD000001,NWD000009", "submitted")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        // Only the index was published before (e.g. an earlier run died between the two writes).
        when(ioResolver.exists(outputPath + studyId + ".c1_vcfIndex.tsv")).thenReturn(true);
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-all-held-back");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.VALIDATION_FAILED);
        assertThat(result.getOutputValidation().getIssues())
                .anyMatch(i -> i.code().equals("NO_FILES_WRITTEN") && i.message().contains("held back")
                        && i.message().contains("1 of their previously published file(s) were deleted"))
                .anyMatch(i -> i.code().equals("BAD_STUDY_ABV"))
                .anyMatch(i -> i.code().equals("ID_COUNT_MISMATCH"));
        verify(ioResolver, never()).writeOutput(any(), any(byte[].class));
        verify(ioResolver).delete(outputPath + studyId + ".c1_vcfIndex.tsv");
        verify(ioResolver, never()).delete(outputPath + studyId + ".c1_SampleIds.csv");
        assertThat(result.getMetrics().get("heldBackGroups")).isEqualTo(List.of(
                new CreateVCFIndexesJob.HeldBackGroup(studyId + ".c1", studyId, "1", "TS,T",
                        List.of("BAD_STUDY_ABV", "ID_COUNT_MISMATCH"), 1, List.of("NWD000001,NWD000009"),
                        List.of(outputPath + studyId + ".c1_vcfIndex.tsv"))));
        assertThat(result.getMetrics()).containsEntry("heldBackFilesDeleted", 1);
    }

    @Test
    void a_bad_abbreviation_on_a_study_with_nothing_to_index_does_not_block_the_run() {
        String badStudy = "phs000888";
        String goodStudy = "phs000777";
        when(managedInputsService.read()).thenReturn(List.of(
                genomicStudy("TS,T", badStudy), genomicStudy("GOOD", goodStudy)));
        when(consentRepository.findByStudyId(badStudy)).thenReturn(List.of(new Consent(1L, badStudy, "1", "GRU")));
        // No NWD samples, so this study would never write a _SampleIds.csv.
        when(sampleRepository.findByStudyId(badStudy)).thenReturn(List.of(new Sample(1L, badStudy, "SAMP1", "submitted")));
        when(consentRepository.findByStudyId(goodStudy)).thenReturn(List.of(new Consent(2L, goodStudy, "1", "GRU")));
        when(sampleRepository.findByStudyId(goodStudy)).thenReturn(List.of(new Sample(2L, goodStudy, "NWD000002", "submitted")));

        String outputPath = tempDir.resolve("output").toString() + "/";
        JobResult result = executor.run(job, Map.of("output", outputPath), "test-bad-abv-nothing-to-index");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.SUCCESS);
        verify(ioResolver).writeOutput(org.mockito.ArgumentMatchers.eq(outputPath + goodStudy + ".c1_vcfIndex.tsv"),
                any(byte[].class));
        assertThat(result.getMetrics()).containsEntry("heldBackGroups", List.of());
        assertThat(result.getMetrics()).containsEntry("heldBackFilesDeleted", 0);
        verify(ioResolver, never()).delete(any());
    }

    @Test
    void a_held_back_group_on_an_unversioned_bucket_fails_before_anything_is_written_or_deleted() {
        String studyId = "phs000888";
        String outputPath = "s3://unversioned/vcf/";
        when(managedInputsService.read()).thenReturn(List.of(genomicStudy("TS,T", studyId)));
        when(consentRepository.findByStudyId(studyId)).thenReturn(List.of(new Consent(1L, studyId, "1", "GRU")));
        when(sampleRepository.findByStudyId(studyId)).thenReturn(List.of(new Sample(1L, studyId, "NWD000001", "submitted")));
        when(ioResolver.isS3(outputPath)).thenReturn(true);
        when(ioResolver.exists(startsWith(outputPath))).thenReturn(true);
        org.mockito.Mockito.doThrow(new edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.ConfigException(
                        "Bucket unversioned must have versioning Enabled (is never enabled)"))
                .when(ioResolver).requireVersioning(outputPath);

        JobResult result = executor.run(job, Map.of("output", outputPath), "test-held-back-unversioned");

        assertThat(result.getExitCode()).isEqualTo(ExitCode.CONFIG_ERROR);
        verify(ioResolver, never()).delete(any());
        verify(ioResolver, never()).writeOutput(any(), any(byte[].class));
    }
}

package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoSymlinkProperties;
import com.medianexus.orchestrator.dto.autosymlink.request.AutoSymlinkRefreshRequest;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClient;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AutoSymlinkRefreshServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void skipsWhenGlobalConfigurationIsIncomplete() {
        AutoSymlinkProperties properties = completeProperties();
        properties.setBaseUrl("");
        RecordingAutoSymlinkClient client = new RecordingAutoSymlinkClient(properties, objectMapper);
        AutoSymlinkRefreshService service = new AutoSymlinkRefreshService(properties, client, objectMapper, IngestTargetFixtures.legacy());

        AutoSymlinkRefreshService.RefreshOutcome outcome = service.refreshMovie();

        assertThat(outcome.status()).isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
        assertThat(outcome.message()).isEqualTo("AutoSymlink 刷新未配置，已跳过");
        assertThat(client.calls()).isEmpty();
    }

    @Test
    void skipsInvalidConfiguredRequestBodyBeforeSubmitting() {
        AutoSymlinkProperties properties = completeProperties();
        properties.getMovie().setRequestBodyJson("not-json");
        RecordingAutoSymlinkClient client = new RecordingAutoSymlinkClient(properties, objectMapper);
        AutoSymlinkRefreshService service = new AutoSymlinkRefreshService(properties, client, objectMapper, IngestTargetFixtures.legacy());

        AutoSymlinkRefreshService.RefreshOutcome outcome = service.refreshMovie();

        assertThat(outcome.status()).isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
        assertThat(outcome.message()).isEqualTo("AutoSymlink 刷新请求体配置解析失败，已跳过");
        assertThat(client.calls()).isEmpty();
    }

    @Test
    void retriesConfiguredRefreshUntilSubmitted() {
        AutoSymlinkProperties properties = completeProperties();
        properties.setMaxAttempts(2);
        properties.setRetryInterval(Duration.ZERO);
        RecordingAutoSymlinkClient client = new RecordingAutoSymlinkClient(properties, objectMapper);
        client.failuresBeforeSuccess(1);
        AutoSymlinkRefreshService service = new AutoSymlinkRefreshService(properties, client, objectMapper, IngestTargetFixtures.legacy());

        AutoSymlinkRefreshService.RefreshOutcome outcome = service.refreshMovie();

        assertThat(outcome.status()).isEqualTo(AutoSymlinkRefreshService.Status.SUBMITTED);
        assertThat(outcome.message()).isEqualTo("AutoSymlink 刷新任务已提交");
        assertThat(outcome.detail()).isEqualTo("task=movie, attempt=2");
        assertThat(client.calls()).hasSize(2);
        assertThat(client.calls().get(1).uuid()).isEqualTo("movie-task");
        assertThat(client.calls().get(1).requestBody().path("mode").asText()).isEqualTo("manual");
    }

    @Test
    void usesOriginalAndExplicitTargetBindingsWithFullJsonWhileNoTargetKeepsLegacy() throws Exception {
        IngestTargetFixtures targets = new IngestTargetFixtures();
        targets.useDefault("new");
        AutoSymlinkProperties properties = completeProperties();
        properties.getAdult().setUuid("telegram-legacy");
        properties.getAdult().setRequestBodyJson("{\"mode\":\"legacy-adult\"}");
        RecordingAutoSymlinkClient client = new RecordingAutoSymlinkClient(properties, objectMapper);
        AutoSymlinkRefreshService service = new AutoSymlinkRefreshService(properties, client, objectMapper, targets.registry);
        AuthService auth = new AuthService(null, (RegistrationCodeSettingsService) null, null) {
            @Override public com.medianexus.orchestrator.model.User requireAdminUser() {
                return new com.medianexus.orchestrator.model.User();
            }
        };
        AdminAutoSymlinkRefreshService admin = new AdminAutoSymlinkRefreshService(auth, service);

        service.refreshForPath("MOVIE", "/old/Movies/Movie");
        admin.refresh(new AutoSymlinkRefreshRequest("MOVIE", "new"));
        admin.refresh(new AutoSymlinkRefreshRequest("MOVIE"));
        service.refreshAdult();

        assertThat(client.calls()).extracting(SubmitCall::uuid)
                .containsExactly("old-MOVIE", "new-MOVIE", "movie-task", "telegram-legacy");
        assertThat(client.calls().get(0).requestBody()).isEqualTo(objectMapper.readTree("""
                {"task_name":"old-MOVIE","media_dir":"/mount/old/Movies","symlink_creator":true,
                 "metadata_copyer":true,"num_threads":"4","symlink_dir_checker":false,
                 "symlink_checker":false,"metadata_checker":false,"symlink_size":"0",
                 "symlink_ext":".strm","metadata_ext":".nfo"}
                """));
        assertThat(client.calls().get(1).requestBody().path("media_dir").asText()).isEqualTo("/mount/new/Movies");
        assertThatThrownBy(() -> service.refreshForPath("MOVIE", "/new2/Movies/Movie"))
                .isInstanceOf(com.medianexus.orchestrator.common.exception.BusinessException.class);
        assertThatThrownBy(() -> admin.refresh(new AutoSymlinkRefreshRequest("MOVIE", "unknown")))
                .isInstanceOf(com.medianexus.orchestrator.common.exception.BusinessException.class);
        assertThat(client.calls()).hasSize(4);
    }

    @Test void refreshesPlaybackDirectoryBeforeSubmittingAndReportsRefreshFailure() throws Exception {
        var properties = completeProperties();
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        var cloud = org.mockito.Mockito.mock(com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient.class);
        var connection = new com.medianexus.orchestrator.config.CloudDrive2Properties();
        connection.setOrganizationEnabled(true);
        var targets = new IngestTargetFixtures();
        targets.useDefault("old");
        var service = new AutoSymlinkRefreshService(properties, client, objectMapper, targets.registry);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cloudDrive", cloud);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cloudDriveProperties", connection);
        assertThat(service.refreshForPath("MOVIE", "/old/Movies/Film (2026)").status())
                .isEqualTo(AutoSymlinkRefreshService.Status.SUBMITTED);
        var order = org.mockito.Mockito.inOrder(cloud, client);
        order.verify(cloud).refreshMountedDirectory(connection, "/mount/old/Movies/Film (2026)");
        order.verify(client).submitSyncTask(org.mockito.ArgumentMatchers.eq("old-MOVIE"), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doThrow(new IllegalStateException("unavailable")).when(cloud)
                .refreshMountedDirectory(connection, "/mount/old/Movies/Other (2026)");
        assertThat(service.refreshForPath("MOVIE", "/old/Movies/Other (2026)").status())
                .isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.atLeastOnce()).isSmartStrmEnabled();
        org.mockito.Mockito.verifyNoMoreInteractions(client);
    }

    @Test void smartRefreshUsesLocalSubdirectoryWithoutAsCredentialsAndDoesNotReplayUnknownWrite() {
        var properties = completeProperties(); properties.setBaseUrl(""); properties.setCookie(""); properties.setDisabled(true); properties.setMaxAttempts(3);
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        org.mockito.Mockito.when(client.isSmartStrmEnabled()).thenReturn(true);
        var targets = new IngestTargetFixtures(); targets.useDefault("old");
        var service = new AutoSymlinkRefreshService(properties, client, objectMapper, targets.registry);
        var body = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        org.mockito.Mockito.doThrow(new AutoSymlinkClientException("unknown")).when(client).submitSyncTask(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        assertThat(service.refreshForPath("MOVIE", "/old/Movies/Film (2026)").status()).isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(1)).submitSyncTask(org.mockito.ArgumentMatchers.eq("old-MOVIE"), body.capture());
        assertThat(body.getValue().path("media_dir").asText()).isEqualTo("/mount/old/Movies/Film (2026)");
        assertThat(service.refreshMovie().status()).isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(1)).submitSyncTask(org.mockito.ArgumentMatchers.eq("movie-task"), org.mockito.ArgumentMatchers.any());
    }

    @Test void deliveryOnlyRetriesWhenSmartStrmProvesNoSubmission() {
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        org.mockito.Mockito.when(client.isSmartStrmEnabled()).thenReturn(true);
        var targets = new IngestTargetFixtures(); targets.useDefault("old");
        var service = new AutoSymlinkRefreshService(completeProperties(), client, objectMapper, targets.registry);
        var smart = org.mockito.Mockito.mock(com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "smartGeneration", smart);
        org.mockito.Mockito.doThrow(new AutoSymlinkClientException.NotSubmitted(new IllegalStateException("preflight")))
                .doThrow(new AutoSymlinkClientException("unknown"))
                .when(smart).submitPublished(org.mockito.ArgumentMatchers.eq("old-MOVIE"), org.mockito.ArgumentMatchers.any());
        assertThat(service.submitDeliveryRefresh("MOVIE", "/old/Movies/Film").status())
                .isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
        assertThat(service.submitDeliveryRefresh("MOVIE", "/old/Movies/Film").status())
                .isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
        org.mockito.Mockito.verify(smart, org.mockito.Mockito.times(2))
                .submitPublished(org.mockito.ArgumentMatchers.eq("old-MOVIE"), org.mockito.ArgumentMatchers.any());
    }

    @Test void smartOrganizationRefreshKeepsOneShotAndUsesResolvedSubdirectory() {
        var properties = completeProperties(); properties.setBaseUrl(""); properties.setCookie("");
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        org.mockito.Mockito.when(client.isSmartStrmEnabled()).thenReturn(true);
        var cloud = org.mockito.Mockito.mock(com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient.class);
        var connection = new com.medianexus.orchestrator.config.CloudDrive2Properties(); connection.setOrganizationEnabled(true);
        var targets = new IngestTargetFixtures(); targets.useDefault("old");
        var service = new AutoSymlinkRefreshService(properties, client, objectMapper, targets.registry);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cloudDrive", cloud);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cloudDriveProperties", connection);
        org.mockito.Mockito.doThrow(new AutoSymlinkClientException("unknown")).when(client).submitSyncTask(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        assertThat(service.submitOrganizationRefresh("MOVIE", "/old/Movies/Film (2026)").status()).isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
        var body = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(1)).submitSyncTask(org.mockito.ArgumentMatchers.eq("old-MOVIE"), body.capture());
        assertThat(body.getValue().path("media_dir").asText()).isEqualTo("/mount/old/Movies/Film (2026)");
        org.mockito.Mockito.verify(cloud).refreshMountedDirectory(connection, "/mount/old/Movies/Film (2026)");
    }

    @Test void subtitleUploadEnablesPerRunCopyAndDisabledSmartKeepsLegacyBody() {
        var properties = completeProperties();
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        org.mockito.Mockito.when(client.isSmartStrmEnabled()).thenReturn(true);
        var targets = new IngestTargetFixtures(); targets.useDefault("old");
        var service = new AutoSymlinkRefreshService(properties, client, objectMapper, targets.registry);
        assertThat(service.refreshAfterSubtitleUpload("MOVIE", "/old/Movies/Film").status()).isEqualTo(AutoSymlinkRefreshService.Status.SUBMITTED);
        var body = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        org.mockito.Mockito.verify(client).submitSyncTask(org.mockito.ArgumentMatchers.eq("old-MOVIE"), body.capture());
        assertThat(body.getValue().path("metadata_copyer").asBoolean()).isTrue();
        assertThat(body.getValue().path("metadata_ext").asText()).isEqualTo(".ass,.srt,.sup");
        assertThat(body.getValue().path("media_dir").asText()).isEqualTo("/mount/old/Movies/Film");
        var legacy = new RecordingAutoSymlinkClient(properties, objectMapper);
        var oldService = new AutoSymlinkRefreshService(properties, legacy, objectMapper, targets.registry);
        oldService.refreshAfterSubtitleUpload("MOVIE", "/old/Movies/Film");
        assertThat(legacy.calls().get(0).requestBody().path("metadata_ext").asText()).isEqualTo(".nfo");
        assertThat(legacy.calls().get(0).requestBody().path("media_dir").asText()).isEqualTo("/mount/old/Movies");
    }

    @Test void telegramRefreshRestrictsSmartStrmToBoundVideoDirectory() {
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        org.mockito.Mockito.when(client.isSmartStrmEnabled()).thenReturn(true);
        var targets = new IngestTargetFixtures();
        targets.useDefault("new");
        var service = new AutoSymlinkRefreshService(completeProperties(), client, objectMapper, targets.registry);
        var body = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        assertThat(service.refreshTelegramDirectory("/OldCloud/Adult/Other/电报/本日").status())
                .isEqualTo(AutoSymlinkRefreshService.Status.SUBMITTED);
        assertThat(service.refreshTelegramDirectory("/OldCloud/Adult").status()).isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
        assertThat(service.refreshTelegramDirectory("/OldCloud/Adult/Other/电报外").status())
                .isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
        org.mockito.Mockito.verify(client).submitSyncTask(org.mockito.ArgumentMatchers.eq("old-ADULT"), body.capture());
        assertThat(body.getValue().path("media_dir").asText()).isEqualTo("/mount/old/Adult/Other/电报/本日");
    }

    @Test void adultRefreshSkipsTelegramSubmissionWhenPlaybackMountIsMissing() {
        var properties = completeProperties();
        properties.getAdult().setUuid("adult-task");
        properties.getAdult().setRequestBodyJson("{\"media_dir\":\"/media/Adult\"}");
        var client = org.mockito.Mockito.mock(AutoSymlinkClient.class);
        org.mockito.Mockito.when(client.isSmartStrmEnabled()).thenReturn(true);
        var service = new AutoSymlinkRefreshService(properties, client, objectMapper, new IngestTargetFixtures().registry);
        var mount = org.mockito.Mockito.mock(AdultPlaybackMount.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "adultPlayback", mount);
        org.mockito.Mockito.doThrow(new IllegalStateException()).doNothing().when(mount).requireDirectory("/media/Adult");
        assertThat(service.refreshAdult().status()).isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).submitSyncTask(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        assertThat(service.refreshAdult().status()).isEqualTo(AutoSymlinkRefreshService.Status.SUBMITTED);
        org.mockito.Mockito.verify(client).submitSyncTask(org.mockito.ArgumentMatchers.eq("adult-task"), org.mockito.ArgumentMatchers.any());
    }

    private AutoSymlinkProperties completeProperties() {
        AutoSymlinkProperties properties = new AutoSymlinkProperties();
        properties.setBaseUrl("http://autos.example:8095");
        properties.setCookie("authenticated=true");
        properties.setTimeout(Duration.ofSeconds(15));
        properties.setMaxAttempts(1);
        properties.setRetryInterval(Duration.ofSeconds(1));
        properties.getMovie().setUuid("movie-task");
        properties.getMovie().setRequestBodyJson("{\"mode\":\"manual\"}");
        return properties;
    }

    private static class RecordingAutoSymlinkClient extends AutoSymlinkClient {

        private final List<SubmitCall> calls = new ArrayList<>();
        private int remainingFailures;

        RecordingAutoSymlinkClient(AutoSymlinkProperties properties, ObjectMapper objectMapper) {
            super(properties, objectMapper);
        }

        void failuresBeforeSuccess(int failures) {
            this.remainingFailures = failures;
        }

        List<SubmitCall> calls() {
            return calls;
        }

        @Override
        public void submitSyncTask(String uuid, JsonNode requestBody) {
            calls.add(new SubmitCall(uuid, requestBody));
            if (remainingFailures > 0) {
                remainingFailures--;
                throw new AutoSymlinkClientException("temporary failure");
            }
        }
    }

    private record SubmitCall(String uuid, JsonNode requestBody) {
    }
}

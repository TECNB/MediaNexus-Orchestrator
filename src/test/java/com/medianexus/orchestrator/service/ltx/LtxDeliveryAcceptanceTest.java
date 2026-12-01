package com.medianexus.orchestrator.service.ltx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.*;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.integration.javdb.*;
import com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import com.medianexus.orchestrator.service.*;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class LtxDeliveryAcceptanceTest {
    @Test void onlyCompleteDeliveryAllowsReplacementToFinish() {
        var service = new LtxReplacementService(mock(SystemSettingMapper.class), new ObjectMapper(),
                new CloudDrive2Properties(), new PikPakPatProperties(), mock(PikPakPatClient.class),
                mock(CloudDrive2Files.class), mock(CloudDriveAccountClient.class), mock(IngestTargetRegistry.class),
                mock(JavdbMetadataSource.class), mock(JavdbClient.class), mock(AutoSymlinkRefreshService.class));
        var delivery = mock(StrmDeliveryService.class); ReflectionTestUtils.setField(service, "delivery", delivery);
        when(delivery.status("ltx", "done")).thenReturn("COMPLETE");
        when(delivery.status("ltx", "failed")).thenReturn("FAILED");
        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "awaitDelivery", "done")).isTrue();
        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "awaitDelivery", "failed")).isFalse();
        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service, "awaitDelivery", "missing")).isFalse();
    }
}

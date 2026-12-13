package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.mapper.MetadataReportMapper;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MetadataCompletionServiceTest {
    @Test void fullScanAndDeferSurviveRestartAndCannotBypassIdentity() throws Exception {
        var store = mock(MetadataReportMapper.class);
        var settings = mock(SystemSettingMapper.class);
        var jav = mock(JavLibraryInspection.class);
        var telegram = mock(TelegramForwardScoreSync.class);
        var json = new ObjectMapper();
        var service = new MetadataCompletionService(settings, store, json, jav, telegram);
        var one = new MetadataResult("1","JAVDB","ABC-123","CONFIRM","核对","ABC-123");
        var two = MetadataResult.telegram("2","视频","SYSTEM","文件冲突");
        when(jav.inspect(null,null)).thenReturn(List.of(one));
        when(telegram.inspect(null)).thenReturn(List.of(two));
        try {
            service.start(null);
            await(service);
            assertThat(service.overview().report().items()).containsExactly(one,two);
            var action = new MetadataCompletionService.Action("1","JAVDB","ABC-123");
            var saved = service.defer(action).report();
            when(store.read()).thenReturn(json.writeValueAsString(saved));
            service.init();
            service.start(null);
            await(service);
            assertThat(service.overview().report().items().get(0).status()).isEqualTo("LATER_CONFIRM");
            assertThatThrownBy(() -> service.start(new MetadataCompletionService.Action("1","JAVDB","ABC-124")))
                    .isInstanceOf(BusinessException.class);
            when(jav.inspect(Set.of("1"),"ABC-123")).thenReturn(List.of(
                    new MetadataResult("1","JAVDB","ABC-123","FIXED","已补齐",null)));
            service.start(action);
            await(service);
            assertThat(service.overview().report().items()).extracting(MetadataResult::status)
                    .containsExactlyInAnyOrder("FIXED","SYSTEM");
        } finally { service.stop(); }
    }
    private void await(MetadataCompletionService service) throws InterruptedException {
        for(int i=0;i<200 && service.overview().running();i++) Thread.sleep(10);
        assertThat(service.overview().running()).isFalse();
    }
}

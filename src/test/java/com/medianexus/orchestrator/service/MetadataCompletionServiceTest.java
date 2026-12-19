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
    @Test void registrationAndActualMediaChangesAreDistinguished() throws Exception {
        var before = new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"CommunityRating\":9.1}");
        var item = new MetadataResult("1", "JAVDB", "ABC", "FIXED", "已补齐", null);
        var same = item.observed(before, before, "破解", "破解", null);
        assertThat(same.status()).isEqualTo("OK");
        assertThat(same.registered("WAIT").changes()).containsExactly("后台登记 WAIT → 已完成");
        var after = ((com.fasterxml.jackson.databind.node.ObjectNode) before).deepCopy().put("LockData", true);
        assertThat(item.observed(before, after, "破解", "破解", null).changes()).containsExactly("资料锁定 未记录 → true");
        assertThat(item.observed(before, null, "破解", "未知", null).status()).isEqualTo("WAIT");
    }

    @Test void fullScanAndDeferSurviveRestartAndCannotBypassIdentity() throws Exception {
        var store = mock(MetadataReportMapper.class);
        var settings = mock(SystemSettingMapper.class);
        var jav = mock(JavLibraryInspection.class);
        var telegram = mock(TelegramForwardScoreSync.class);
        var json = new ObjectMapper();
        var service = new MetadataCompletionService(settings, store, json, jav, telegram, mock(SehuatangMetadata.class));
        var one = new MetadataResult("1","JAVDB","ABC-123","CONFIRM","核对","ABC-123");
        var two = MetadataResult.telegram("2","视频","SYSTEM","文件冲突");
        when(jav.inspect(isNull(),isNull(),any())).thenReturn(List.of(one));
        when(telegram.inspect(isNull(),any())).thenReturn(List.of(two));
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
            when(jav.inspect(eq(Set.of("1")),eq("ABC-123"),any())).thenReturn(List.of(
                    new MetadataResult("1","JAVDB","ABC-123","FIXED","已补齐",null)));
            service.start(action);
            await(service);
            assertThat(service.overview().report().items()).extracting(MetadataResult::status)
                    .containsExactlyInAnyOrder("FIXED","SYSTEM");
        } finally { service.stop(); }
    }
    @Test void readsLegacyRowsAndConstrainsManualScores() throws Exception {
        var json = new ObjectMapper();
        var old = json.readValue("""
            {"id":"1","name":"one","source":"Telegram","status":"MISSING","detail":"old","code":null}
            """, MetadataResult.class);
        assertThat(old.before()).isNull();
        assertThat(old.identity()).isNull();
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            for (String valid : List.of("0","9.5","10"))
                assertThat(validator.validate(new MetadataCompletionService.Rating("1",new java.math.BigDecimal(valid)))).isEmpty();
            for (String invalid : List.of("-1","10.1","9.99"))
                assertThat(validator.validate(new MetadataCompletionService.Rating("1",new java.math.BigDecimal(invalid)))).isNotEmpty();
        }
    }

    private void await(MetadataCompletionService service) throws InterruptedException {
        for(int i=0;i<200 && service.overview().running();i++) Thread.sleep(10);
        assertThat(service.overview().running()).isFalse();
    }
}

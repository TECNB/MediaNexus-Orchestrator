package com.medianexus.orchestrator.controller;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.service.AnimeFollowDashboardService;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AnimeFollowDashboardControllerTest {
    @Test void serializesSnakeCaseWithUnknownPrecisionAsNull() throws Exception {
        var dashboard=mock(AnimeFollowDashboardService.class);
        when(dashboard.overview()).thenReturn(new AnimeFollowDashboardService.Overview(List.of(),"2026-12-06T12:00:00+08:00",null));
        var mvc=MockMvcBuilders.standaloneSetup(new AnimeFollowDashboardController(dashboard)).build();
        mvc.perform(get("/api/v1/resources/anime/follow/overview"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.subscriptions").isArray())
                .andExpect(jsonPath("$.data.generated_at").value("2026-12-06T12:00:00+08:00"));
        String serialized=new ObjectMapper().writeValueAsString(dashboard.overview());
        assertThat(serialized).contains("\"average_delay_minutes\":null");
    }

    @Test void rejectsNonAdminBeforeAnyUpstreamOrDatabaseReads() {
        var auth=mock(AuthService.class);
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN,"仅管理员可操作"));
        var dashboard=new AnimeFollowDashboardService(null,auth,null,mock(TmdbClient.class),
                mock(TmdbProperties.class),new ObjectMapper(),null);
        assertThatThrownBy(() -> new AnimeFollowDashboardController(dashboard).overview())
                .isInstanceOf(BusinessException.class).hasMessage("仅管理员可操作");
    }

    @Test void taskCenterSourceContractAcceptsAnimeFollow() throws Exception {
        var parameter=OpenListIngestTaskCenterController.class.getMethod("listTasks",String.class,String.class,
                String.class,String.class,Integer.class,String.class).getParameters()[2];
        var pattern=parameter.getAnnotation(jakarta.validation.constraints.Pattern.class);
        assertThat(java.util.regex.Pattern.matches(pattern.regexp(),"AUTOBANGUMI")).isTrue();
        assertThat(java.util.regex.Pattern.matches(pattern.regexp(),"UNSUPPORTED")).isFalse();
    }
}

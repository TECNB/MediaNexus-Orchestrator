package com.medianexus.orchestrator.controller;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.service.AnimeFollowService;
import com.medianexus.orchestrator.service.AuthService;
import org.junit.jupiter.api.Test;

class AnimeResourceControllerTest {
    @Test void rejectsFollowOperationsForNonAdminUsersBeforeUpstreamAccess() {
        var auth = mock(AuthService.class);
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN, "仅管理员可操作"));
        var service = new AnimeFollowService(null, null, auth, null, null);
        var controller = new AnimeFollowController(service);
        assertThatThrownBy(controller::providers).hasMessage("仅管理员可操作");
        assertThatThrownBy(() -> controller.search("暗部", "mikan")).hasMessage("仅管理员可操作");
        assertThatThrownBy(() -> controller.subscribe(new AnimeFollowService.SubscribeRequest("ref"))).hasMessage("仅管理员可操作");
        assertThatThrownBy(() -> controller.bindExisting(new AnimeFollowService.BindExistingRequest(109))).hasMessage("仅管理员可操作");
    }
}

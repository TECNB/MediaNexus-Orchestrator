package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.function.Consumer;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ForumRetryTest {
    @Test void retryKeepsAutoEligibilityAndRemoteReceipt(){
        JdbcTemplate db=mock(JdbcTemplate.class);
        TransactionTemplate tx=new TransactionTemplate(){
            @Override public void executeWithoutResult(Consumer<TransactionStatus> action){action.accept(null);}
        };
        var store=new ForumStore(db,new ObjectMapper(),tx,null);
        when(db.queryForList(anyString(),eq(String.class),eq(42L))).thenReturn(List.of(
            "{\"polls\":12,\"cd2Errors\":5,\"sources\":[{\"task\":\"receipt\"}]}"));
        store.retry(42);
        verify(db).update(argThat((String sql)->sql.startsWith("UPDATE forum_jobs SET state=") && !sql.contains("manual")),
                argThat((String payload)->payload.contains("receipt") && payload.contains("\"polls\":0") && payload.contains("\"cd2Errors\":0")),eq(42L));
    }

    @Test void recognizesTransientCd2StatusAndRejectsPermissionDenied() {
        var wrapped = new RuntimeException("wrap",
                io.grpc.Status.INTERNAL.withDescription("decode error: list response code not 207").asRuntimeException());
        org.assertj.core.api.Assertions.assertThat(ForumDelivery.transientCd2Status(wrapped))
                .isEqualTo(io.grpc.Status.Code.INTERNAL);
        var denied = io.grpc.Status.PERMISSION_DENIED.withDescription("denied").asRuntimeException();
        org.assertj.core.api.Assertions.assertThat(ForumDelivery.transientCd2Status(denied)).isNull();
    }
}

package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ForumScoreGateTest {
    private final ForumStore.Window daily = new ForumStore.Window("daily", "", "", false,
            ForumStore.DAILY_BY_SCORE, "READY", "");
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ForumStore store = new ForumStore(db, new ObjectMapper(), new TransactionTemplate() {
        @Override public void executeWithoutResult(Consumer<TransactionStatus> action) { action.accept(null); }
    }, null);

    @Test void usesDisplayedScoreAfterRankingAndPreservesOtherExclusions() {
        var posts = IntStream.rangeClosed(1, 41).mapToObj(i -> new ForumRanking.Post(
                i, "2026-12-25", i==1 ? "合集 2V 1GB" : "单片 1V 1GB", 100-i, 100-i)).toList();
        var rows = ForumRanking.rank(posts, false, 100, 10000);
        assertEquals("当日最佳", rows.get(0).badge());
        assertEquals(ForumRanking.MULTI, ForumStore.eligibilityReason(daily, rows.get(0)));
        assertEquals(7.1, rows.get(21).rating());
        assertEquals(7.0, rows.get(22).rating());
        assertEquals(21, rows.stream().filter(r -> ForumStore.eligibilityReason(daily,r).isEmpty()).count());
        assertTrue(rows.subList(22,41).stream().noneMatch(r -> ForumStore.eligibilityReason(daily,r).isEmpty()));
        var history = new ForumStore.Window("history", "", "", true, 4, "READY", "");
        assertEquals("", ForumStore.eligibilityReason(history,rows.get(22)));
    }

    @Test void enqueuesOnceWithoutQuotaAndDoesNotReopenOldPreviews() {
        var legacy = store.decode("""
                {"enabled":true,"time":"03:00","quota":5,"minimum":100,"maximum":10000}
                """, ForumStore.Settings.class);
        assertEquals(100,legacy.minimum());
        assertFalse(store.write(legacy).contains("quota"));
        store.fill(new ForumStore.Window("preview", "", "", false, 0, "READY", ""));
        verifyNoInteractions(db);
        store.snapshot(daily, List.of());
        store.fill(daily);
        verify(db).update(argThat((String sql) -> sql.contains("INSERT IGNORE INTO forum_jobs")
                && sql.contains("r.reason=''") && sql.contains("j.tid IS NULL") && sql.contains("s.tid IS NULL")
                && !sql.contains("LIMIT")), eq("daily"));
        verify(db).update(contains("NOT EXISTS"), eq("高分候选已处理"), eq("daily"), eq("daily"));
    }

    @Test void recoverOnlyFailedDay() {
        var day = "2026-12-31";
        var w = new ForumStore.Window("daily", day, day, false, -1, "FAILED", "");
        var cfg = new ForumStore.Settings(true,"03:00",100,10000);
        var post = new ForumRanking.Post(1, day, "1V 1GB", 1000, 2);
        var other = new ForumRanking.Post(2, "2027-01-01", "1V 2GB", 0, 0);
        assertEquals(10, ForumDailyRecovery.rank(w, List.of(post), cfg).get(0).rating());
        assertThrows(RuntimeException.class, () -> ForumDailyRecovery.rank(w, List.of(post, post), cfg));
        assertThrows(RuntimeException.class, () -> ForumDailyRecovery.rank(w, List.of(post, other), cfg));
        assertThrows(RuntimeException.class, () -> ForumDailyRecovery.rank(daily, List.of(post), cfg));
        var auth = mock(AuthService.class);
        var service = new ForumDailyRecovery(auth, store);
        assertThrows(RuntimeException.class, () -> service.daily(new ForumDailyRecovery.Daily("absent", List.of(post))));
        verify(auth).requireAdminUser();
    }

    @Test void recoverSingleUseSource() {
        var key = store.holdSource("demo");
        assertEquals("demo", store.takeSource(key));
        assertNull(store.takeSource(key));
        var auth = mock(AuthService.class);
        var service = new ForumDailyRecovery(auth, store);
        for (List<String> links : List.of(List.of("x"),List.of("a","b"))) {
            assertThrows(RuntimeException.class, () -> service.source(new ForumDailyRecovery.Source("daily", 1, links)));
        }
        verify(auth,times(2)).requireAdminUser();
        verifyNoInteractions(db);
    }
}

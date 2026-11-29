package com.medianexus.orchestrator.service.ltx;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class LtxReplacementWindowTest {
    private final LocalDate today = LocalDate.of(2026, 11, 29);

    @Test
    void dailyUsesTheConfiguredDayCount() {
        assertThat(LtxReplacementWindow.inDaily(today, 11, 29, 7)).isTrue();
        assertThat(LtxReplacementWindow.inDaily(today, 11, 23, 7)).isTrue();
        assertThat(LtxReplacementWindow.inDaily(today, 11, 22, 7)).isFalse();
    }

    @Test
    void weeklyStartsAfterTheDailyWindow() {
        assertThat(LtxReplacementWindow.inWeeklyFurther(today, 11, 22, 7, 30)).isTrue();
        assertThat(LtxReplacementWindow.inWeeklyFurther(today, 10, 31, 7, 30)).isTrue();
        assertThat(LtxReplacementWindow.inWeeklyFurther(today, 10, 30, 7, 30)).isFalse();
        assertThat(LtxReplacementWindow.inWeeklyFurther(today, 11, 29, 7, 30)).isFalse();
    }

    @Test
    void changingTheDayCountChangesTheWindow() {
        assertThat(LtxReplacementWindow.inDaily(today, 11, 19, 14)).isTrue();
        assertThat(LtxReplacementWindow.inWeeklyFurther(today, 9, 19, 7, 90)).isTrue();
    }
}

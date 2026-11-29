package com.medianexus.orchestrator.service.ltx;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** Date-folder lookback. Library folders use unpadded month.day, and a future date belongs to last year. */
public final class LtxReplacementWindow {
    private LtxReplacementWindow() {
    }

    public static boolean inDaily(LocalDate today, int month, int day, int dailyDays) {
        Long age = ageDays(today, month, day);
        return age != null && age >= 0 && age < dailyDays;
    }

    /** Titles older than the daily window and still inside the weekly window. */
    public static boolean inWeeklyFurther(LocalDate today, int month, int day, int dailyDays, int weeklyDays) {
        Long age = ageDays(today, month, day);
        return age != null && age >= dailyDays && age < weeklyDays;
    }

    static Long ageDays(LocalDate today, int month, int day) {
        LocalDate folder;
        try {
            folder = LocalDate.of(today.getYear(), month, day);
        } catch (DateTimeException invalid) {
            return null;
        }
        if (folder.isAfter(today)) {
            try {
                folder = folder.minusYears(1);
            } catch (DateTimeException invalid) {
                return null;
            }
        }
        return ChronoUnit.DAYS.between(folder, today);
    }
}

package com.ohmytradeagent.orchestrator.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for {@link NextSessionExit}.
 *
 * <p>All trading-day lists are hand-written literals so the calendar logic is exercised in
 * isolation without network or Temporal activity access.
 */
class NextSessionExitTest {

  private static final ZoneId ET = ZoneId.of("America/New_York");
  private static final LocalTime EXIT_09_45 = LocalTime.of(9, 45);

  // ---------------------------------------------------------------------------
  // forFreshEntry
  // ---------------------------------------------------------------------------

  /**
   * A lot entered on a Friday should sell Monday morning — NOT immediately.
   *
   * <p>A1 required test: "fresh Friday 15:55 -> Monday 09:45 (NOT now)".
   */
  @Test
  void forFreshEntry_friday_returnsMondayAt09_45() {
    // Friday 2026-01-02, tradingDays includes Mon 2026-01-05.
    LocalDate friday = LocalDate.of(2026, 1, 2);
    LocalDate monday = LocalDate.of(2026, 1, 5);
    List<LocalDate> tradingDays = List.of(friday, monday, LocalDate.of(2026, 1, 6));

    Instant result = NextSessionExit.forFreshEntry(friday, EXIT_09_45, tradingDays);

    assertThat(result).isEqualTo(ZonedDateTime.of(monday, EXIT_09_45, ET).toInstant());
  }

  /**
   * A lot entered on the Thursday before Good Friday should sell Monday (skipping the holiday).
   *
   * <p>A1 required test: "fresh day before a holiday".
   */
  @Test
  void forFreshEntry_dayBeforeHoliday_skipsHolidayAndReturnsMonday() {
    // Thursday 2026-04-02 (day before Good Friday 2026-04-03).
    // tradingDays does NOT include Friday 2026-04-03 (market holiday).
    LocalDate thursday = LocalDate.of(2026, 4, 2);
    LocalDate monday = LocalDate.of(2026, 4, 6);
    List<LocalDate> tradingDays = List.of(thursday, monday);

    Instant result = NextSessionExit.forFreshEntry(thursday, EXIT_09_45, tradingDays);

    assertThat(result).isEqualTo(ZonedDateTime.of(monday, EXIT_09_45, ET).toInstant());
  }

  /** When tradingDays has no day strictly after entryDateEt, return null. */
  @Test
  void forFreshEntry_noTradingDayAfterEntry_returnsNull() {
    LocalDate friday = LocalDate.of(2026, 1, 2);
    // List contains only friday itself, no day after.
    List<LocalDate> tradingDays = List.of(friday);

    Instant result = NextSessionExit.forFreshEntry(friday, EXIT_09_45, tradingDays);

    assertThat(result).isNull();
  }

  /** Empty trading-day list returns null. */
  @Test
  void forFreshEntry_emptyTradingDays_returnsNull() {
    Instant result = NextSessionExit.forFreshEntry(LocalDate.of(2026, 1, 2), EXIT_09_45, List.of());

    assertThat(result).isNull();
  }

  // ---------------------------------------------------------------------------
  // forAdoption
  // ---------------------------------------------------------------------------

  /**
   * Adoption at 15:57 ET on a trading day — after the 15:50 cutoff — returns next trading day.
   *
   * <p>A1 required test: "adoption 15:57 same day -> next trading day".
   */
  @Test
  void forAdoption_at15_57_tradingDay_returnsNextTradingDay() {
    // Tuesday 2026-01-06 at 15:57 ET; next trading day = Wednesday 2026-01-07.
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    LocalDate wednesday = LocalDate.of(2026, 1, 7);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(15, 57), ET);
    List<LocalDate> tradingDays = List.of(tuesday, wednesday);

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, tradingDays);

    assertThat(result).isEqualTo(ZonedDateTime.of(wednesday, EXIT_09_45, ET).toInstant());
  }

  /**
   * Adoption at 10:00 ET on a trading day — after 09:45 but before 15:50 — returns today 09:45,
   * which is already in the past relative to 10:00 ET (due now).
   *
   * <p>A1 required test: "adoption 10:00 -> due now".
   */
  @Test
  void forAdoption_at10_00_tradingDay_returnsTodayAt09_45_dueNow() {
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(10, 0), ET);
    List<LocalDate> tradingDays = List.of(tuesday, LocalDate.of(2026, 1, 7));

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, tradingDays);

    // Returns today at 09:45 ET — which is before nowEt (10:00), so the workflow fires at once.
    Instant todayAt0945 = ZonedDateTime.of(tuesday, EXIT_09_45, ET).toInstant();
    assertThat(result).isEqualTo(todayAt0945);
    assertThat(result).isBefore(nowEt.toInstant());
  }

  /**
   * Adoption at 08:00 ET on a trading day — before 09:45 and before 15:50 — returns today 09:45 in
   * the future.
   *
   * <p>A1 required test: "adoption 08:00 -> 09:45 today".
   */
  @Test
  void forAdoption_at08_00_tradingDay_returnsTodayAt09_45_inFuture() {
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(8, 0), ET);
    List<LocalDate> tradingDays = List.of(tuesday, LocalDate.of(2026, 1, 7));

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, tradingDays);

    Instant todayAt0945 = ZonedDateTime.of(tuesday, EXIT_09_45, ET).toInstant();
    assertThat(result).isEqualTo(todayAt0945);
    assertThat(result).isAfter(nowEt.toInstant());
  }

  /**
   * Adoption on Saturday (not a trading day) returns Monday.
   *
   * <p>A1 required test: "adoption on Saturday -> Monday".
   */
  @Test
  void forAdoption_saturday_returnsMonday() {
    LocalDate saturday = LocalDate.of(2026, 1, 3);
    LocalDate monday = LocalDate.of(2026, 1, 5);
    ZonedDateTime nowEt = ZonedDateTime.of(saturday, LocalTime.of(10, 0), ET);
    // tradingDays does NOT contain Saturday.
    List<LocalDate> tradingDays = List.of(monday, LocalDate.of(2026, 1, 6));

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, tradingDays);

    assertThat(result).isEqualTo(ZonedDateTime.of(monday, EXIT_09_45, ET).toInstant());
  }

  /**
   * Adoption with an empty trading-day list returns null.
   *
   * <p>A1 required test: "adoption with no calendar".
   */
  @Test
  void forAdoption_emptyTradingDays_returnsNull() {
    ZonedDateTime nowEt = ZonedDateTime.of(LocalDate.of(2026, 1, 6), LocalTime.of(10, 0), ET);

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, List.of());

    assertThat(result).isNull();
  }

  /** Adoption after market close (17:00 ET, a trading day) returns next trading day. */
  @Test
  void forAdoption_afterClose_returnsNextTradingDay() {
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    LocalDate wednesday = LocalDate.of(2026, 1, 7);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(17, 0), ET);
    List<LocalDate> tradingDays = List.of(tuesday, wednesday);

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, tradingDays);

    assertThat(result).isEqualTo(ZonedDateTime.of(wednesday, EXIT_09_45, ET).toInstant());
  }

  /** Adoption exactly at the 15:50 cutoff (not before it) goes to next trading day. */
  @Test
  void forAdoption_at15_50_cutoff_returnsNextTradingDay() {
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    LocalDate wednesday = LocalDate.of(2026, 1, 7);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(15, 50), ET);
    List<LocalDate> tradingDays = List.of(tuesday, wednesday);

    Instant result = NextSessionExit.forAdoption(nowEt, EXIT_09_45, tradingDays);

    assertThat(result).isEqualTo(ZonedDateTime.of(wednesday, EXIT_09_45, ET).toInstant());
  }

  // ---------------------------------------------------------------------------
  // nextWeekdayFallback
  // ---------------------------------------------------------------------------

  /** Weekday before 15:50 ET → returns today at exitEt (may be in the past — due now). */
  @Test
  void nextWeekdayFallback_weekdayBefore1550_returnsToday() {
    // Tuesday 2026-01-06 at 10:00 ET — before the 15:50 cutoff.
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(10, 0), ET);

    Instant result = NextSessionExit.nextWeekdayFallback(nowEt, EXIT_09_45);

    assertThat(result).isEqualTo(ZonedDateTime.of(tuesday, EXIT_09_45, ET).toInstant());
  }

  /** Weekday at or after 15:50 ET → returns NEXT weekday at exitEt. */
  @Test
  void nextWeekdayFallback_weekdayAt1550_returnsNextWeekday() {
    // Tuesday 2026-01-06 at 15:50 ET — at the cutoff, NOT before it.
    LocalDate tuesday = LocalDate.of(2026, 1, 6);
    LocalDate wednesday = LocalDate.of(2026, 1, 7);
    ZonedDateTime nowEt = ZonedDateTime.of(tuesday, LocalTime.of(15, 50), ET);

    Instant result = NextSessionExit.nextWeekdayFallback(nowEt, EXIT_09_45);

    assertThat(result).isEqualTo(ZonedDateTime.of(wednesday, EXIT_09_45, ET).toInstant());
  }

  /** Friday after 15:50 ET → returns Monday (skips Saturday and Sunday). */
  @Test
  void nextWeekdayFallback_fridayAfter1550_returnsMondayAt09_45() {
    // Friday 2027-01-08 at 15:57 ET (the precise scenario from the plan).
    LocalDate friday = LocalDate.of(2027, 1, 8);
    LocalDate monday = LocalDate.of(2027, 1, 11);
    ZonedDateTime nowEt = ZonedDateTime.of(friday, LocalTime.of(15, 57), ET);

    Instant result = NextSessionExit.nextWeekdayFallback(nowEt, EXIT_09_45);

    assertThat(result).isEqualTo(ZonedDateTime.of(monday, EXIT_09_45, ET).toInstant());
  }

  /** Saturday → returns Monday (skips both weekend days). */
  @Test
  void nextWeekdayFallback_saturday_returnsMondayAt09_45() {
    LocalDate saturday = LocalDate.of(2026, 1, 3);
    LocalDate monday = LocalDate.of(2026, 1, 5);
    ZonedDateTime nowEt = ZonedDateTime.of(saturday, LocalTime.of(10, 0), ET);

    Instant result = NextSessionExit.nextWeekdayFallback(nowEt, EXIT_09_45);

    assertThat(result).isEqualTo(ZonedDateTime.of(monday, EXIT_09_45, ET).toInstant());
  }

  /** Sunday → returns Monday (single day skip). */
  @Test
  void nextWeekdayFallback_sunday_returnsMondayAt09_45() {
    LocalDate sunday = LocalDate.of(2026, 1, 4);
    LocalDate monday = LocalDate.of(2026, 1, 5);
    ZonedDateTime nowEt = ZonedDateTime.of(sunday, LocalTime.of(10, 0), ET);

    Instant result = NextSessionExit.nextWeekdayFallback(nowEt, EXIT_09_45);

    assertThat(result).isEqualTo(ZonedDateTime.of(monday, EXIT_09_45, ET).toInstant());
  }

  /** Never returns null — the fallback is always computable without a calendar. */
  @Test
  void nextWeekdayFallback_neverReturnsNull() {
    // Friday 15:57 ET — a case that would return null from forAdoption with an empty list.
    ZonedDateTime nowEt = ZonedDateTime.of(LocalDate.of(2027, 1, 8), LocalTime.of(15, 57), ET);

    Instant result = NextSessionExit.nextWeekdayFallback(nowEt, EXIT_09_45);

    assertThat(result).isNotNull();
  }
}

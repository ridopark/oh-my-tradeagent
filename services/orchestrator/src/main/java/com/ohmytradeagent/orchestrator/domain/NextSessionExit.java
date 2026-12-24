package com.ohmytradeagent.orchestrator.domain;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Pure resolver that maps a PositionWorkflow lot to a concrete sell {@link Instant} for the
 * next-session-exit feature (PLAN-2026-12-23 closing-bell-bounce, Phase 2).
 *
 * <p>Two entry points:
 *
 * <ul>
 *   <li>{@link #forFreshEntry}: used when a new bounce-strategy lot is opened. Returns {@code
 *       exitEt} on the first trading day <em>strictly after</em> {@code entryDateEt}.
 *   <li>{@link #forAdoption}: used by {@code AdoptionWorkflowImpl} when an existing orphan lot is
 *       adopted. If today is a trading day and now is before 15:50 ET, returns {@code exitEt} today
 *       (which may already be in the past, meaning "due now"); otherwise returns {@code exitEt} on
 *       the next trading day.
 * </ul>
 *
 * <p>Both methods return {@code null} when {@code tradingDays} is empty or contains no qualifying
 * date.
 *
 * <p>{@link #nextWeekdayFallback} is a calendar-free fallback used by {@code AdoptionWorkflowImpl}
 * when the trading-calendar activity cannot answer (failure or empty list).
 *
 * <p>Pure: no network, no {@code Instant.now()}, no Temporal activity access.
 */
public final class NextSessionExit {

  private static final ZoneId ET = ZoneId.of("America/New_York");

  /**
   * Cutoff: at or after this time the same-day exit window is closed and the sell is pushed to the
   * next trading day. Set to 15:50 ET so that an adoption at or after 15:50 (including one that
   * triggers right after the 15:55 bounce entry) goes to the next session.
   */
  private static final LocalTime SAME_DAY_CUTOFF = LocalTime.of(15, 50);

  private NextSessionExit() {}

  /**
   * Computes the sell instant for a fresh lot entry.
   *
   * <p>Returns {@code exitEt} on the first trading day in {@code tradingDays} that is strictly
   * after {@code entryDateEt}.
   *
   * @param entryDateEt the calendar date of the entry in US/Eastern time
   * @param exitEt the wall-clock sell time in US/Eastern time
   * @param tradingDays the list of known trading days (may be ordered or unordered)
   * @return the sell instant, or {@code null} if {@code tradingDays} has no day after {@code
   *     entryDateEt}
   */
  public static Instant forFreshEntry(
      LocalDate entryDateEt, LocalTime exitEt, List<LocalDate> tradingDays) {
    LocalDate target =
        tradingDays.stream()
            .filter(d -> d.isAfter(entryDateEt))
            .min(LocalDate::compareTo)
            .orElse(null);
    if (target == null) {
      return null;
    }
    return ZonedDateTime.of(target, exitEt, ET).toInstant();
  }

  /**
   * Computes the sell instant for an adopted lot.
   *
   * <p>Rule:
   *
   * <ul>
   *   <li>If today (per {@code nowEt}) is a trading day <em>and</em> {@code nowEt} is strictly
   *       before {@link #SAME_DAY_CUTOFF} (15:50 ET): return {@code exitEt} today. The returned
   *       instant may already be in the past (e.g. adoption at 10:00 when exit is 09:45), which the
   *       workflow treats as "due now" (fires at once).
   *   <li>Otherwise: return {@code exitEt} on the first trading day strictly after today.
   * </ul>
   *
   * <p>Returns {@code null} if {@code tradingDays} cannot answer (empty list or no qualifying day
   * found).
   *
   * @param nowEt the current time in US/Eastern time (workflow-clock, deterministic)
   * @param exitEt the wall-clock sell time in US/Eastern time
   * @param tradingDays the list of known trading days
   * @return the sell instant, or {@code null}
   */
  public static Instant forAdoption(
      ZonedDateTime nowEt, LocalTime exitEt, List<LocalDate> tradingDays) {
    LocalDate today = nowEt.toLocalDate();
    LocalTime now = nowEt.toLocalTime();
    if (tradingDays.contains(today) && now.isBefore(SAME_DAY_CUTOFF)) {
      return ZonedDateTime.of(today, exitEt, ET).toInstant();
    }
    LocalDate nextTradingDay =
        tradingDays.stream().filter(d -> d.isAfter(today)).min(LocalDate::compareTo).orElse(null);
    if (nextTradingDay == null) {
      return null;
    }
    return ZonedDateTime.of(nextTradingDay, exitEt, ET).toInstant();
  }

  /**
   * Calendar-free fallback sell instant used when the trading-calendar activity cannot answer.
   *
   * <p>Rule (treats weekdays as trading days, no holiday awareness):
   *
   * <ul>
   *   <li>If today is a weekday <em>and</em> {@code nowEt} is strictly before {@link
   *       #SAME_DAY_CUTOFF} (15:50 ET): return {@code exitEt} today. The returned instant may be in
   *       the past (adoption at 10:00 with exit 09:45 → due now), matching the {@link #forAdoption}
   *       semantics.
   *   <li>Otherwise: return {@code exitEt} on the next weekday strictly after today.
   * </ul>
   *
   * @param nowEt the current time in US/Eastern time (workflow-clock, deterministic)
   * @param exitEt the wall-clock sell time in US/Eastern time
   * @return the sell instant — never {@code null}
   */
  public static Instant nextWeekdayFallback(ZonedDateTime nowEt, LocalTime exitEt) {
    LocalDate today = nowEt.toLocalDate();
    LocalTime now = nowEt.toLocalTime();
    DayOfWeek dow = today.getDayOfWeek();
    if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && now.isBefore(SAME_DAY_CUTOFF)) {
      return ZonedDateTime.of(today, exitEt, ET).toInstant();
    }
    LocalDate fallback = today;
    do {
      fallback = fallback.plusDays(1);
    } while (fallback.getDayOfWeek() == DayOfWeek.SATURDAY
        || fallback.getDayOfWeek() == DayOfWeek.SUNDAY);
    return ZonedDateTime.of(fallback, exitEt, ET).toInstant();
  }
}

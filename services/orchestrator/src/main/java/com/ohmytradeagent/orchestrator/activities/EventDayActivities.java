package com.ohmytradeagent.orchestrator.activities;

import io.temporal.activity.ActivityInterface;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Scheduled market-event calendar for strategies that sit out event days ({@code
 * StrategyConfig.skip_event_days}). Runs in-process on the orchestrator-core queue so the calendar
 * file reads stay off the deterministic workflow path.
 */
@ActivityInterface
public interface EventDayActivities {

  /** The answer for a stock whose date is checked and has no report. */
  String EARNINGS_CLEAR = "clear";

  /**
   * Why {@code etDate} is a scheduled event day, or null when it is not: {@code fomc} (Fed decision
   * day), {@code cpi} (inflation report), {@code jobs} (jobs report), or {@code
   * event_calendar_expired} when the date is past what the packaged calendars cover.
   */
  String scheduledEventReason(LocalDate etDate);

  /**
   * Per-symbol skip reason for each stock in {@code symbols} on {@code etDate}:
   *
   * <ul>
   *   <li>{@code earnings_tonight} — this symbol has a date entry matching {@code etDate}.
   *   <li>{@code earnings_unknown} — no {@code through} line for this symbol in the file.
   *   <li>{@code earnings_calendar_expired} — {@code etDate} is strictly after the symbol's {@code
   *       through}.
   *   <li>{@link #EARNINGS_CLEAR} — the date is within the covered range and no entry matches
   *       (clear to trade).
   * </ul>
   *
   * <p>A caller must treat a missing key as {@code earnings_unknown}; clear is an explicit value so
   * that a lost entry can never read as "no earnings". Throws when the packaged file is missing or
   * malformed.
   */
  Map<String, String> earningsSkipReasons(List<String> symbols, LocalDate etDate);
}

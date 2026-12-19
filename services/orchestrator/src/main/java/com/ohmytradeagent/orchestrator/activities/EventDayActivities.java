package com.ohmytradeagent.orchestrator.activities;

import io.temporal.activity.ActivityInterface;
import java.time.LocalDate;

/**
 * Scheduled market-event calendar for strategies that sit out event days ({@code
 * StrategyConfig.skip_event_days}). Runs in-process on the orchestrator-core queue so the calendar
 * file reads stay off the deterministic workflow path.
 */
@ActivityInterface
public interface EventDayActivities {

  /**
   * Why {@code etDate} is a scheduled event day, or null when it is not: {@code fomc} (Fed decision
   * day), {@code cpi} (inflation report), {@code jobs} (jobs report), or {@code
   * event_calendar_expired} when the date is past what the packaged calendars cover.
   */
  String scheduledEventReason(LocalDate etDate);
}

package com.ohmytradeagent.orchestrator.activities;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Reads the packaged event calendars: Fed decision days from {@code fomc-dates.txt} (shared with
 * the gated condor) and the inflation and jobs reports from {@code econ-release-dates.txt}.
 */
@Component
public class EventDayActivitiesImpl implements EventDayActivities {

  static final String ECON_RESOURCE = "/econ-release-dates.txt";

  private volatile Calendar calendar;

  @Override
  public String scheduledEventReason(LocalDate etDate) {
    Calendar c = calendar;
    if (c == null) {
      c =
          load(
              CondorDayActivitiesImpl.loadFomcDays(CondorDayActivitiesImpl.FOMC_RESOURCE),
              readLines(ECON_RESOURCE));
      calendar = c;
    }
    return c.reason(etDate);
  }

  /** The event calendar: a kind per event date, and the last date the calendars cover. */
  record Calendar(Map<LocalDate, String> kinds, LocalDate through) {
    String reason(LocalDate d) {
      if (d.isAfter(through)) {
        return "event_calendar_expired";
      }
      return kinds.get(d);
    }
  }

  static Calendar load(Set<LocalDate> fomcDays, Iterable<String> econLines) {
    Map<LocalDate, String> kinds = new HashMap<>();
    LocalDate through = null;
    for (String raw : econLines) {
      String line = raw.trim();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      String[] parts = line.split("\\s+");
      if (parts.length != 2) {
        throw new IllegalStateException("bad event calendar line: " + line);
      }
      if (parts[0].equals("through")) {
        through = LocalDate.parse(parts[1]);
      } else {
        kinds.put(LocalDate.parse(parts[0]), parts[1]);
      }
    }
    if (through == null) {
      throw new IllegalStateException("event calendar has no `through` line");
    }
    // A Fed decision wins when two events share a day.
    fomcDays.forEach(d -> kinds.put(d, "fomc"));
    return new Calendar(Map.copyOf(kinds), through);
  }

  private static Iterable<String> readLines(String resource) {
    try (InputStream in = EventDayActivitiesImpl.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("classpath resource " + resource + " is missing");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}

package com.ohmytradeagent.orchestrator.activities;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Reads the packaged event calendars: Fed decision days from {@code fomc-dates.txt} (shared with
 * the gated condor), inflation and jobs reports from {@code econ-release-dates.txt}, and stock
 * earnings skip dates from {@code earnings-dates.txt}.
 */
@Component
public class EventDayActivitiesImpl implements EventDayActivities {

  static final String ECON_RESOURCE = "/econ-release-dates.txt";

  static final String EARNINGS_RESOURCE = "/earnings-dates.txt";

  private volatile Calendar calendar;

  private volatile EarningsCalendar earningsCalendar;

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

  /**
   * Earnings skip calendar: per-stock skip dates and the last date the operator has verified for
   * each stock. File format (see {@code scripts/data/earnings-dates.txt}):
   *
   * <ul>
   *   <li>{@code SYMBOL YYYY-MM-DD} — do not buy this symbol on this date.
   *   <li>{@code SYMBOL through YYYY-MM-DD} — the last date the operator has checked.
   *   <li>{@code #} — comment lines, ignored.
   * </ul>
   */
  record EarningsCalendar(Map<String, LocalDate> throughs, Map<String, List<LocalDate>> dates) {

    /**
     * Per-symbol skip reason for {@code etDate}:
     *
     * <ul>
     *   <li>{@code earnings_tonight} — this symbol has a date entry matching {@code etDate}.
     *   <li>{@code earnings_unknown} — no {@code through} line for this symbol.
     *   <li>{@code earnings_calendar_expired} — {@code etDate} is strictly after the symbol's
     *       {@code through}.
     *   <li>{@link #EARNINGS_CLEAR} — the date is within the covered range and no entry matches.
     * </ul>
     */
    Map<String, String> earningsSkipReasons(List<String> symbols, LocalDate etDate) {
      Map<String, String> result = new HashMap<>();
      for (String sym : symbols) {
        LocalDate through = throughs.get(sym);
        if (through == null) {
          result.put(sym, "earnings_unknown");
        } else if (etDate.isAfter(through)) {
          result.put(sym, "earnings_calendar_expired");
        } else if (dates.getOrDefault(sym, List.of()).contains(etDate)) {
          result.put(sym, "earnings_tonight");
        } else {
          result.put(sym, EARNINGS_CLEAR);
        }
      }
      return Collections.unmodifiableMap(result);
    }

    /** The last date the operator has verified for {@code symbol}, or {@code null} if unknown. */
    LocalDate through(String symbol) {
      return throughs.get(symbol);
    }

    /** All listed skip dates for {@code symbol}. */
    List<LocalDate> dates(String symbol) {
      return dates.getOrDefault(symbol, List.of());
    }
  }

  /**
   * Parses earnings-dates lines. Lines with two tokens are earnings dates ({@code SYMBOL DATE});
   * lines with three tokens must have {@code through} as the second token ({@code SYMBOL through
   * DATE}). Any other non-comment, non-blank line throws {@code IllegalStateException}.
   */
  static EarningsCalendar loadEarnings(Iterable<String> lines) {
    Map<String, LocalDate> throughs = new HashMap<>();
    Map<String, List<LocalDate>> dates = new HashMap<>();
    for (String raw : lines) {
      String line = raw.trim();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      String[] parts = line.split("\\s+");
      try {
        if (parts.length == 3 && "through".equals(parts[1])) {
          throughs.put(parts[0], LocalDate.parse(parts[2]));
        } else if (parts.length == 2) {
          dates.computeIfAbsent(parts[0], k -> new ArrayList<>()).add(LocalDate.parse(parts[1]));
        } else {
          throw new IllegalStateException("bad earnings calendar line: " + line);
        }
      } catch (java.time.format.DateTimeParseException e) {
        throw new IllegalStateException("bad date in earnings calendar line: " + line, e);
      }
    }
    Map<String, List<LocalDate>> immutableDates = new HashMap<>();
    dates.forEach((k, v) -> immutableDates.put(k, List.copyOf(v)));
    return new EarningsCalendar(Map.copyOf(throughs), Map.copyOf(immutableDates));
  }

  @Override
  public Map<String, String> earningsSkipReasons(List<String> symbols, LocalDate etDate) {
    EarningsCalendar ec = earningsCalendar;
    if (ec == null) {
      ec = loadEarnings(readLines(EARNINGS_RESOURCE));
      earningsCalendar = ec;
    }
    return ec.earningsSkipReasons(symbols, etDate);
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

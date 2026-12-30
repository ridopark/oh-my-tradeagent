package com.ohmytradeagent.orchestrator.activities;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ohmytradeagent.orchestrator.domain.BounceRules;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EventDayActivitiesImplTest {

  @Test
  void packagedCalendars_nameEachKindOfEventDay() {
    EventDayActivitiesImpl impl = new EventDayActivitiesImpl();
    assertThat(impl.scheduledEventReason(LocalDate.parse("2026-01-28"))).isEqualTo("fomc");
    assertThat(impl.scheduledEventReason(LocalDate.parse("2026-01-13"))).isEqualTo("cpi");
    assertThat(impl.scheduledEventReason(LocalDate.parse("2027-01-08"))).isEqualTo("jobs");
    assertThat(impl.scheduledEventReason(LocalDate.parse("2026-12-21"))).isNull();
  }

  /**
   * A month missing from the file would trade its event day as an ordinary day, and the expiry
   * guard cannot see that. Every month up to `through` must carry one cpi and one jobs date.
   */
  @Test
  void packagedEconCalendar_hasOneCpiAndOneJobsDateInEveryCoveredMonth() throws Exception {
    List<String> lines;
    try (var in = getClass().getResourceAsStream(EventDayActivitiesImpl.ECON_RESOURCE)) {
      lines =
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList();
    }
    EventDayActivitiesImpl.Calendar c = EventDayActivitiesImpl.load(Set.of(), lines);
    java.time.YearMonth last = java.time.YearMonth.from(c.through());
    for (java.time.YearMonth m = java.time.YearMonth.of(2026, 1);
        !m.isAfter(last);
        m = m.plusMonths(1)) {
      java.time.YearMonth month = m;
      for (String kind : List.of("cpi", "jobs")) {
        long n =
            c.kinds().entrySet().stream()
                .filter(e -> e.getValue().equals(kind))
                .filter(e -> java.time.YearMonth.from(e.getKey()).equals(month))
                .count();
        assertThat(n).as("%s dates in %s", kind, month).isEqualTo(1);
      }
    }
  }

  @Test
  void dateAfterThrough_isReportedAsExpired_notAsNoEvent() {
    EventDayActivitiesImpl.Calendar c =
        EventDayActivitiesImpl.load(
            Set.of(), List.of("# comment", "through 2027-01-31", "2027-01-08 jobs"));
    assertThat(c.reason(LocalDate.parse("2027-01-31"))).isNull();
    assertThat(c.reason(LocalDate.parse("2027-02-01"))).isEqualTo("event_calendar_expired");
  }

  @Test
  void fedDecision_winsWhenTwoEventsShareADay() {
    EventDayActivitiesImpl.Calendar c =
        EventDayActivitiesImpl.load(
            Set.of(LocalDate.parse("2027-01-08")),
            List.of("through 2027-12-31", "2027-01-08 jobs"));
    assertThat(c.reason(LocalDate.parse("2027-01-08"))).isEqualTo("fomc");
  }

  @Test
  void missingThroughLine_isAnError() {
    assertThatThrownBy(() -> EventDayActivitiesImpl.load(Set.of(), List.of("2027-01-08 jobs")))
        .isInstanceOf(IllegalStateException.class);
  }

  // ── step-3: earningsSkipReasons ───────────────────────────────────────────────────────────────

  /**
   * earningsSkipReasons happy-path: AAPL has a date listed for the query date → earnings_tonight;
   * NVDA has a through that has expired → earnings_calendar_expired; a symbol with no through line
   * → earnings_unknown; a date in coverage and not listed → clear.
   */
  @Test
  void earningsSkipReasons_happyPath() {
    // AAPL: through 2027-02-15, date 2027-01-28 listed
    // NVDA: through 2027-01-15 (expired for 2027-01-28)
    // GOOGL: no through line (unknown)
    // MSFT: through 2027-02-15, no date on 2027-01-28 → clear
    List<String> lines =
        List.of(
            "# earnings dates",
            "AAPL through 2027-02-15",
            "AAPL 2027-01-28",
            "NVDA through 2027-01-15",
            "MSFT through 2027-02-15");
    LocalDate etDate = LocalDate.parse("2027-01-28");
    Map<String, String> result =
        EventDayActivitiesImpl.loadEarnings(lines)
            .earningsSkipReasons(List.of("AAPL", "NVDA", "GOOGL", "MSFT"), etDate);
    assertThat(result.get("AAPL")).isEqualTo("earnings_tonight");
    assertThat(result.get("NVDA")).isEqualTo("earnings_calendar_expired");
    assertThat(result.get("GOOGL")).isEqualTo("earnings_unknown");
    assertThat(result.get("MSFT")).isEqualTo(EventDayActivities.EARNINGS_CLEAR);
  }

  /** A date that falls on the last day of the through range (≤ through) → not expired. */
  @Test
  void earningsSkipReasons_dateAtThrough_notExpired() {
    List<String> lines = List.of("AAPL through 2027-01-28");
    LocalDate etDate = LocalDate.parse("2027-01-28");
    Map<String, String> result =
        EventDayActivitiesImpl.loadEarnings(lines).earningsSkipReasons(List.of("AAPL"), etDate);
    // On the through date itself: covered (≤ through), no date listed → clear
    assertThat(result.get("AAPL")).isEqualTo(EventDayActivities.EARNINGS_CLEAR);
  }

  /** A line with more than two tokens is a malformed line and must throw. */
  @Test
  void earningsSkipReasons_badLine_throws() {
    List<String> lines = List.of("AAPL through 2027-01-28 extra-token");
    assertThatThrownBy(() -> EventDayActivitiesImpl.loadEarnings(lines))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> EventDayActivitiesImpl.loadEarnings(List.of("AAPL 2027-13-45")))
        .isInstanceOf(IllegalStateException.class);
  }

  /**
   * The packaged earnings-dates.txt must contain a {@code through} line for every symbol in
   * BounceRules.STOCKS, and no date after its symbol's through.
   */
  @Test
  void packagedEarningsCalendar_hasAllStocksAndNoDatesAfterThrough() throws Exception {
    List<String> lines;
    try (var in = getClass().getResourceAsStream(EventDayActivitiesImpl.EARNINGS_RESOURCE)) {
      assertThat(in).as("earnings-dates.txt must be on the classpath").isNotNull();
      lines =
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList();
    }
    EventDayActivitiesImpl.EarningsCalendar ec = EventDayActivitiesImpl.loadEarnings(lines);
    // Every STOCKS symbol must have a through line.
    for (String sym : BounceRules.STOCKS) {
      assertThat(ec.through(sym)).as("through line for %s", sym).isNotNull();
    }
    // No date in the file should fall after its symbol's through.
    for (String sym : BounceRules.STOCKS) {
      LocalDate through = ec.through(sym);
      for (LocalDate d : ec.dates(sym)) {
        assertThat(d)
            .as("date %s for %s is after through %s", d, sym, through)
            .isBeforeOrEqualTo(through);
      }
    }
  }

  /**
   * The image build copies the calendars one by one, so a forgotten line leaves one out silently.
   */
  @Test
  void everyCalendarIsCopiedIntoTheImageBuild() throws Exception {
    String dockerfile =
        java.nio.file.Files.readString(
            java.nio.file.Path.of("../../infra/docker/java-service.Dockerfile"));
    assertThat(dockerfile)
        .contains("\nCOPY scripts/data/fomc-dates.txt ")
        .contains("\nCOPY scripts/data" + EventDayActivitiesImpl.ECON_RESOURCE + " ")
        .contains("\nCOPY scripts/data" + EventDayActivitiesImpl.EARNINGS_RESOURCE + " ");
  }

  /**
   * A list that does not trigger both workflows is merged but never reaches the running service,
   * and nothing says so (2026-12-29, PR #1143).
   */
  @Test
  void everyPackagedListTriggersABuildAndAnOrchestratorRoll() throws Exception {
    java.nio.file.Path root = java.nio.file.Path.of("../..");
    String pom = java.nio.file.Files.readString(root.resolve("services/orchestrator/pom.xml"));
    String build =
        java.nio.file.Files.readString(root.resolve(".github/workflows/build-images.yml"));
    String deploy = java.nio.file.Files.readString(root.resolve(".github/workflows/deploy.yml"));
    List<String> lists =
        java.util.regex.Pattern.compile("<include>(.+\\.txt)</include>")
            .matcher(pom)
            .results()
            .map(m -> "scripts/data/" + m.group(1))
            .toList();
    assertThat(lists).contains("scripts/data/earnings-dates.txt");
    for (String list : lists) {
      assertThat(build.split(java.util.regex.Pattern.quote("- \"" + list + "\""), -1))
          .as("%s in the push and pull_request paths of build-images.yml", list)
          .hasSize(3);
      assertThat(deploy).as("%s in deploy.yml's service mapping", list).contains(list);
    }
  }
}

package com.ohmytradeagent.orchestrator.activities;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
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
}

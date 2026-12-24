package com.ohmytradeagent.orchestrator.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.StrategyConfig;
import com.ohmytradeagent.orchestrator.platform.StrategyRegistry;
import com.ohmytradeagent.orchestrator.platform.TenantStrategy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.schedules.Schedule;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleHandle;
import io.temporal.client.schedules.ScheduleListDescription;
import io.temporal.serviceclient.WorkflowServiceStubs;
import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BounceScheduleBootstrapperTest {

  private static final TenantStrategy TS = new TenantStrategy("staging_paper", "bounce_v1");

  private final StrategyRegistry registry = mock(StrategyRegistry.class);
  private final ScheduleClient client = mock(ScheduleClient.class);
  private final BounceScheduleBootstrapper bootstrapper =
      new BounceScheduleBootstrapper(
          mock(WorkflowClient.class), mock(WorkflowServiceStubs.class), registry);

  private static StrategyConfig bounce() {
    return new StrategyConfig()
        .withBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_PAPER)
        .withBounceEntryEt("15:55");
  }

  @Test
  void fireTime_isEntryMinusOneMinute() {
    assertThat(BounceScheduleBootstrapper.fireTime(bounce())).isEqualTo(LocalTime.of(15, 54));
  }

  @Test
  void fireTime_nullWhenDarkDisabledOrNotPaper() {
    assertThat(BounceScheduleBootstrapper.fireTime(new StrategyConfig())).isNull();
    assertThat(BounceScheduleBootstrapper.fireTime(bounce().withEnabled(false))).isNull();
    assertThat(
            BounceScheduleBootstrapper.fireTime(
                bounce().withBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_LIVE)))
        .isNull();
  }

  @Test
  void enabledStrategy_getsItsSchedule_andAStaleTimeIsReaped() {
    when(registry.list()).thenReturn(List.of(TS));
    when(registry.get("staging_paper", "bounce_v1")).thenReturn(bounce());
    ScheduleListDescription stale = mock(ScheduleListDescription.class);
    when(stale.getScheduleId()).thenReturn("bounce-v1-t-staging_paper-s-bounce_v1-1600");
    when(client.listSchedules()).thenReturn(Stream.of(stale));
    ScheduleHandle handle = mock(ScheduleHandle.class);
    when(client.getHandle("bounce-v1-t-staging_paper-s-bounce_v1-1600")).thenReturn(handle);

    bootstrapper.runWith(client);

    verify(handle).delete();
    verify(client).createSchedule(eq("bounce-v1-t-staging_paper-s-bounce_v1-1554"), any(), any());
  }

  @Test
  void schedule_hasCatchUpWindowOfOneMinute() {
    // MEDIUM-5: catch-up window must be 1 minute so a missed Tuesday fire on Wednesday
    // does not create a catch-up run.
    when(registry.list()).thenReturn(List.of(TS));
    when(registry.get("staging_paper", "bounce_v1")).thenReturn(bounce());
    when(client.listSchedules()).thenReturn(java.util.stream.Stream.of());

    bootstrapper.runWith(client);

    ArgumentCaptor<Schedule> scheduleCaptor = ArgumentCaptor.forClass(Schedule.class);
    verify(client).createSchedule(any(), scheduleCaptor.capture(), any());
    Schedule created = scheduleCaptor.getValue();
    assertThat(created.getPolicy()).isNotNull();
    assertThat(created.getPolicy().getCatchupWindow()).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void disabledStrategy_hasItsScheduleReaped_andNoneCreated() {
    when(registry.list()).thenReturn(List.of(TS));
    when(registry.get("staging_paper", "bounce_v1")).thenReturn(bounce().withEnabled(false));
    ScheduleListDescription live = mock(ScheduleListDescription.class);
    when(live.getScheduleId()).thenReturn("bounce-v1-t-staging_paper-s-bounce_v1-1554");
    when(client.listSchedules()).thenReturn(Stream.of(live));
    ScheduleHandle handle = mock(ScheduleHandle.class);
    when(client.getHandle("bounce-v1-t-staging_paper-s-bounce_v1-1554")).thenReturn(handle);

    bootstrapper.runWith(client);

    verify(handle).delete();
    verify(client, never()).createSchedule(any(), any(), any());
  }
}

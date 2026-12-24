package com.ohmytradeagent.marketdata.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.activities.BounceMarketActivity;
import com.ohmytradeagent.contract.activities.CondorMarketActivity;
import com.ohmytradeagent.contract.activities.EntryLiquidityActivity;
import com.ohmytradeagent.contract.activities.GetEquityQuoteActivity;
import com.ohmytradeagent.contract.activities.GetOptionQuoteActivity;
import com.ohmytradeagent.contract.activities.SubscribeEquityActivity;
import com.ohmytradeagent.contract.activities.SubscribePremiumActivity;
import com.ohmytradeagent.contract.activities.WatchlistReferenceActivity;
import com.ohmytradeagent.marketdata.activities.SubscribeEquityActivityImpl;
import com.ohmytradeagent.marketdata.activities.SubscribePremiumActivityImpl;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import io.temporal.client.WorkflowClient;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import java.lang.reflect.Field;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class TemporalWorkerConfigTest {

  /**
   * R1: the equity feed must fan out on its OWN dispatcher so a burst of equity ticks can't starve
   * copytrade's premium (chandelier) tick dispatch.
   */
  @Test
  void equityAndPremiumDispatchers_areDistinctInstances() {
    TemporalWorkerConfig cfg = new TemporalWorkerConfig();
    ExecutorService premium = cfg.tickDispatcher();
    ExecutorService equity = cfg.equityTickDispatcher();
    try {
      assertThat(equity).isNotSameAs(premium);
    } finally {
      premium.shutdownNow();
      equity.shutdownNow();
    }
  }

  /**
   * Validates the actual Spring wiring (not just bean existence): with both dispatcher beans
   * present, {@code SubscribeEquityActivityImpl} must receive the qualified {@code
   * equityTickDispatcher} and {@code SubscribePremiumActivityImpl} the {@code @Primary} {@code
   * tickDispatcher}. A typo'd qualifier or a future bean rename fails this test instead of only
   * failing at pod startup.
   */
  @Test
  void activities_areWiredToTheirRespectiveDispatchers() {
    ExecutorService premium = Executors.newSingleThreadExecutor();
    ExecutorService equity = Executors.newSingleThreadExecutor();
    ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor();
    MarketDataProvider provider = mock(MarketDataProvider.class);
    WorkflowClient client = mock(WorkflowClient.class);
    try {
      new ApplicationContextRunner()
          .withBean(
              "tickDispatcher", ExecutorService.class, () -> premium, bd -> bd.setPrimary(true))
          .withBean("equityTickDispatcher", ExecutorService.class, () -> equity)
          .withBean("equityFeedWatchdog", ScheduledExecutorService.class, () -> watchdog)
          .withBean(MarketDataProvider.class, () -> provider)
          .withBean(WorkflowClient.class, () -> client)
          .withBean(SubscribeEquityActivityImpl.class)
          .withBean(SubscribePremiumActivityImpl.class)
          .run(
              ctx -> {
                assertThat(ctx).hasNotFailed();
                assertThat(dispatcherOf(ctx.getBean(SubscribeEquityActivityImpl.class)))
                    .isSameAs(equity);
                assertThat(dispatcherOf(ctx.getBean(SubscribePremiumActivityImpl.class)))
                    .isSameAs(premium);
              });
    } finally {
      premium.shutdownNow();
      equity.shutdownNow();
      watchdog.shutdownNow();
    }
  }

  /**
   * PLAN-2026-12-21 Phase 2: the watchlist confirm-on-fire quote read must be served here. An
   * orchestrator that calls GetEquityQuote against a worker without it rejects every breakout fire.
   */
  @Test
  void worker_registersTheConfirmOnFireQuoteRead() {
    WorkerFactory factory = mock(WorkerFactory.class);
    Worker worker = mock(Worker.class);
    when(factory.newWorker(any())).thenReturn(worker);
    GetEquityQuoteActivity equityQuote = mock(GetEquityQuoteActivity.class);

    new TemporalWorkerConfig()
        .worker(
            factory,
            mock(SubscribePremiumActivity.class),
            mock(GetOptionQuoteActivity.class),
            equityQuote,
            mock(SubscribeEquityActivity.class),
            mock(CondorMarketActivity.class),
            mock(EntryLiquidityActivity.class),
            mock(WatchlistReferenceActivity.class),
            mock(BounceMarketActivity.class));

    Object[] registered =
        Mockito.mockingDetails(worker).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("registerActivitiesImplementations"))
            .map(i -> (Object[]) i.getRawArguments()[0])
            .findFirst()
            .orElseThrow();
    assertThat(registered).contains(equityQuote);
  }

  /** R2: the bounce-market activity must be registered so the bounce session's stub resolves. */
  @Test
  void worker_registersTheBounceMarketActivity() {
    WorkerFactory factory = mock(WorkerFactory.class);
    Worker worker = mock(Worker.class);
    when(factory.newWorker(any())).thenReturn(worker);
    BounceMarketActivity bounceMarket = mock(BounceMarketActivity.class);

    new TemporalWorkerConfig()
        .worker(
            factory,
            mock(SubscribePremiumActivity.class),
            mock(GetOptionQuoteActivity.class),
            mock(GetEquityQuoteActivity.class),
            mock(SubscribeEquityActivity.class),
            mock(CondorMarketActivity.class),
            mock(EntryLiquidityActivity.class),
            mock(WatchlistReferenceActivity.class),
            bounceMarket);

    Object[] registered =
        Mockito.mockingDetails(worker).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("registerActivitiesImplementations"))
            .map(i -> (Object[]) i.getRawArguments()[0])
            .findFirst()
            .orElseThrow();
    assertThat(registered).contains(bounceMarket);
  }

  private static ExecutorService dispatcherOf(Object activity) throws Exception {
    Field f = activity.getClass().getDeclaredField("dispatcher");
    f.setAccessible(true);
    return (ExecutorService) f.get(activity);
  }
}

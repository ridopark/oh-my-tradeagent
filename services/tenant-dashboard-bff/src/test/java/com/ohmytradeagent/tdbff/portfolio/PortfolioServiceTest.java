package com.ohmytradeagent.tdbff.portfolio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.tdbff.platform.DbStrategyConfigReader;
import com.ohmytradeagent.tdbff.platform.TenantStrategyResolver;
import com.ohmytradeagent.tdbff.positions.PositionLifecycleReader;
import com.ohmytradeagent.tdbff.positions.PositionsReader;
import com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition;
import com.ohmytradeagent.tdbff.positions.TradeContextSpotReader;
import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PortfolioServiceTest {

  private final PositionsReader positionsReader = mock(PositionsReader.class);
  private final RealizedPnlCalculator realizedPnl = mock(RealizedPnlCalculator.class);
  private final AccountEquityClient accountEquity = mock(AccountEquityClient.class);
  private final BrokerPositionsClient brokerPositions = mock(BrokerPositionsClient.class);
  private final TenantStrategyResolver strategyResolver = mock(TenantStrategyResolver.class);
  private final DbStrategyConfigReader strategyRegistry = mock(DbStrategyConfigReader.class);
  private final TradeContextSpotReader entrySpotReader = mock(TradeContextSpotReader.class);
  private final PositionLifecycleReader lifecycleReader = mock(PositionLifecycleReader.class);
  private final MarketDataQuoteClient equityQuotes = mock(MarketDataQuoteClient.class);

  private final PortfolioService service = newService(false, 9);

  PortfolioServiceTest() {
    // Default: no live marks (fail-open empty). Tests that exercise the join override this.
    when(brokerPositions.marksFor(any(), any(), any())).thenReturn(Map.of());
    // Default realized P&L (today + all-time) to zero from the SINGLE consolidated call; the
    // aggregation test overrides per strategy.
    when(realizedPnl.computeRealized(any(), any(), any())).thenReturn(rp("0", "0"));
    // Default: no recorded entry spot and no live equity quote — the underlying columns must be
    // absent-tolerant, since that is the state for any position entered before the #783 recorder.
    when(entrySpotReader.entrySpotByWorkflowId(any(), any())).thenReturn(Map.of());
    when(lifecycleReader.lifecycleByWorkflowId(any(), any())).thenReturn(Map.of());
  }

  // Builds the consolidated {today, all-time} record PortfolioService now reads per strategy.
  private static RealizedPnlCalculator.RealizedPnl rp(String today, String allTime) {
    return new RealizedPnlCalculator.RealizedPnl(new BigDecimal(today), new BigDecimal(allTime));
  }

  private PortfolioService newService(boolean exposeAccountNumber, long subreadTimeoutSeconds) {
    return new PortfolioService(
        positionsReader,
        realizedPnl,
        accountEquity,
        brokerPositions,
        strategyResolver,
        strategyRegistry,
        entrySpotReader,
        lifecycleReader,
        equityQuotes,
        exposeAccountNumber,
        subreadTimeoutSeconds);
  }

  @Test
  @SuppressWarnings("unchecked")
  void sumsRealizedPnlAcrossStrategiesAndUnionsEquityPerBrokerTarget() {
    // Two strategies; realized P&L must be summed and the two equal broker_targets unioned to one.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1", "s2"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1", "s1", "SYM1", 2, new BigDecimal("1.50"), new BigDecimal("300.00")),
                new OpenPosition(
                    "wf2", "s2", "SYM2", 1, new BigDecimal("2.00"), new BigDecimal("200.00"))));
    // One consolidated call per strategy carries BOTH today and all-time.
    when(realizedPnl.computeRealized(eq("acme"), eq("s1"), any(LocalDate.class)))
        .thenReturn(rp("100.00", "250.00"));
    when(realizedPnl.computeRealized(eq("acme"), eq("s2"), any(LocalDate.class)))
        .thenReturn(rp("50.00", "-30.00"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(strategyRegistry.brokerTarget("acme", "s2")).thenReturn("alpaca-paper"); // same -> union
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(
            new AccountEquityClient.BrokerAccount(new BigDecimal("10000.00"), "PA3ER05HLHMB"));

    Map<String, Object> body = service.portfolio("acme");

    assertThat(body.get("tenant_id")).isEqualTo("acme");
    // P&L summed across strategies: 100 + 50.
    assertThat(body.get("realized_pnl_today")).isEqualTo(new BigDecimal("150.00"));
    // Since-inception P&L summed across strategies the same way: 250 + (-30).
    assertThat(body.get("realized_pnl_all_time")).isEqualTo(new BigDecimal("220.00"));
    // Open notional summed across positions: 300 + 200.
    assertThat(body.get("sum_open_notional")).isEqualTo(new BigDecimal("500.00"));
    assertThat(body.get("open_positions_count")).isEqualTo(2);
    // Both strategies route to the same broker_target -> a single equity entry.
    var equity = (List<Map<String, Object>>) body.get("account_equity");
    assertThat(equity).hasSize(1);
    assertThat(equity.get(0)).containsEntry("broker_target", "alpaca-paper");
    assertThat(equity.get(0)).containsEntry("equity", new BigDecimal("10000.00"));
    // Flag defaults false -> the informational account_number is NOT exposed even when present.
    assertThat(equity.get(0)).doesNotContainKey("account_number");
    // Honest-labeling fields are always present.
    assertThat(body).containsEntry("unrealized_pnl", null);
    assertThat(body.get("account_equity_scope")).asString().contains("NOT this tenant's");

    // ONE full-history fetch per strategy: the consolidated call runs once each and the old
    // two-pass methods are never invoked from PortfolioService.
    verify(realizedPnl).computeRealized(eq("acme"), eq("s1"), any(LocalDate.class));
    verify(realizedPnl).computeRealized(eq("acme"), eq("s2"), any(LocalDate.class));
    verify(realizedPnl, never()).computeRealizedPnl(any(), any(), any());
    verify(realizedPnl, never()).computeRealizedPnlAllTime(any(), any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void emitsIntradayTodayPlFromEquityMinusLastEquity_prodRealLossCase() {
    // The live-incident shape: equity=50,477.06, last_equity=52,259.56 (prior market close) →
    // today_pl = equity - last_equity = -1,782.50 (a LOSS). This is the GENUINE intraday "today",
    // not Alpaca portfolio-history's last completed daily bar. last_equity is surfaced alongside so
    // the header can aggregate the percentage denominator across broker_targets.
    when(strategyResolver.strategyIdsForTenant("prod_real")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("prod_real")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("prod_real"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("prod_real", "s1")).thenReturn("alpaca-live");
    when(accountEquity.snapshotFor("prod_real", "alpaca-live"))
        .thenReturn(
            new AccountEquityClient.BrokerAccount(
                new BigDecimal("50477.06"), "847309116", new BigDecimal("52259.56")));

    var equity = (List<Map<String, Object>>) service.portfolio("prod_real").get("account_equity");

    assertThat(equity).hasSize(1);
    assertThat((BigDecimal) equity.get(0).get("today_pl")).isEqualByComparingTo("-1782.50");
    assertThat((BigDecimal) equity.get(0).get("last_equity")).isEqualByComparingTo("52259.56");
  }

  @Test
  @SuppressWarnings("unchecked")
  void passesFundingDetailThroughOnTheAccountRow() {
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-live");
    when(accountEquity.snapshotFor("acme", "alpaca-live"))
        .thenReturn(
            new AccountEquityClient.BrokerAccount(
                new BigDecimal("5000"),
                null,
                null,
                new BigDecimal("812.40"),
                2L,
                1L,
                BigDecimal.ONE,
                new BigDecimal("2500")));

    var row = ((List<Map<String, Object>>) service.portfolio("acme").get("account_equity")).get(0);

    assertThat(row)
        .containsEntry("options_buying_power", new BigDecimal("812.40"))
        .containsEntry("options_approved_level", 2L)
        .containsEntry("options_trading_level", 1L)
        .containsEntry("multiplier", BigDecimal.ONE)
        .containsEntry("pending_transfer_in", new BigDecimal("2500"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void fundingDetailIsNullNotZeroWhenTheSnapshotLacksIt() {
    // An exec predating #942 sends none of these; the row must carry null (dashboard hides it),
    // never 0 — "$0 options buying power" would read as a broke account.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000.00"), null));

    var row = ((List<Map<String, Object>>) service.portfolio("acme").get("account_equity")).get(0);

    assertThat(row)
        .containsEntry("options_buying_power", null)
        .containsEntry("options_approved_level", null)
        .containsEntry("options_trading_level", null)
        .containsEntry("multiplier", null)
        .containsEntry("pending_transfer_in", null);
  }

  @Test
  @SuppressWarnings("unchecked")
  void todayPlIsNullWhenLastEquityUnavailable() {
    // last_equity absent (older producer / broker adapter that doesn't expose it, or a degraded
    // snapshot) → today_pl and today_pl_pct are null (never fabricated); the dashboard falls back
    // to
    // the last completed daily bar.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    // Two-arg BrokerAccount => lastEquity is null.
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000.00"), null));

    var equity = (List<Map<String, Object>>) service.portfolio("acme").get("account_equity");

    assertThat(equity).hasSize(1);
    assertThat(equity.get(0)).containsEntry("today_pl", null);
    assertThat(equity.get(0)).containsEntry("last_equity", null);
  }

  @Test
  @SuppressWarnings("unchecked")
  void distinctBrokerTargetsEachGetTheirOwnEquityEntry() {
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1", "s2"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(strategyRegistry.brokerTarget("acme", "s2")).thenReturn("tradier-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("100"), null));
    when(accountEquity.snapshotFor("acme", "tradier-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("200"), null));

    Map<String, Object> body = service.portfolio("acme");

    var equity = (List<Map<String, Object>>) body.get("account_equity");
    assertThat(equity).hasSize(2);
    assertThat(equity)
        .extracting(m -> m.get("broker_target"))
        .containsExactly("alpaca-paper", "tradier-paper");
  }

  @Test
  @SuppressWarnings("unchecked")
  void exposesAccountNumberOnlyWhenTheDevFlagIsEnabled() {
    // Same fixture, two flag states: FALSE omits account_number; TRUE includes it.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(
            new AccountEquityClient.BrokerAccount(new BigDecimal("10000.00"), "PA3ER05HLHMB"));

    PortfolioService flagOff = newService(false, 9);
    var offRows = (List<Map<String, Object>>) flagOff.portfolio("acme").get("account_equity");
    assertThat(offRows).hasSize(1);
    assertThat(offRows.get(0)).containsEntry("equity", new BigDecimal("10000.00"));
    assertThat(offRows.get(0)).doesNotContainKey("account_number");

    PortfolioService flagOn = newService(true, 9);
    var onRows = (List<Map<String, Object>>) flagOn.portfolio("acme").get("account_equity");
    assertThat(onRows).hasSize(1);
    assertThat(onRows.get(0)).containsEntry("account_number", "PA3ER05HLHMB");
  }

  @Test
  @SuppressWarnings("unchecked")
  void positionSubReadTimeoutDegradesToEmptyNotWholePageFailure() throws Exception {
    // A stalled position-state fan-out (e.g. orchestrator worker down) must NOT fail the page: the
    // positions section degrades to empty while the (fast) equity section still comes through.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenAnswer(
            inv -> {
              Thread.sleep(3000);
              return List.of();
            });
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("100"), null));

    // 1s budget so the stalled sub-read degrades quickly under test.
    PortfolioService fast = newService(false, 1);
    Map<String, Object> body = fast.portfolio("acme");

    assertThat(body.get("open_positions_count")).isEqualTo(0);
    assertThat((List<Map<String, Object>>) body.get("open_positions")).isEmpty();
    assertThat(body.get("sum_open_notional")).isEqualTo(BigDecimal.ZERO);
    // ...but flagged, so the dashboard cannot mistake the stall for a flat book (#934).
    assertThat(body.get("open_positions_degraded")).isEqualTo(true);
    // Equity sub-read was fast -> unaffected.
    var equity = (List<Map<String, Object>>) body.get("account_equity");
    assertThat(equity).hasSize(1);
    assertThat(equity.get(0)).containsEntry("equity", new BigDecimal("100"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void positionsReadThatThrowsIsFlaggedDegradedNotShownAsAnEmptyBook() {
    // PositionsReader's whole-read deadline (#933) throws rather than returning a partial book;
    // that throw must surface as the degraded flag, not vanish into [].
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenThrow(new IllegalStateException("open-positions read exceeded 15s tenant=acme"));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));

    Map<String, Object> body = service.portfolio("acme");

    assertThat(body.get("open_positions_degraded")).isEqualTo(true);
    assertThat((List<Map<String, Object>>) body.get("open_positions")).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void brokerLotsNoWorkflowManages_areListedUnmanaged() {
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1",
                    "s1",
                    "AMZN  261012C00265000",
                    1,
                    new BigDecimal("2.00"),
                    new BigDecimal("200.00"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-live");
    when(accountEquity.snapshotFor("acme", "alpaca-live"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-live", "acme", "s1"))
        .thenReturn(
            Map.of(
                "AMZN261012C00265000",
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("2.10"), new BigDecimal("10"), new BigDecimal("5"), 1L),
                "NVDA261016C00225000",
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("1.40"), new BigDecimal("-250"), new BigDecimal("-90"), 10L)));

    List<Map<String, Object>> unmanaged =
        (List<Map<String, Object>>) service.portfolio("acme").get("unmanaged_positions");

    assertThat(unmanaged).hasSize(1);
    assertThat(unmanaged.get(0))
        .containsEntry("occ", "NVDA261016C00225000")
        .containsEntry("qty", 10L)
        .containsEntry("current_price", new BigDecimal("1.40"))
        .containsEntry("unrealized_pl", new BigDecimal("-250"));
  }

  @Test
  void unmanagedIsUnknown_notEveryLot_whenTheManagedBookIsDegraded() {
    // A failed positions read would otherwise show every broker lot as unmanaged — an invitation
    // to Adopt positions that already have owners.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenThrow(new IllegalStateException("down"));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-live");
    when(accountEquity.snapshotFor("acme", "alpaca-live"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-live", "acme", "s1"))
        .thenReturn(
            Map.of(
                "NVDA261016C00225000",
                new BrokerPositionsClient.PositionMarks(null, null, null, 10L)));

    Map<String, Object> body = service.portfolio("acme");

    assertThat(body).containsEntry("unmanaged_positions", null);
  }

  @Test
  void unmanaged_skipsLotsWithoutAPositiveQty() {
    assertThat(
            PortfolioService.unmanaged(
                Map.of(
                    "A261016C00001000",
                    new BrokerPositionsClient.PositionMarks(null, null, null, null),
                    "B261016C00001000",
                    new BrokerPositionsClient.PositionMarks(null, null, null, 0L)),
                List.of()))
        .isEmpty();
  }

  @Test
  void aGenuinelyEmptyBookIsNotFlaggedDegraded() {
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));

    Map<String, Object> body = service.portfolio("acme");

    assertThat(body.get("open_positions_degraded")).isEqualTo(false);
    assertThat(body.get("open_positions_count")).isEqualTo(0);
  }

  @Test
  @SuppressWarnings("unchecked")
  void equitySnapshotTimeoutDegradesToNullEquityNotWholePageFailure() throws Exception {
    // A stalled AccountSnapshotWorkflow must degrade to null equity for that broker only — the row
    // is still present and the positions section is unaffected.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1", "s1", "SYM1", 1, new BigDecimal("2.00"), new BigDecimal("200.00"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenAnswer(
            inv -> {
              Thread.sleep(3000);
              return new AccountEquityClient.BrokerAccount(new BigDecimal("999"), null);
            });

    PortfolioService fast = newService(false, 1);
    Map<String, Object> body = fast.portfolio("acme");

    var equity = (List<Map<String, Object>>) body.get("account_equity");
    assertThat(equity).hasSize(1);
    assertThat(equity.get(0)).containsEntry("broker_target", "alpaca-paper");
    assertThat(equity.get(0)).containsEntry("equity", null);
    // Positions sub-read was fast -> unaffected.
    assertThat(body.get("open_positions_count")).isEqualTo(1);
  }

  @Test
  void realizedScanTimeoutDegradesBothTodayAndAllTimeToNull() throws Exception {
    // The realized calc is now a SINGLE full-history scan per strategy that yields today AND
    // all-time. A stalled scan degrades that ONE contribution to null, so BOTH aggregates publish
    // as NULL (each tile renders "—", unavailable) — NOT BigDecimal.ZERO, which would show a
    // misleading $0.00 and silently under-count.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenAnswer(
            inv -> {
              Thread.sleep(3000);
              return rp("777.00", "999.00");
            });
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("100"), null));

    PortfolioService fast = newService(false, 1);
    Map<String, Object> body = fast.portfolio("acme");

    // A single degraded strategy null-seeds BOTH aggregates (renders "—"), not a misleading 0.
    assertThat(body).containsEntry("realized_pnl_today", null);
    assertThat(body).containsEntry("realized_pnl_all_time", null);
  }

  @Test
  void crossDayTodayFigureIsFifoLoss_notPhantomProceeds() {
    // prod_real 2026-07-22: a prior-day AAPL call sold today at a loss. The fixed day-scoped calc
    // returns the FIFO loss (-121), NOT the raw-proceeds phantom (+2068). This test locks that the
    // (now concurrent) daily path publishes whatever the calc returns — the FIFO correctness itself
    // is covered in RealizedPnlCalculatorUnitTest / IT.
    when(strategyResolver.strategyIdsForTenant("prod_real")).thenReturn(List.of("copytrade-v1"));
    when(positionsReader.openPositions("prod_real")).thenReturn(List.of());
    when(realizedPnl.computeRealized(eq("prod_real"), eq("copytrade-v1"), any(LocalDate.class)))
        .thenReturn(rp("-121.00", "-121.00")); // today = FIFO loss, not the +2068 phantom
    when(strategyRegistry.brokerTarget("prod_real", "copytrade-v1")).thenReturn("alpaca-live");
    when(accountEquity.snapshotFor("prod_real", "alpaca-live"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("50000.00"), null));

    Map<String, Object> body = service.portfolio("prod_real");

    assertThat(body.get("realized_pnl_today")).isEqualTo(new BigDecimal("-121.00"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void joinsLiveMarksByNormalizedCompactOcc_padInsensitively() {
    // The tracked position carries the PADDED canonical OCC; the broker marks are keyed COMPACT.
    // The join must normalize both to compact so a padded-vs-compact form still matches.
    String paddedOcc = "SPY   260519C00737000";
    String compactOcc = "SPY260519C00737000";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1", "s1", paddedOcc, 5, new BigDecimal("0.84"), new BigDecimal("420.00"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                compactOcc,
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("1.20"),
                    new BigDecimal("180.00"),
                    new BigDecimal("-15.00"),
                    5L)));

    Map<String, Object> body = service.portfolio("acme");

    var positions = (List<Map<String, Object>>) body.get("open_positions");
    assertThat(positions).hasSize(1);
    Map<String, Object> pos = positions.get(0);
    // Existing fields preserved.
    assertThat(pos).containsEntry("contract_symbol", paddedOcc);
    assertThat(pos).containsEntry("remaining_qty", 5L);
    assertThat(pos).containsEntry("entry_premium", new BigDecimal("0.84"));
    // Live marks joined: current price + today's + total unrealized P&L (today is signed negative).
    assertThat((BigDecimal) pos.get("current_price")).isEqualByComparingTo("1.20");
    assertThat((BigDecimal) pos.get("unrealized_pl")).isEqualByComparingTo("180.00");
    assertThat((BigDecimal) pos.get("unrealized_intraday_pl")).isEqualByComparingTo("-15.00");
    // Per-contract intraday base: 1.20 - (-15.00) / (5 x 100) = 1.23.
    assertThat((BigDecimal) pos.get("lastday_price")).isEqualByComparingTo("1.23");
  }

  @Test
  @SuppressWarnings("unchecked")
  void siblingRowsSharingOneOcc_getPerRowPnl_notTheCombinedBrokerFigure() {
    // #832, the live incident verbatim: manual 5-lot @2.78 and healed 21-lot @2.805 share one
    // broker position (qty 26, mark 2.33, total -1194.00, intraday -1274.00 off lastday 2.82).
    // Pre-fix BOTH rows displayed the combined -1194/-1274. Correct per-row: totals from each
    // row's OWN basis (-225.00 and -997.50 — proration would mis-state both, bases differ);
    // today prorated by qty (EXACT for intraday: (current-lastday) is per-contract identical):
    // -1274 x 5/26 = -245.00 and x 21/26 = -1029.00.
    String paddedOcc = "SMCI  261120C00050000";
    String compactOcc = "SMCI261120C00050000";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf-manual",
                    "s1",
                    paddedOcc,
                    5,
                    new BigDecimal("2.78"),
                    new BigDecimal("1390.00")),
                new OpenPosition(
                    "wf-copytrade",
                    "s1",
                    paddedOcc,
                    21,
                    new BigDecimal("2.805"),
                    new BigDecimal("5890.50"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                compactOcc,
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("2.33"),
                    new BigDecimal("-1194.00"),
                    new BigDecimal("-1274.00"),
                    26L)));

    Map<String, Object> body = service.portfolio("acme");

    var positions = (List<Map<String, Object>>) body.get("open_positions");
    assertThat(positions).hasSize(2);
    Map<String, Object> manual =
        positions.stream().filter(x -> "wf-manual".equals(x.get("workflow_id"))).findFirst().get();
    Map<String, Object> healed =
        positions.stream()
            .filter(x -> "wf-copytrade".equals(x.get("workflow_id")))
            .findFirst()
            .get();
    assertThat((BigDecimal) manual.get("unrealized_pl")).isEqualByComparingTo("-225.00");
    assertThat((BigDecimal) healed.get("unrealized_pl")).isEqualByComparingTo("-997.50");
    assertThat((BigDecimal) manual.get("unrealized_intraday_pl")).isEqualByComparingTo("-245.00");
    assertThat((BigDecimal) healed.get("unrealized_intraday_pl")).isEqualByComparingTo("-1029.00");
    // Shared per-unit mark stays shared.
    assertThat((BigDecimal) manual.get("current_price")).isEqualByComparingTo("2.33");
    assertThat((BigDecimal) healed.get("current_price")).isEqualByComparingTo("2.33");
    // The intraday base is per-contract and identical on both siblings: derived from the BROKER
    // figures (2.33 - (-1274.00) / (26 x 100) = 2.82, the incident's real lastday), never prorated.
    assertThat((BigDecimal) manual.get("lastday_price")).isEqualByComparingTo("2.82");
    assertThat((BigDecimal) healed.get("lastday_price")).isEqualByComparingTo("2.82");
  }

  @Test
  @SuppressWarnings("unchecked")
  void perRowPnl_nullSafety_missingEntryOrQty_omitsOnlyTheUncomputableField() {
    // entry_premium null -> no total; brokerQty null -> no today; row still renders with mark.
    String paddedOcc = "SMCI  261120C00050000";
    String compactOcc = "SMCI261120C00050000";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(new OpenPosition("wf1", "s1", paddedOcc, 5, null, new BigDecimal("0"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                compactOcc,
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("2.33"),
                    new BigDecimal("-1194.00"),
                    new BigDecimal("-1274.00"),
                    null)));

    Map<String, Object> body = service.portfolio("acme");

    Map<String, Object> pos = ((List<Map<String, Object>>) body.get("open_positions")).get(0);
    assertThat((BigDecimal) pos.get("current_price")).isEqualByComparingTo("2.33");
    assertThat(pos).doesNotContainKey("unrealized_pl");
    assertThat(pos).doesNotContainKey("unrealized_intraday_pl");
    assertThat(pos).doesNotContainKey("lastday_price");
  }

  @Test
  @SuppressWarnings("unchecked")
  void lastdayPrice_omittedWhenMarkOrIntradayMissing() {
    String paddedOcc = "SMCI  261120C00050000";
    String compactOcc = "SMCI261120C00050000";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1", "s1", paddedOcc, 5, new BigDecimal("2.78"), new BigDecimal("1390"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                compactOcc,
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("2.33"), new BigDecimal("-225.00"), null, 5L)));

    Map<String, Object> pos =
        ((List<Map<String, Object>>) service.portfolio("acme").get("open_positions")).get(0);
    assertThat(pos).doesNotContainKey("lastday_price");

    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                compactOcc,
                new BrokerPositionsClient.PositionMarks(
                    null, null, new BigDecimal("-245.00"), 5L)));
    pos = ((List<Map<String, Object>>) service.portfolio("acme").get("open_positions")).get(0);
    assertThat(pos).doesNotContainKey("lastday_price");
  }

  @Test
  @SuppressWarnings("unchecked")
  void perRowPnl_brokerQtyZero_omitsTodayWithoutArithmeticException() {
    // Review F3: the divide guard is load-bearing — positionItem runs in a bare loop with no
    // try/catch, so an ArithmeticException here would 500 the whole portfolio payload for the
    // tenant. brokerQty=0 is contract-forbidden (minimum 1) but only by convention.
    String paddedOcc = "SMCI  261120C00050000";
    String compactOcc = "SMCI261120C00050000";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1", "s1", paddedOcc, 5, new BigDecimal("2.78"), new BigDecimal("1390"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                compactOcc,
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("2.33"),
                    new BigDecimal("-1194.00"),
                    new BigDecimal("-1274.00"),
                    0L)));

    Map<String, Object> body = service.portfolio("acme");

    Map<String, Object> pos = ((List<Map<String, Object>>) body.get("open_positions")).get(0);
    // Total still computes (own basis); TODAY is omitted — never an ArithmeticException.
    assertThat((BigDecimal) pos.get("unrealized_pl")).isEqualByComparingTo("-225.00");
    assertThat(pos).doesNotContainKey("unrealized_intraday_pl");
    assertThat(pos).doesNotContainKey("lastday_price");
  }

  @Test
  @SuppressWarnings("unchecked")
  void positionWithoutMatchingBrokerMark_staysCleanNoMarkFields() {
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1",
                    "s1",
                    "AAPL260116C00200000",
                    1,
                    new BigDecimal("2.00"),
                    new BigDecimal("200.00"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    // Broker holds a DIFFERENT contract — no mark for this position's OCC.
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                "NVDA260516C00140000",
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("3.00"), new BigDecimal("90.00"), new BigDecimal("10.00"), 3L)));

    Map<String, Object> body = service.portfolio("acme");

    var positions = (List<Map<String, Object>>) body.get("open_positions");
    assertThat(positions).hasSize(1);
    Map<String, Object> pos = positions.get(0);
    // No mark for this OCC -> the row renders with only its base fields, no mark keys.
    assertThat(pos).doesNotContainKey("current_price");
    assertThat(pos).doesNotContainKey("unrealized_pl");
    assertThat(pos).doesNotContainKey("unrealized_intraday_pl");
    assertThat(pos).doesNotContainKey("lastday_price");
    assertThat(pos).containsEntry("contract_symbol", "AAPL260116C00200000");
  }

  @Test
  @SuppressWarnings("unchecked")
  void armedPositionPublishesItsTrailingStopSoTheRowCanShowIt() {
    // /live's per-position stop badge reads these three keys. Without them an armed position
    // rendered identically to an unprotected one after a refresh.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1",
                    "s1",
                    "DRAM  270319C00100000",
                    2,
                    new BigDecimal("3.28"),
                    new BigDecimal("656.00"),
                    true,
                    new BigDecimal("0.35"),
                    new BigDecimal("2.63"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1")).thenReturn(Map.of());

    Map<String, Object> body = service.portfolio("acme");

    var positions = (List<Map<String, Object>>) body.get("open_positions");
    Map<String, Object> pos = positions.get(0);
    assertThat(pos).containsEntry("trailing_armed", true);
    assertThat((BigDecimal) pos.get("trail_giveback_pct")).isEqualByComparingTo("0.35");
    // Peak-anchored and published verbatim — NOT re-derivable from any other key on this row.
    assertThat((BigDecimal) pos.get("trail_stop_price")).isEqualByComparingTo("2.63");
  }

  @Test
  @SuppressWarnings("unchecked")
  void unarmedPositionStatesItIsUnarmedAndOmitsTheTrailNumbers() {
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1",
                    "s1",
                    "AAPL260116C00200000",
                    1,
                    new BigDecimal("2.00"),
                    new BigDecimal("200.00"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1")).thenReturn(Map.of());

    Map<String, Object> body = service.portfolio("acme");

    var positions = (List<Map<String, Object>>) body.get("open_positions");
    Map<String, Object> pos = positions.get(0);
    // Stated explicitly rather than by omission: a missing key and "not protected" must not be the
    // same signal on a row about a live position.
    assertThat(pos).containsEntry("trailing_armed", false);
    assertThat(pos).doesNotContainKey("trail_giveback_pct");
    assertThat(pos).doesNotContainKey("trail_stop_price");
    assertThat(pos).doesNotContainKey("target_pct");
    assertThat(pos).doesNotContainKey("target_price");
  }

  @Test
  @SuppressWarnings("unchecked")
  void positionWithAnOperatorTargetPublishesItSoTheRowCanShowTheBadge() {
    // /live's Target badge reads these two keys; without them a set target would look unset after
    // every refresh and invite a second, different one.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                new OpenPosition(
                    "wf1",
                    "s1",
                    "AAPL260116C00200000",
                    1,
                    new BigDecimal("2.00"),
                    new BigDecimal("200.00"),
                    false,
                    null,
                    null,
                    0L,
                    null,
                    new BigDecimal("0.5"),
                    new BigDecimal("3.00"))));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1")).thenReturn(Map.of());

    Map<String, Object> body = service.portfolio("acme");

    var positions = (List<Map<String, Object>>) body.get("open_positions");
    Map<String, Object> pos = positions.get(0);
    assertThat(pos).containsEntry("trailing_armed", false);
    assertThat((BigDecimal) pos.get("target_pct")).isEqualByComparingTo("0.5");
    assertThat((BigDecimal) pos.get("target_price")).isEqualByComparingTo("3.00");
  }

  @Test
  @SuppressWarnings("unchecked")
  void attachesEntrySpotPerWorkflowAndQuotesEachUnderlyingOnce() {
    // The live shape this has to get right: TWO positions on the SAME contract (a manual entry
    // beside a copied one, both open on prod_real today) with DIFFERENT entry spots. Keying the
    // entry spot by contract would put one row's number on both; the key is the workflow id.
    String wfManual = "t-acme/s-s1/pos/SMCI  261120C00050000/manual:abc";
    String wfCopied = "t-acme/s-s1/pos/SMCI  261120C00050000/chat-messages-1:0";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                openPos(wfManual, "SMCI  261120C00050000", 5),
                openPos(wfCopied, "SMCI  261120C00050000", 21)));
    when(entrySpotReader.entrySpotByWorkflowId(eq("acme"), any()))
        .thenReturn(Map.of(wfManual, new BigDecimal("38.30"), wfCopied, new BigDecimal("38.305")));
    when(equityQuotes.equityPrice("SMCI")).thenReturn(new BigDecimal("41.12"));

    Map<String, Object> body = service.portfolio("acme");
    List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("open_positions");

    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).get("underlying_spot_entry")).isEqualTo(new BigDecimal("38.30"));
    assertThat(rows.get(1).get("underlying_spot_entry")).isEqualTo(new BigDecimal("38.305"));
    assertThat(rows)
        .allSatisfy(r -> assertThat(r.get("underlying_price")).isEqualTo(new BigDecimal("41.12")));
    // ONE quote for the shared ticker, not one per row: Holdings renders on every /live load and
    // sibling positions on one underlying are the common case, not the exception.
    verify(equityQuotes, times(1)).equityPrice("SMCI");
  }

  @Test
  @SuppressWarnings("unchecked")
  void missingEntrySpotOrQuoteLeavesTheCellsNullWithoutLosingTheRow() {
    // Positions entered before the recorder existed have no trade_context row, and the equity hop
    // can fail. Either way the holding itself must still render.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                openPos("t-acme/s-s1/pos/AMD  261120C00160000/sig1", "AMD   261120C00160000", 3)));
    when(entrySpotReader.entrySpotByWorkflowId(any(), any())).thenReturn(Map.of());
    when(equityQuotes.equityPrice(any())).thenReturn(null);

    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) service.portfolio("acme").get("open_positions");

    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).containsKey("underlying_spot_entry");
    assertThat(rows.get(0).get("underlying_spot_entry")).isNull();
    assertThat(rows.get(0).get("underlying_price")).isNull();
    assertThat(rows.get(0).get("contract_symbol")).isEqualTo("AMD   261120C00160000");
  }

  @Test
  @SuppressWarnings("unchecked")
  void aFailedQuoteIsNotRetriedForEverySiblingRow() {
    // computeIfAbsent does NOT store a null, so the first shape of this code re-hit market-data for
    // every sibling row precisely when the hop was already failing — and warned each time. The
    // per-ticker guarantee has to hold on the FAILURE path, which is the one that costs latency.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                openPos("t-acme/s-s1/pos/SMCI  261120C00050000/a", "SMCI  261120C00050000", 5),
                openPos("t-acme/s-s1/pos/SMCI  261120C00050000/b", "SMCI  261120C00050000", 21),
                openPos("t-acme/s-s1/pos/SMCI  261120C00050000/c", "SMCI  261120C00050000", 2)));
    when(equityQuotes.equityPrice("SMCI")).thenReturn(null);

    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) service.portfolio("acme").get("open_positions");

    assertThat(rows).hasSize(3);
    assertThat(rows).allSatisfy(r -> assertThat(r.get("underlying_price")).isNull());
    verify(equityQuotes, times(1)).equityPrice("SMCI");
  }

  @Test
  @SuppressWarnings("unchecked")
  void attachesOriginallyEnteredQtyPerWorkflow() {
    // The live shape: a position entered at 2 that GREW to 21 (#738 entry growth) sitting beside a
    // manual 5-lot on the same contract. Keyed by workflow id, like the entry spot — the contract
    // cannot disambiguate them.
    String wfGrown = "t-acme/s-s1/pos/SMCI  261120C00050000/chat-1:0";
    String wfManual = "t-acme/s-s1/pos/SMCI  261120C00050000/manual:abc";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                openPos(wfGrown, "SMCI  261120C00050000", 21),
                openPos(wfManual, "SMCI  261120C00050000", 5)));
    when(lifecycleReader.lifecycleByWorkflowId(eq("acme"), any()))
        .thenReturn(Map.of(wfGrown, lc(21, 0, "0"), wfManual, lc(5, 0, "0")));

    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) service.portfolio("acme").get("open_positions");

    assertThat(rows.get(0).get("entry_qty")).isEqualTo(21L);
    assertThat(rows.get(1).get("entry_qty")).isEqualTo(5L);
  }

  @Test
  @SuppressWarnings("unchecked")
  void missingEntryQtyLeavesTheFieldNullWithoutLosingTheRow() {
    // No audit rows (pre-retention, or a lost entry): the row still renders, showing remaining
    // only.
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(
            List.of(
                openPos("t-acme/s-s1/pos/AMD   261120C00160000/sig1", "AMD   261120C00160000", 3)));
    when(lifecycleReader.lifecycleByWorkflowId(any(), any())).thenReturn(Map.of());

    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) service.portfolio("acme").get("open_positions");

    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).containsKey("entry_qty");
    assertThat(rows.get(0).get("entry_qty")).isNull();
    assertThat(rows.get(0).get("remaining_qty")).isEqualTo(3L);
  }

  @Test
  @SuppressWarnings("unchecked")
  void realizedPlCoversWhatWasAlreadySoldOnTheSameEntryBasis() {
    // The live GOOGL shape: entered 10 at 2.76, sold 8 for 36.14 per-share total. unrealized_pl
    // covers only the 2 still held, so without this the row reports a fraction of what the
    // position made — $168 against $1,406 banked.
    String wf = "t-acme/s-s1/pos/GOOGL 261016C00360000/sig1";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(List.of(openPosWithEntry(wf, "GOOGL 261016C00360000", 2, "2.76")));
    when(lifecycleReader.lifecycleByWorkflowId(eq("acme"), any()))
        .thenReturn(Map.of(wf, lc(10, 8, "36.14")));

    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) service.portfolio("acme").get("open_positions");

    // (36.14 − 2.76 × 8) × 100 = 1406.00 — the figure the live audit trail produces.
    assertThat((BigDecimal) rows.get(0).get("realized_pl")).isEqualByComparingTo("1406.00");
    assertThat(rows.get(0).get("entry_qty")).isEqualTo(10L);
  }

  @Test
  @SuppressWarnings("unchecked")
  void nothingSoldMeansNoRealizedFigureRatherThanZero() {
    // An untouched position must not claim a realized P&L of $0 — it has realized nothing, and a
    // zero would read as "sold at break-even".
    String wf = "t-acme/s-s1/pos/SMCI  261120C00050000/sig1";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(List.of(openPosWithEntry(wf, "SMCI  261120C00050000", 5, "2.78")));
    when(lifecycleReader.lifecycleByWorkflowId(eq("acme"), any()))
        .thenReturn(Map.of(wf, lc(5, 0, "0")));

    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) service.portfolio("acme").get("open_positions");

    assertThat(rows.get(0)).containsKey("realized_pl");
    assertThat(rows.get(0).get("realized_pl")).isNull();
  }

  /**
   * Live 2026-12-10: 27 contracts bought today at 2.81, marked 1.57, after a 5.55 prior close. The
   * broker's intraday figure is measured from that close (-10,746) although the contract was not
   * held then; the row's "today" must be its since-entry loss and its base the entry premium.
   */
  @Test
  @SuppressWarnings("unchecked")
  void positionOpenedToday_measuresTodayFromItsEntry_notThePriorClose() {
    Map<String, Object> pos = aaplRowEnteredAt(OffsetDateTime.now());

    assertThat((BigDecimal) pos.get("unrealized_pl")).isEqualByComparingTo("-3348.00");
    assertThat((BigDecimal) pos.get("unrealized_intraday_pl")).isEqualByComparingTo("-3348.00");
    assertThat((BigDecimal) pos.get("lastday_price")).isEqualByComparingTo("2.81");
  }

  @Test
  @SuppressWarnings("unchecked")
  void positionOpenedOnAnEarlierDay_keepsTheBrokersPriorCloseBase() {
    Map<String, Object> pos = aaplRowEnteredAt(OffsetDateTime.now().minusDays(3));

    assertThat((BigDecimal) pos.get("unrealized_intraday_pl")).isEqualByComparingTo("-10746.00");
    assertThat((BigDecimal) pos.get("lastday_price")).isEqualByComparingTo("5.55");
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> aaplRowEnteredAt(OffsetDateTime enteredAt) {
    String wf = "t-acme/s-s1/pos/AAPL  261218C00352500/sig-aapl:0";
    when(strategyResolver.strategyIdsForTenant("acme")).thenReturn(List.of("s1"));
    when(positionsReader.openPositions("acme"))
        .thenReturn(List.of(openPosWithEntry(wf, "AAPL  261218C00352500", 27, "2.81")));
    when(realizedPnl.computeRealized(eq("acme"), any(), any(LocalDate.class)))
        .thenReturn(rp("0", "0"));
    when(strategyRegistry.brokerTarget("acme", "s1")).thenReturn("alpaca-paper");
    when(accountEquity.snapshotFor("acme", "alpaca-paper"))
        .thenReturn(new AccountEquityClient.BrokerAccount(new BigDecimal("10000"), null));
    when(brokerPositions.marksFor("alpaca-paper", "acme", "s1"))
        .thenReturn(
            Map.of(
                "AAPL261218C00352500",
                new BrokerPositionsClient.PositionMarks(
                    new BigDecimal("1.57"),
                    new BigDecimal("-3348.00"),
                    new BigDecimal("-10746.00"),
                    27L)));
    when(lifecycleReader.lifecycleByWorkflowId(eq("acme"), any()))
        .thenReturn(
            Map.of(wf, new PositionLifecycleReader.Lifecycle(27, 0, BigDecimal.ZERO, enteredAt)));
    return ((List<Map<String, Object>>) service.portfolio("acme").get("open_positions")).get(0);
  }

  private static PositionLifecycleReader.Lifecycle lc(long entered, long exited, String proceeds) {
    return new PositionLifecycleReader.Lifecycle(entered, exited, new BigDecimal(proceeds));
  }

  private static OpenPosition openPosWithEntry(
      String workflowId, String occ, long qty, String entryPremium) {
    return new OpenPosition(
        workflowId,
        "s1",
        occ,
        qty,
        new BigDecimal(entryPremium),
        new BigDecimal("100.00"),
        false,
        null,
        null,
        0L,
        null);
  }

  private static OpenPosition openPos(String workflowId, String occ, long qty) {
    return new OpenPosition(
        workflowId,
        "s1",
        occ,
        qty,
        new BigDecimal("2.78"),
        new BigDecimal("1390.00"),
        false,
        null,
        null,
        0L,
        null);
  }
}

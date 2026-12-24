package com.ohmytradeagent.tdbff.bounce;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.tdbff.bounce.BounceReader.BounceRow;
import com.ohmytradeagent.tdbff.bounce.BounceReader.StrategyResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure derivation tests for {@link BounceReader}: given literal audit rows, asserts the derived
 * response. The pattern follows {@link
 * com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomesTest}.
 *
 * <p>All test dates are December 2026 (UTC-5 for America/New_York in winter).
 */
class BounceReaderTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final ZoneId ET = ZoneId.of("America/New_York");
  private static final String TENANT = "staging_paper";
  private static final String STRATEGY = "closing-bell-bounce-v1";
  private static final String BASE = "t-staging_paper/s-closing-bell-bounce-v1";
  private static final String SESSION_PREFIX = BASE + "/bounce-session/";

  // Workflow IDs used in tests
  private static final String SESSION_23 = SESSION_PREFIX + "2026-12-23";
  private static final String SESSION_24 = SESSION_PREFIX + "2026-12-24";
  private static final String SPY_OCC = "SPY   261231C00580000";
  private static final String QQQ_OCC = "QQQ   261231C00510000";
  private static final String SPY_POS = BASE + "/pos/" + SPY_OCC + "/bounce/2026-12-23/SPY";

  private static Instant et(LocalDate date, String time) {
    return date.atTime(LocalTime.parse(time)).atZone(ET).toInstant();
  }

  private static BounceRow row(
      LocalDate date, String time, String kind, String workflowId, String subjectJson) {
    try {
      JsonNode s = JSON.readTree(subjectJson);
      return new BounceRow(et(date, time), kind, workflowId, s);
    } catch (Exception e) {
      throw new IllegalArgumentException(subjectJson, e);
    }
  }

  private static final LocalDate DEC_23 = LocalDate.of(2026, 12, 23);
  private static final LocalDate DEC_24 = LocalDate.of(2026, 12, 24);

  // -----------------------------------------------------------------------
  // Record-only day: BounceDecision + BounceQuote (entry + next_open), no orders
  // -----------------------------------------------------------------------

  @Test
  void recordOnlyDay_quotePctDerived() {
    // et_date=2026-12-23 decision for SPY, entry BounceQuote bid=1.10 ask=1.20,
    // next_open BounceQuote bid=1.35, so quote_pct = (1.35 - 1.20) / 1.20 = 0.1250
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"prev_close\":578.0,\"change_pct\":0.17,\"ema10\":580.0,"
                    + "\"vix_close\":15.0,\"size_multiplier\":1.0,\"size_reason\":\"full\","
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(
                DEC_24,
                "09:45:00",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"next_open\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.35,\"ask\":1.40,\"reason\":null}"));

    // TODAY is 2026-12-24 → 2026-12-23 is history
    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);

    assertThat(result.status()).isEqualTo("ok");
    assertThat(result.strategies()).hasSize(1);
    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.strategyId()).isEqualTo(STRATEGY);
    assertThat(entry.etDate()).isEqualTo(DEC_24.toString());

    // No decisions for today (DEC_24) → funds empty
    assertThat(entry.funds()).isEmpty();
    assertThat(entry.open()).isEmpty();

    // History has one row for 2026-12-23/SPY
    assertThat(entry.history()).hasSize(1);
    BounceReader.HistoryRow h = entry.history().get(0);
    assertThat(h.etDate()).isEqualTo("2026-12-23");
    assertThat(h.symbol()).isEqualTo("SPY");
    assertThat(h.occ()).isEqualTo(SPY_OCC);
    assertThat(h.askEntry()).isEqualByComparingTo("1.20");
    assertThat(h.bidNextOpen()).isEqualByComparingTo("1.35");
    // quote_pct = (1.35 - 1.20) / 1.20 = 0.1250
    assertThat(h.quotePct()).isEqualByComparingTo("0.1250");
    assertThat(h.fillPrice()).isNull();
    assertThat(h.sellPrice()).isNull();
    assertThat(h.fillPct()).isNull();
    assertThat(h.state()).isEqualTo("untraded");
  }

  // -----------------------------------------------------------------------
  // Today's decision (recording_only entry state)
  // -----------------------------------------------------------------------

  @Test
  void todayDecision_recordingOnly() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"prev_close\":579.0,\"change_pct\":0.35,\"ema10\":580.0,"
                    + "\"vix_close\":14.5,\"size_multiplier\":1.0,\"size_reason\":\"full\","
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.15,\"ask\":1.25,\"reason\":null}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);

    assertThat(result.status()).isEqualTo("ok");
    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.etDate()).isEqualTo("2026-12-24");
    assertThat(entry.sessionSkipReason()).isNull();

    assertThat(entry.funds()).hasSize(1);
    BounceReader.FundRow fund = entry.funds().get(0);
    assertThat(fund.symbol()).isEqualTo("SPY");
    assertThat(fund.decision()).isEqualTo("C");
    assertThat(fund.reason()).isNull();
    assertThat(fund.price()).isEqualByComparingTo("581.0");
    assertThat(fund.prevClose()).isEqualByComparingTo("579.0");
    assertThat(fund.changePct()).isEqualByComparingTo("0.35");
    assertThat(fund.ema10()).isEqualByComparingTo("580.0");
    assertThat(fund.vixClose()).isEqualByComparingTo("14.5");
    assertThat(fund.sizeMultiplier()).isEqualByComparingTo("1.0");
    assertThat(fund.sizeReason()).isEqualTo("full");
    assertThat(fund.occ()).isEqualTo(SPY_OCC);
    assertThat(fund.bid()).isEqualByComparingTo("1.15");
    assertThat(fund.ask()).isEqualByComparingTo("1.25");
    assertThat(fund.expiry()).isEqualTo("2026-12-31");

    assertThat(fund.entry().state()).isEqualTo("recording_only");
    assertThat(fund.entry().reason()).isNull();
    assertThat(fund.entry().qty()).isNull();
    assertThat(fund.entry().limitPrice()).isNull();
    assertThat(fund.entry().fillPrice()).isNull();
    assertThat(fund.entry().scheduledExitAt()).isNull();

    assertThat(entry.history()).isEmpty();
  }

  // -----------------------------------------------------------------------
  // Session skip day
  // -----------------------------------------------------------------------

  // A session skip alone (no BounceDecision anywhere) means no recorded decisions → the section
  // is hidden. The plan says: "A tenant with no BounceDecision rows → strategies: []".
  @Test
  void sessionSkipWithNoDecisions_strategiesEmpty() {
    List<BounceRow> rows =
        List.of(row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);

    assertThat(result.status()).isEqualTo("ok");
    // No BounceDecision rows → section is hidden.
    assertThat(result.strategies()).isEmpty();
  }

  // When a session skip happens on a day that is within a strategy that has prior decisions,
  // the section shows with sessionSkipReason set and funds empty (no decisions for today).
  @Test
  void sessionSkipWithPriorDecisions_skipReasonSet() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);

    assertThat(result.status()).isEqualTo("ok");
    assertThat(result.strategies()).hasSize(1);
    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.sessionSkipReason()).isEqualTo("fomc");
    assertThat(entry.funds()).isEmpty();
    assertThat(entry.history()).hasSize(1);
  }

  // -----------------------------------------------------------------------
  // Entry states from Phase 3 kinds
  // -----------------------------------------------------------------------

  @Test
  void entrySkipped_stateIsSkipped() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(
                DEC_24,
                "15:55:02",
                "BounceEntrySkipped",
                SESSION_24 + "-spy",
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\","
                    + "\"reason\":\"already_held\",\"reason_code\":null}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.entry().state()).isEqualTo("skipped");
    assertThat(fund.entry().reason()).isEqualTo("already_held");
  }

  @Test
  void orderSubmitted_stateIsOrdered() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(
                DEC_24,
                "15:55:03",
                "OrderSubmitted",
                SESSION_24 + "-spy",
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\","
                    + "\"option_symbol\":\""
                    + SPY_OCC
                    + "\",\"qty\":66,\"limit_price\":1.20}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.entry().state()).isEqualTo("ordered");
  }

  @Test
  void entryFilled_stateIsFilledWithPrice() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(
                DEC_24,
                "15:55:05",
                "EntryFilled",
                SESSION_24 + "-spy",
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\","
                    + "\"option_symbol\":\""
                    + SPY_OCC
                    + "\",\"filled_qty\":66,\"avg_fill_price\":1.21,"
                    + "\"limit_price\":1.20,\"scheduled_exit_at\":\"2026-12-29T14:45:00Z\","
                    + "\"position_workflow_id\":\""
                    + SPY_POS
                    + "\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.entry().state()).isEqualTo("filled");
    assertThat(fund.entry().qty()).isEqualTo(66L);
    assertThat(fund.entry().fillPrice()).isEqualByComparingTo("1.21");
    assertThat(fund.entry().limitPrice()).isEqualByComparingTo("1.20");
    assertThat(fund.entry().scheduledExitAt()).isEqualTo("2026-12-29T14:45:00Z");
  }

  @Test
  void entryUnfilled_stateIsUnfilled() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(
                DEC_24,
                "15:59:00",
                "BounceEntryUnfilled",
                SESSION_24 + "-spy",
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\"," + "\"reason\":\"deadline\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.entry().state()).isEqualTo("unfilled");
  }

  // -----------------------------------------------------------------------
  // Row cap → status unknown
  // -----------------------------------------------------------------------

  @Test
  void rowCap_returnsUnknown() {
    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, null, DEC_24);
    assertThat(result.status()).isEqualTo("unknown");
    assertThat(result.strategies()).isEmpty();
  }

  // -----------------------------------------------------------------------
  // Open lot: EntryFilled provides scheduled_exit_at
  // -----------------------------------------------------------------------

  @Test
  void openLot_scheduledExitAtFromEntryFilled() {
    // Session on DEC_23, EntryFilled, plus an open position passed in separately
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(
                DEC_23,
                "15:55:05",
                "EntryFilled",
                SESSION_23 + "-spy",
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\","
                    + "\"option_symbol\":\""
                    + SPY_OCC
                    + "\",\"filled_qty\":66,\"avg_fill_price\":1.21,"
                    + "\"limit_price\":1.20,\"scheduled_exit_at\":\"2026-12-24T14:45:00Z\","
                    + "\"position_workflow_id\":\""
                    + SPY_POS
                    + "\"}"));

    // Open position for the bounce lot
    com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition openPos =
        new com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition(
            SPY_POS, STRATEGY, SPY_OCC, 66L, new BigDecimal("1.21"), new BigDecimal("12826.00"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24, List.of(openPos));

    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.open()).hasSize(1);
    BounceReader.OpenLot lot = entry.open().get(0);
    assertThat(lot.workflowId()).isEqualTo(SPY_POS);
    assertThat(lot.contractSymbol()).isEqualTo(SPY_OCC);
    assertThat(lot.qty()).isEqualTo(66L);
    assertThat(lot.entryPremium()).isEqualByComparingTo("1.21");
    assertThat(lot.scheduledExitAt()).isEqualTo("2026-12-24T14:45:00Z");
  }

  @Test
  void openLot_otherStrategyNotShown() {
    // Position from a different strategy should not appear
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"));

    com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition otherPos =
        new com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition(
            "t-staging_paper/s-other-strategy/pos/AAPL  261231C00200000/wl/2026-12-23/AAPL/C",
            "other-strategy",
            "AAPL  261231C00200000",
            10L,
            new BigDecimal("2.00"),
            new BigDecimal("2000.00"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24, List.of(otherPos));

    assertThat(result.strategies().get(0).open()).isEmpty();
  }

  // -----------------------------------------------------------------------
  // History: sell_price from PartialExitFilled (signal_id=flatten-next_session)
  // -----------------------------------------------------------------------

  @Test
  void history_sellPriceFromPartialExitFilled() {
    // Position workflow from DEC_23 bounce lot
    String posWfId =
        SPY_POS; // t-staging_paper/s-closing-bell-bounce-v1/pos/<OCC>/bounce/2026-12-23/SPY

    List<BounceRow> rows =
        List.of(
            // DEC_23 decision + entry quote
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            // next_open mark (the next day)
            row(
                DEC_24,
                "09:45:00",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"next_open\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.35,\"ask\":1.40,\"reason\":null}"),
            // EntryFilled for DEC_23
            row(
                DEC_23,
                "15:55:05",
                "EntryFilled",
                SESSION_23 + "-spy",
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\","
                    + "\"option_symbol\":\""
                    + SPY_OCC
                    + "\",\"filled_qty\":66,\"avg_fill_price\":1.21,"
                    + "\"limit_price\":1.20,\"scheduled_exit_at\":\"2026-12-24T14:45:00Z\","
                    + "\"position_workflow_id\":\""
                    + posWfId
                    + "\"}"),
            // NextSessionFlattenRequested + PartialExitFilled + NextSessionFlattened
            row(
                DEC_24,
                "09:45:01",
                "NextSessionFlattenRequested",
                posWfId,
                "{\"entry_signal_id\":\"bounce/2026-12-23/SPY\","
                    + "\"contract_symbol\":\""
                    + SPY_OCC
                    + "\",\"remaining_qty\":66,\"reason\":\"next_session\"}"),
            row(
                DEC_24,
                "09:45:02",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":66,\"remaining_qty_after\":0,"
                    + "\"avg_fill_price\":1.38,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"),
            row(
                DEC_24,
                "09:45:03",
                "NextSessionFlattened",
                posWfId,
                "{\"entry_signal_id\":\"bounce/2026-12-23/SPY\","
                    + "\"contract_symbol\":\""
                    + SPY_OCC
                    + "\",\"qty_flattened\":66,\"reason\":\"next_session\"}"),
            row(
                DEC_24,
                "09:45:04",
                "PositionClosed",
                posWfId,
                "{\"entry_signal_id\":\"bounce/2026-12-23/SPY\","
                    + "\"contract_symbol\":\""
                    + SPY_OCC
                    + "\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);

    assertThat(result.status()).isEqualTo("ok");
    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.history()).hasSize(1);
    BounceReader.HistoryRow h = entry.history().get(0);
    assertThat(h.etDate()).isEqualTo("2026-12-23");
    assertThat(h.symbol()).isEqualTo("SPY");
    assertThat(h.askEntry()).isEqualByComparingTo("1.20");
    assertThat(h.bidNextOpen()).isEqualByComparingTo("1.35");
    assertThat(h.quotePct()).isEqualByComparingTo("0.1250");
    // fill_price from EntryFilled.avg_fill_price
    assertThat(h.fillPrice()).isEqualByComparingTo("1.21");
    // sell_price from PartialExitFilled.avg_fill_price (signal_id=flatten-next_session)
    assertThat(h.sellPrice()).isEqualByComparingTo("1.38");
    // fill_pct = (1.38 - 1.21) / 1.21
    BigDecimal expected =
        new BigDecimal("1.38")
            .subtract(new BigDecimal("1.21"))
            .divide(new BigDecimal("1.21"), 4, java.math.RoundingMode.HALF_UP);
    assertThat(h.fillPct()).isEqualByComparingTo(expected);
    assertThat(h.state()).isEqualTo("traded");
  }

  // -----------------------------------------------------------------------
  // No BounceDecision rows → empty strategies list
  // -----------------------------------------------------------------------

  @Test
  void noBounceDecisionRows_emptyStrategies() {
    // Only a session skip row, no BounceDecision
    List<BounceRow> rows =
        List.of(row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    // A session skip IS a bounce day — the strategy should appear
    // but we should still have an entry since it's a valid skip.
    // The rule is: empty when there are no BounceDecision rows at all AND no skip rows.
    // Actually re-reading the plan: "A tenant with no BounceDecision rows → strategies: []"
    // So session skip alone is NOT enough to show the strategy.
    assertThat(result.strategies()).isEmpty();
  }

  @Test
  void hasBounceDecision_strategyIsIncluded() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    assertThat(result.strategies()).hasSize(1);
    assertThat(result.strategies().get(0).strategyId()).isEqualTo(STRATEGY);
  }

  // -----------------------------------------------------------------------
  // Same-day session skip + previous day decisions in same query result
  // -----------------------------------------------------------------------

  @Test
  void skipToday_previousDayDecisionInHistory() {
    List<BounceRow> rows =
        List.of(
            // Yesterday's decision (DEC_23)
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            // Today's skip (DEC_24)
            row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);

    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.sessionSkipReason()).isEqualTo("fomc");
    assertThat(entry.funds()).isEmpty();
    assertThat(entry.history()).hasSize(1);
    assertThat(entry.history().get(0).etDate()).isEqualTo("2026-12-23");
  }

  // -----------------------------------------------------------------------
  // Duplicate rows after a Temporal retry do not break derivation
  // -----------------------------------------------------------------------

  @Test
  void duplicateDecisionRows_onlyOneHistoryEntry() {
    // Same BounceDecision emitted twice (simulate retry)
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    // Should have one history entry for SPY on DEC_23, not two
    assertThat(result.strategies().get(0).history()).hasSize(1);
  }

  // -----------------------------------------------------------------------
  // prices stored as strings (not numbers) — handled
  // -----------------------------------------------------------------------

  @Test
  void pricesAsStrings_parsedCorrectly() {
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\","
                    + "\"price\":\"581.00\",\"prev_close\":\"579.00\",\"change_pct\":\"0.35\","
                    + "\"ema10\":\"580.00\",\"vix_close\":\"14.50\","
                    + "\"size_multiplier\":\"1.0\",\"size_reason\":\"full\","
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":\"1.15\",\"ask\":\"1.25\",\"reason\":null}"));

    StrategyResult result = BounceReader.derive(TENANT, STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.price()).isEqualByComparingTo("581.00");
    assertThat(fund.vixClose()).isEqualByComparingTo("14.50");
    assertThat(fund.bid()).isEqualByComparingTo("1.15");
  }
}

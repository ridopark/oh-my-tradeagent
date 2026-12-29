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
    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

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

  // a session skip on its own is enough to show the strategy (first days may all be skips).
  @Test
  void sessionSkipWithNoDecisions_strategyIsShown() {
    List<BounceRow> rows =
        List.of(row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    assertThat(result.status()).isEqualTo("ok");
    // a skip-only strategy is shown so the operator knows the check ran but was skipped.
    assertThat(result.strategies()).hasSize(1);
    assertThat(result.strategies().get(0).sessionSkipReason()).isEqualTo("fomc");
    assertThat(result.strategies().get(0).history()).isEmpty();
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
            // entry BounceQuote with an occ is required for a history row.
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"),
            row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.entry().state()).isEqualTo("unfilled");
  }

  // -----------------------------------------------------------------------
  // Row cap → status unknown
  // -----------------------------------------------------------------------

  @Test
  void rowCap_returnsUnknown() {
    StrategyResult result = BounceReader.derive(STRATEGY, null, DEC_24);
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24, List.of(openPos));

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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24, List.of(otherPos));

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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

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
  void noBouncingRows_emptyStrategies() {
    // No BounceDecision or BounceSessionSkip rows → section is hidden.
    List<BounceRow> rows = List.of(); // truly empty

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
    // Should have one history entry for SPY on DEC_23, not two
    assertThat(result.strategies().get(0).history()).hasSize(1);
  }

  // -----------------------------------------------------------------------
  // strategy with only BounceSessionSkip rows must be returned
  // -----------------------------------------------------------------------

  @Test
  void sessionSkipOnly_strategyIsShown() {
    // Before fix 3: strategies would be empty when no BounceDecision rows.
    // After fix 3: a strategy with only BounceSessionSkip rows is returned (first days are skips).
    List<BounceRow> rows =
        List.of(row(DEC_24, "15:55:00", "BounceSessionSkip", SESSION_24, "{\"reason\":\"fomc\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    assertThat(result.strategies()).hasSize(1);
    BounceReader.StrategyEntry entry = result.strategies().get(0);
    assertThat(entry.sessionSkipReason()).isEqualTo("fomc");
    assertThat(entry.funds()).isEmpty();
    assertThat(entry.history()).isEmpty();
  }

  // -----------------------------------------------------------------------
  // history only contains days where a contract was picked
  // (entry BounceQuote with a non-null occ). No-pick days must not appear.
  // History must be newest first.
  // -----------------------------------------------------------------------

  @Test
  void history_noEntryQuote_notInHistory() {
    // BounceDecision for DEC_23 but no entry BounceQuote → no history row.
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":\"C\",\"reason\":\"stale_quote\",\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    assertThat(result.strategies().get(0).history()).isEmpty();
  }

  @Test
  void history_entryQuoteNullOcc_notInHistory() {
    // BounceQuote with reason=no_chain has occ=null → no contract picked → no history row.
    List<BounceRow> rows =
        List.of(
            row(
                DEC_23,
                "15:55:00",
                "BounceDecision",
                SESSION_23,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                    + "\"decision\":null,\"reason\":\"no_chain\",\"expiry\":null,"
                    + "\"max_contracts\":100}"),
            row(
                DEC_23,
                "15:55:01",
                "BounceQuote",
                SESSION_23,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":null,"
                    + "\"bid\":null,\"ask\":null,\"reason\":\"no_chain\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    assertThat(result.strategies().get(0).history()).isEmpty();
  }

  private static final LocalDate DEC_22 = LocalDate.of(2026, 12, 22);
  private static final String SESSION_22 = BASE + "/bounce-session/2026-12-22";

  @Test
  void history_newestFirst() {
    // DEC_22 and DEC_23 decisions with entry BounceQuotes; today is DEC_24.
    // History must be newest first: DEC_23 at index 0, DEC_22 at index 1.
    List<BounceRow> rows =
        List.of(
            row(
                DEC_22,
                "15:55:00",
                "BounceDecision",
                SESSION_22,
                "{\"et_date\":\"2026-12-22\",\"symbol\":\"SPY\",\"price\":577.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"),
            row(
                DEC_22,
                "15:55:01",
                "BounceQuote",
                SESSION_22,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":\""
                    + SPY_OCC
                    + "\",\"bid\":1.00,\"ask\":1.10,\"reason\":null}"),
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    List<BounceReader.HistoryRow> history = result.strategies().get(0).history();
    assertThat(history).hasSize(2);
    assertThat(history.get(0).etDate()).isEqualTo("2026-12-23"); // newest first
    assertThat(history.get(1).etDate()).isEqualTo("2026-12-22");
  }

  // -----------------------------------------------------------------------
  // sell price is quantity-weighted across all PartialExitFilled rows;
  // set only when total sold qty covers entry filled qty; dedup on retry.
  // -----------------------------------------------------------------------

  @Test
  void sellPrice_weighted_twoPartialFills() {
    // Entry: filled_qty=66. Two flatten fills: 40@1.35 and 26@1.42.
    // Weighted avg = (40*1.35 + 26*1.42) / 66 = (54.00 + 36.92) / 66 = 90.92 / 66 ≈ 1.3776
    String posWfId = SPY_POS;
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
                    + posWfId
                    + "\"}"),
            row(
                DEC_24,
                "09:45:01",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":40,\"remaining_qty_after\":26,"
                    + "\"broker_order_id\":\"ord-limit-1\","
                    + "\"avg_fill_price\":1.35,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"),
            row(
                DEC_24,
                "09:45:02",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":26,\"remaining_qty_after\":0,"
                    + "\"broker_order_id\":\"ord-mkt-2\","
                    + "\"avg_fill_price\":1.42,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.HistoryRow h = result.strategies().get(0).history().get(0);
    assertThat(h.fillPrice()).isEqualByComparingTo("1.21");
    // Weighted avg sell price
    BigDecimal expected =
        new BigDecimal("40")
            .multiply(new BigDecimal("1.35"))
            .add(new BigDecimal("26").multiply(new BigDecimal("1.42")))
            .divide(new BigDecimal("66"), 4, java.math.RoundingMode.HALF_UP);
    assertThat(h.sellPrice()).isEqualByComparingTo(expected);
    assertThat(h.sellPrice()).isNotNull();
  }

  @Test
  void sellPrice_notSet_whenTotalQtyBelowFilledQty() {
    // Entry: filled_qty=66. Only 30 sold so far — position not fully closed.
    // sell_price and fill_pct must be null (incomplete sale).
    String posWfId = SPY_POS;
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
                    + posWfId
                    + "\"}"),
            row(
                DEC_24,
                "09:45:01",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":30,\"remaining_qty_after\":36,"
                    + "\"broker_order_id\":\"ord-partial\","
                    + "\"avg_fill_price\":1.38,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.HistoryRow h = result.strategies().get(0).history().get(0);
    assertThat(h.sellPrice()).isNull();
    assertThat(h.fillPct()).isNull();
  }

  @Test
  void sellPrice_deduplicated_onTemporalRetry() {
    // Same PartialExitFilled row emitted twice (Temporal retry).
    // Dedup by (broker_order_id, qty_filled, remaining_qty_after): count it once.
    // Total sold = 66 (not 132), sell_price = 1.38, not 1.38 from double-counted.
    String posWfId = SPY_POS;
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
                    + posWfId
                    + "\"}"),
            // Same fill emitted twice (Temporal retry)
            row(
                DEC_24,
                "09:45:01",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":66,\"remaining_qty_after\":0,"
                    + "\"broker_order_id\":\"ord-flat\","
                    + "\"avg_fill_price\":1.38,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"),
            row(
                DEC_24,
                "09:45:01",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":66,\"remaining_qty_after\":0,"
                    + "\"broker_order_id\":\"ord-flat\","
                    + "\"avg_fill_price\":1.38,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.HistoryRow h = result.strategies().get(0).history().get(0);
    // After dedup, total qty = 66 (not 132), sell_price is set
    assertThat(h.sellPrice()).isEqualByComparingTo("1.38");
    assertThat(h.fillPct()).isNotNull();
  }

  // -----------------------------------------------------------------------
  // Dedupe guard: a PARTIAL fill duplicated (33 twice vs 66) must give null.
  // Without the guard, 33+33=66 passes the threshold, exposing a double-count.
  // -----------------------------------------------------------------------

  @Test
  void sellPrice_partialDuplicate_givesNull() {
    // Entry: filled_qty=66. Same PARTIAL fill (qty=33) emitted twice by a Temporal retry.
    // With dedup: total=33, which is < 66 → sell_price must be null.
    // Without dedup: total=66, which is >= 66 → sell_price would be non-null (the guard fails).
    String posWfId = SPY_POS;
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
                    + posWfId
                    + "\"}"),
            // Same PARTIAL fill emitted twice (Temporal retry) — 33 not 66.
            row(
                DEC_24,
                "09:45:01",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":33,\"remaining_qty_after\":33,"
                    + "\"broker_order_id\":\"ord-partial-1\","
                    + "\"avg_fill_price\":1.38,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"),
            row(
                DEC_24,
                "09:45:01",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"flatten-next_session\","
                    + "\"qty_filled\":33,\"remaining_qty_after\":33,"
                    + "\"broker_order_id\":\"ord-partial-1\","
                    + "\"avg_fill_price\":1.38,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.HistoryRow h = result.strategies().get(0).history().get(0);
    // After dedup, only 33 were sold — less than the 66 entry qty → null.
    assertThat(h.sellPrice()).isNull();
    assertThat(h.fillPct()).isNull();
  }

  @Test
  void sellPrice_nonFlattenSignal_counted() {
    // Finding 2: ALL PartialExitFilled rows should count, not just flatten-next_session.
    // An operator/loss-cap sale has a different signal_id but should still be used.
    String posWfId = SPY_POS;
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
                    + posWfId
                    + "\"}"),
            // Loss-cap sale: signal_id is "loss_cap_flatten", not "flatten-next_session".
            row(
                DEC_24,
                "09:00:00",
                "PartialExitFilled",
                posWfId,
                "{\"signal_id\":\"loss_cap_flatten\","
                    + "\"qty_filled\":66,\"remaining_qty_after\":0,"
                    + "\"broker_order_id\":\"ord-cap-1\","
                    + "\"avg_fill_price\":0.95,\"option_symbol\":\""
                    + SPY_OCC
                    + "\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.HistoryRow h = result.strategies().get(0).history().get(0);
    // All PartialExitFilled rows must be counted regardless of signal_id.
    assertThat(h.sellPrice()).isEqualByComparingTo("0.95");
    assertThat(h.fillPct()).isNotNull();
  }

  // -----------------------------------------------------------------------
  // Pick_reason is carried from the entry BounceQuote when occ is null.
  // -----------------------------------------------------------------------
  // -----------------------------------------------------------------------

  @Test
  void pickReason_carriedFromEntryQuote_whenOccIsNull() {
    // BounceQuote with occ=null and reason=no_chain: pick_reason must be "no_chain".
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":null,"
                    + "\"max_contracts\":100}"),
            row(
                DEC_24,
                "15:55:01",
                "BounceQuote",
                SESSION_24,
                "{\"symbol\":\"SPY\",\"mark\":\"entry\",\"occ\":null,"
                    + "\"bid\":null,\"ask\":null,\"reason\":\"no_chain\"}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.occ()).isNull();
    assertThat(fund.pickReason()).isEqualTo("no_chain");
  }

  @Test
  void pickReason_nullWhenOccIsPresent() {
    // BounceQuote with a valid occ: pick_reason must be null (a contract was found).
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
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);

    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.occ()).isEqualTo(SPY_OCC);
    assertThat(fund.pickReason()).isNull();
  }

  // -----------------------------------------------------------------------
  // open lots filtered by strategy_id only (not bounce/ signal prefix).
  // scheduled_exit_at falls back to EntryFilled matching contract_symbol.
  // -----------------------------------------------------------------------

  private static final String SPY_POS_ADOPTED =
      BASE + "/pos/" + SPY_OCC + "/adopt/SPY261231C00580000";

  @Test
  void openLot_reconAdoptedPosition_shown() {
    // Position adopted by recon: workflowId does NOT contain bounce/ in entry signal.
    // Currently filtered out (entrySignalId does not start with "bounce/").
    // After fix 6: shown because strategy_id matches.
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
                    + "\",\"bid\":1.10,\"ask\":1.20,\"reason\":null}"));

    com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition adoptedPos =
        new com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition(
            SPY_POS_ADOPTED,
            STRATEGY,
            SPY_OCC,
            66L,
            new BigDecimal("1.21"),
            new BigDecimal("12826.00"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24, List.of(adoptedPos));

    // After fix 6: adopted position should appear in open lots
    assertThat(result.strategies().get(0).open()).hasSize(1);
    assertThat(result.strategies().get(0).open().get(0).workflowId()).isEqualTo(SPY_POS_ADOPTED);
  }

  @Test
  void openLot_fallback_scheduledExitAt_byContractSymbol() {
    // Open position whose workflowId doesn't match any EntryFilled's position_workflow_id,
    // but the contract_symbol matches an EntryFilled's option_symbol.
    // scheduled_exit_at must be derived from that EntryFilled.
    String entryFilledWfId = SESSION_23 + "-spy";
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
            // EntryFilled records SPY_POS as position_workflow_id,
            // but the open position has a different id (SPY_POS_ADOPTED)
            row(
                DEC_23,
                "15:55:05",
                "EntryFilled",
                entryFilledWfId,
                "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\","
                    + "\"option_symbol\":\""
                    + SPY_OCC
                    + "\",\"filled_qty\":66,\"avg_fill_price\":1.21,"
                    + "\"limit_price\":1.20,\"scheduled_exit_at\":\"2026-12-29T14:45:00Z\","
                    + "\"position_workflow_id\":\""
                    + SPY_POS
                    + "\"}"));

    // Open position with a DIFFERENT workflowId than what EntryFilled recorded
    com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition adoptedPos =
        new com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition(
            SPY_POS_ADOPTED, // different from SPY_POS in EntryFilled
            STRATEGY,
            SPY_OCC,
            66L,
            new BigDecimal("1.21"),
            new BigDecimal("12826.00"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24, List.of(adoptedPos));

    assertThat(result.strategies().get(0).open()).hasSize(1);
    // scheduled_exit_at should be found by contract_symbol fallback
    assertThat(result.strategies().get(0).open().get(0).scheduledExitAt())
        .isEqualTo("2026-12-29T14:45:00Z");
  }

  // -----------------------------------------------------------------------
  // v2 fields: rule_signal, ratio, target_premium derived from BounceDecision
  // -----------------------------------------------------------------------

  @Test
  void fundRow_v2Fields_ruleSignalDerived() {
    // BounceDecision with decision=null, rule_signal="P", reason="vix_above_19"
    // Old rows without these keys must still render (all three are null).
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\","
                    + "\"decision\":null,\"rule_signal\":\"P\",\"reason\":\"vix_above_19\","
                    + "\"expiry\":\"2026-12-31\",\"max_contracts\":100}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.ruleSignal()).isEqualTo("P");
    assertThat(fund.ratio()).isNull();
    assertThat(fund.targetPremium()).isNull();
  }

  @Test
  void fundRow_v2StockFields_ratioAndTargetPremiumDerived() {
    // BounceDecision for a stock with ratio and target_premium set
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"AAPL\","
                    + "\"decision\":\"C\",\"rule_signal\":\"C\","
                    + "\"reason\":null,\"ratio\":1.800,\"target_premium\":0.90,"
                    + "\"expiry\":\"2026-12-31\",\"max_contracts\":25}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.ruleSignal()).isEqualTo("C");
    assertThat(fund.ratio()).isEqualByComparingTo("1.800");
    assertThat(fund.targetPremium()).isEqualByComparingTo("0.90");
  }

  @Test
  void fundRow_oldRowWithoutV2Fields_allNull() {
    // A BounceDecision row without rule_signal/ratio/target_premium (pre-v2):
    // all three derived fields must be null — old rows still render.
    List<BounceRow> rows =
        List.of(
            row(
                DEC_24,
                "15:55:00",
                "BounceDecision",
                SESSION_24,
                "{\"et_date\":\"2026-12-24\",\"symbol\":\"SPY\",\"price\":581.0,"
                    + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                    + "\"max_contracts\":100}"));

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.ruleSignal()).isNull();
    assertThat(fund.ratio()).isNull();
    assertThat(fund.targetPremium()).isNull();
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

    StrategyResult result = BounceReader.derive(STRATEGY, rows, DEC_24);
    BounceReader.FundRow fund = result.strategies().get(0).funds().get(0);
    assertThat(fund.price()).isEqualByComparingTo("581.00");
    assertThat(fund.vixClose()).isEqualByComparingTo("14.50");
    assertThat(fund.bid()).isEqualByComparingTo("1.15");
  }
}

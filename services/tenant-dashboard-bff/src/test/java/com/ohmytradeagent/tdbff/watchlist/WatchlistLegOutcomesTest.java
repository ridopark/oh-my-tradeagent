package com.ohmytradeagent.tdbff.watchlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.Day;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.Exit;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.LegOutcome;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.Row;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record4;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

/**
 * The engine outcome of each watchlist leg, from the audit rows staging_paper actually wrote on Mon
 * 2026-12-21: AAPL bought and stopped out ten minutes later, the QQQ put rejected by the
 * option-volume filter, the MSFT call rejected by the spread veto, the SPY put bought and closed at
 * the 15:30 exit, and five legs that never fired.
 */
class WatchlistLegOutcomesTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final LocalDate DAY = LocalDate.of(2026, 12, 21);
  private static final String TENANT = "staging_paper";
  private static final String WL = "t-staging_paper/s-watchlist-trigger-v1/wl/2026-12-21/";
  private static final String SIG = "chat-messages-769797179992571914-1452412345678901234";
  private static final String AAPL_OCC = "AAPL  261224C00345000";
  private static final String SPY_OCC = "SPY   261224P00727000";
  private static final String AAPL_POS =
      "t-staging_paper/s-watchlist-trigger-v1/pos/" + AAPL_OCC + "/" + SIG;
  private static final String SPY_POS =
      "t-staging_paper/s-watchlist-trigger-v1/pos/" + SPY_OCC + "/" + SIG;

  /** A row at an ET wall-clock time on DAY (December: UTC-5). */
  private static Row row(String etTime, String kind, String workflowId, String subject) {
    Instant at = DAY.atTime(LocalTime.parse(etTime)).atZone(WatchlistToday.ET).toInstant();
    try {
      return new Row(at, kind, workflowId, JSON.readTree(subject));
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException(subject, e);
    }
  }

  private static Instant et(String etTime) {
    return DAY.atTime(LocalTime.parse(etTime)).atZone(WatchlistToday.ET).toInstant();
  }

  /**
   * The rows of 2026-12-21, oldest first. The brief's rows verbatim, plus the PartialExitFilled
   * PositionWorkflow writes for every exit fill (right before each WatchlistExitMeasured, which the
   * read does not use and derive() must ignore).
   */
  private static List<Row> december21() {
    return List.of(
        row("09:20:00", "WatchlistReplicaBuilt", WL + "session", "{\"ideas\":9}"),
        row("09:20:00", "WatchlistSessionStarted", WL + "session", "{\"legs\":9,\"cap\":50}"),
        row(
            "09:42:33",
            "OrderSubmitted",
            WL + "AAPL/C",
            "{\"qty\":37,\"limit_price\":1.6,\"option_symbol\":\"" + AAPL_OCC + "\"}"),
        row(
            "09:43:41",
            "EntryFilled",
            WL + "AAPL/C",
            "{\"filled_qty\":37,\"avg_fill_price\":1.59}"),
        row(
            "09:43:41",
            "PositionEntered",
            AAPL_POS,
            "{\"qty\":37,\"entry_premium\":1.59,\"contract_symbol\":\"" + AAPL_OCC + "\"}"),
        row(
            "09:53:03",
            "PartialExitFilled",
            AAPL_POS,
            "{\"signal_id\":\"flatten-stop_loss\",\"qty_filled\":37,\"remaining_qty_after\":0,"
                + "\"avg_fill_price\":1.1,\"option_symbol\":\""
                + AAPL_OCC
                + "\"}"),
        row(
            "09:53:03",
            "WatchlistExitMeasured",
            AAPL_POS,
            "{\"exit_rule\":\"stop_loss\",\"exit_premium\":1.1,\"entry_premium\":1.59,"
                + "\"partial_fraction\":1.0,\"hold_minutes\":9}"),
        row("09:53:03", "PositionClosed", AAPL_POS, "{\"remaining_qty\":0}"),
        row(
            "09:54:01",
            "TriggerFireRejected",
            WL + "QQQ/P",
            "{\"reason\":\"entry_filter\",\"detail\":\"option_volume_below_min\","
                + "\"ticker\":\"QQQ\"}"),
        row(
            "10:19:48",
            "TriggerFireRejected",
            WL + "MSFT/C",
            "{\"reason\":\"entry_veto\",\"detail\":\"spread_too_wide\",\"bid\":3.05,\"ask\":3.5,"
                + "\"ticker\":\"MSFT\"}"),
        row(
            "13:20:34",
            "OrderSubmitted",
            WL + "SPY/P",
            "{\"qty\":25,\"limit_price\":1.98,\"option_symbol\":\"" + SPY_OCC + "\"}"),
        // The leg's fill signal carried the FIRST slice only (15 of 25).
        row("13:20:42", "EntryFilled", WL + "SPY/P", "{\"filled_qty\":15,\"avg_fill_price\":1.98}"),
        row("13:20:42", "PositionEntered", SPY_POS, "{\"qty\":25,\"entry_premium\":1.98}"),
        row(
            "15:30:01",
            "PartialExitFilled",
            SPY_POS,
            "{\"signal_id\":\"flatten-eod\",\"qty_filled\":25,\"remaining_qty_after\":0,"
                + "\"avg_fill_price\":1.76}"),
        row(
            "15:30:01",
            "WatchlistExitMeasured",
            SPY_POS,
            "{\"exit_rule\":\"eod\",\"exit_premium\":1.76,\"entry_premium\":1.98,"
                + "\"partial_fraction\":1.0,\"hold_minutes\":129}"),
        row("15:30:01", "PositionClosed", SPY_POS, "{\"remaining_qty\":0}"),
        cancelledAtEod("SPY/C"),
        cancelledAtEod("QQQ/C"),
        cancelledAtEod("BE/C"),
        cancelledAtEod("MRVL/C"),
        cancelledAtEod("DELL/C"));
  }

  private static Row cancelledAtEod(String leg) {
    return row(
        "15:55:00",
        "TriggerCancelled",
        WL + leg,
        "{\"ticker\":\"" + leg.split("/")[0] + "\",\"reason\":\"eod\"}");
  }

  private static Day day(List<Row> rows) {
    return WatchlistLegOutcomes.derive(TENANT, DAY, rows);
  }

  private static List<Row> plus(List<Row> rows, Row... more) {
    List<Row> out = new ArrayList<>(rows);
    out.addAll(Arrays.asList(more));
    return out;
  }

  @Test
  void december21_aapl_isClosedByTheStop_withTheOrdersTimeAndTheTrueQty() {
    LegOutcome aapl = day(december21()).legs().get("AAPL/C");

    assertThat(aapl.state()).isEqualTo("closed");
    assertThat(aapl.at()).isEqualTo(et("09:42:33"));
    assertThat(aapl.optionSymbol()).isEqualTo(AAPL_OCC);
    assertThat(aapl.qty()).isEqualTo(37L);
    assertThat(aapl.limitPrice()).isEqualByComparingTo("1.60");
    assertThat(aapl.entryPrice()).isEqualByComparingTo("1.59");
    assertThat(aapl.exits()).singleElement().satisfies(e -> exit(e, "stop_loss", 37, "1.10"));
    assertThat(aapl.exits().get(0).at()).isEqualTo(et("09:53:03"));
    assertThat(aapl.resultPct()).isEqualByComparingTo("-30.82");
    assertThat(aapl.reason()).isNull();
  }

  @Test
  void december21_spyPut_takesTheQtyFromPositionEntered_notTheFirstSliceTheLegSaw() {
    LegOutcome spy = day(december21()).legs().get("SPY/P");

    assertThat(spy.state()).isEqualTo("closed");
    assertThat(spy.at()).isEqualTo(et("13:20:34"));
    // EntryFilled said 15 (the first slice); the position entered 25, and the exit sold 25.
    assertThat(spy.qty()).isEqualTo(25L);
    assertThat(spy.entryPrice()).isEqualByComparingTo("1.98");
    assertThat(spy.exits()).singleElement().satisfies(e -> exit(e, "eod", 25, "1.76"));
    assertThat(spy.exits().get(0).at()).isEqualTo(et("15:30:01"));
    assertThat(spy.resultPct()).isEqualByComparingTo("-11.11");
  }

  @Test
  void december21_qqqPut_isRejectedByTheOptionVolumeFilter() {
    LegOutcome qqq = day(december21()).legs().get("QQQ/P");

    assertThat(qqq.state()).isEqualTo("rejected");
    assertThat(qqq.at()).isEqualTo(et("09:54:01"));
    assertThat(qqq.reason()).isEqualTo("entry_filter");
    assertThat(qqq.detail()).isEqualTo("option_volume_below_min");
    assertThat(qqq.qty()).isNull();
    assertThat(qqq.exits()).isEmpty();
  }

  @Test
  void december21_msftCall_isRejectedByTheSpreadVeto_withTheQuoteItJudged() {
    LegOutcome msft = day(december21()).legs().get("MSFT/C");

    assertThat(msft.state()).isEqualTo("rejected");
    assertThat(msft.at()).isEqualTo(et("10:19:48"));
    assertThat(msft.reason()).isEqualTo("entry_veto");
    assertThat(msft.detail()).isEqualTo("spread_too_wide");
    assertThat(msft.bid()).isEqualByComparingTo("3.05");
    assertThat(msft.ask()).isEqualByComparingTo("3.50");
  }

  @Test
  void december21_legsThatNeverFired_areCancelledAtTheEndOfTheWatch() {
    Day day = day(december21());

    for (String leg : List.of("SPY/C", "QQQ/C", "BE/C", "MRVL/C", "DELL/C")) {
      LegOutcome o = day.legs().get(leg);
      assertThat(o.state()).as(leg).isEqualTo("cancelled");
      assertThat(o.reason()).as(leg).isEqualTo("eod");
      assertThat(o.at()).as(leg).isEqualTo(et("15:55:00"));
    }
    assertThat(day.legs()).hasSize(9);
  }

  @Test
  void december21_theSessionBuiltTheReplica_soTheEngineTradedTheReplicatedList() {
    assertThat(day(december21()).list()).isEqualTo("replicated");
  }

  @Test
  void list_isPostedWithoutAReplica_andNoneWhenTheEngineArmedNothing() {
    assertThat(
            day(List.of(row("09:20:00", "WatchlistSessionStarted", WL + "session", "{}"))).list())
        .isEqualTo("posted");
    // Leg rows without a session row still came from a session, and posted is the default list.
    assertThat(day(List.of(cancelledAtEod("BE/C"))).list()).isEqualTo("posted");
    Day nothing = day(List.of());
    assertThat(nothing.list()).isEqualTo("none");
    assertThat(nothing.legs()).isEmpty();
  }

  @Test
  void openPosition_withATargetPartial_reportsTheSoldPartsResult() {
    String pos = "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/" + SIG;
    Day day =
        day(
            List.of(
                row(
                    "10:00:00",
                    "OrderSubmitted",
                    WL + "NVDA/C",
                    "{\"qty\":10,\"limit_price\":2.0,\"option_symbol\":\"NVDA  261224C00190000\"}"),
                row("10:00:05", "PositionEntered", pos, "{\"qty\":10,\"entry_premium\":2.0}"),
                row(
                    "11:00:00",
                    "PartialExitFilled",
                    pos,
                    "{\"signal_id\":\""
                        + pos
                        + ":watchlist-target\",\"qty_filled\":3,"
                        + "\"avg_fill_price\":7.0}")));

    LegOutcome nvda = day.legs().get("NVDA/C");
    assertThat(nvda.state()).isEqualTo("open");
    assertThat(nvda.qty()).isEqualTo(10L);
    assertThat(nvda.exits()).singleElement().satisfies(e -> exit(e, "target", 3, "7.00"));
    assertThat(nvda.resultPct()).isEqualByComparingTo("250.00");
  }

  @Test
  void slicedExitFills_mergeIntoOneExit_andTheResultWeighsEveryContract() {
    String pos = "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/" + SIG;
    Day day =
        day(
            List.of(
                row(
                    "10:00:00",
                    "OrderSubmitted",
                    WL + "NVDA/C",
                    "{\"qty\":10,\"limit_price\":2.0,\"option_symbol\":\"NVDA  261224C00190000\"}"),
                row("10:00:05", "PositionEntered", pos, "{\"qty\":10,\"entry_premium\":2.0}"),
                row(
                    "11:00:00",
                    "PartialExitFilled",
                    pos,
                    "{\"signal_id\":\""
                        + pos
                        + ":watchlist-target\",\"qty_filled\":3,"
                        + "\"avg_fill_price\":7.0}"),
                row(
                    "15:30:00",
                    "PartialExitFilled",
                    pos,
                    "{\"signal_id\":\"flatten-eod\",\"qty_filled\":4,\"avg_fill_price\":1.8}"),
                row(
                    "15:30:02",
                    "PartialExitFilled",
                    pos,
                    "{\"signal_id\":\"flatten-eod\",\"qty_filled\":3,\"avg_fill_price\":1.7}"),
                row("15:30:02", "PositionClosed", pos, "{\"remaining_qty\":0}")));

    LegOutcome nvda = day.legs().get("NVDA/C");
    assertThat(nvda.state()).isEqualTo("closed");
    assertThat(nvda.exits()).hasSize(2);
    assertThat(nvda.exits().get(0)).satisfies(e -> exit(e, "target", 3, "7.00"));
    // 4 @ 1.80 + 3 @ 1.70 = 7 @ 1.7571; the time is the last slice's.
    assertThat(nvda.exits().get(1)).satisfies(e -> exit(e, "eod", 7, "1.7571"));
    assertThat(nvda.exits().get(1).at()).isEqualTo(et("15:30:02"));
    // (3 x 7.00 + 4 x 1.80 + 3 x 1.70) / (10 x 2.00) - 1 = 33.30 / 20.00 - 1 = +66.5%.
    assertThat(nvda.resultPct()).isEqualByComparingTo("66.50");
  }

  @Test
  void entryGrowth_addsToTheQty_andTheEntryPriceFollowsTheRunningAverage() {
    String pos = "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/" + SIG;
    Day day =
        day(
            List.of(
                row(
                    "10:00:00",
                    "OrderSubmitted",
                    WL + "NVDA/C",
                    "{\"qty\":10,\"limit_price\":2.0,\"option_symbol\":\"NVDA  261224C00190000\"}"),
                row("10:00:05", "PositionEntered", pos, "{\"qty\":4,\"entry_premium\":1.95}"),
                row(
                    "10:00:09",
                    "PositionEntryIncreased",
                    pos,
                    "{\"qty_added\":6,\"avg_fill_price\":1.98}")));

    LegOutcome nvda = day.legs().get("NVDA/C");
    assertThat(nvda.state()).isEqualTo("open");
    assertThat(nvda.qty()).isEqualTo(10L);
    assertThat(nvda.entryPrice()).isEqualByComparingTo("1.98");
    assertThat(nvda.resultPct()).isNull();
  }

  @Test
  void orderWithoutAFill_isOrdered_thenUnfilledWhenTheEntryTimesOut() {
    Row order =
        row(
            "10:00:00",
            "OrderSubmitted",
            WL + "NVDA/C",
            "{\"qty\":10,\"limit_price\":2.0,\"option_symbol\":\"NVDA  261224C00190000\"}");

    LegOutcome waiting = day(List.of(order)).legs().get("NVDA/C");
    assertThat(waiting.state()).isEqualTo("ordered");
    assertThat(waiting.qty()).isEqualTo(10L);
    assertThat(waiting.limitPrice()).isEqualByComparingTo("2.00");

    LegOutcome unfilled =
        day(List.of(
                order,
                row(
                    "10:01:30",
                    "TriggerEntryUnfilled",
                    WL + "NVDA/C",
                    "{\"ttl_secs\":90,\"outcome\":\"UNFILLED\"}")))
            .legs()
            .get("NVDA/C");
    assertThat(unfilled.state()).isEqualTo("unfilled");
    assertThat(unfilled.at()).isEqualTo(et("10:00:00"));
    assertThat(unfilled.qty()).isEqualTo(10L);
  }

  @Test
  void fillBeforeThePositionReports_isOpenOnTheLegsFill() {
    LegOutcome o =
        day(List.of(
                row(
                    "10:00:00",
                    "OrderSubmitted",
                    WL + "NVDA/C",
                    "{\"qty\":10,\"limit_price\":2.0,"
                        + "\"option_symbol\":\"NVDA  261224C00190000\"}"),
                // An adoption note carries no quantity: not a fill of this leg.
                row(
                    "10:00:01",
                    "EntryFilled",
                    WL + "NVDA/C",
                    "{\"note\":\"owner_already_running\"}"),
                row(
                    "10:00:02",
                    "EntryFilled",
                    WL + "NVDA/C",
                    "{\"filled_qty\":10,\"avg_fill_price\":1.99}")))
            .legs()
            .get("NVDA/C");

    assertThat(o.state()).isEqualTo("open");
    assertThat(o.qty()).isEqualTo(10L);
    assertThat(o.entryPrice()).isEqualByComparingTo("1.99");
  }

  @Test
  void anUnfilledEntryThatReconAdopted_showsThePosition() {
    String adopted = "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/recon-1";
    LegOutcome o =
        day(List.of(
                row(
                    "10:00:00",
                    "OrderSubmitted",
                    WL + "NVDA/C",
                    "{\"qty\":10,\"limit_price\":2.0,"
                        + "\"option_symbol\":\"NVDA  261224C00190000\"}"),
                row("10:01:30", "TriggerEntryUnfilled", WL + "NVDA/C", "{}"),
                row("10:05:00", "PositionEntered", adopted, "{\"qty\":10,\"entry_premium\":2.0}")))
            .legs()
            .get("NVDA/C");

    assertThat(o.state()).isEqualTo("open");
    assertThat(o.qty()).isEqualTo(10L);
  }

  @Test
  void aPositionOnAnotherContract_orNotEnteredToday_isNotLinked() {
    LegOutcome o =
        day(List.of(
                row(
                    "10:00:00",
                    "OrderSubmitted",
                    WL + "NVDA/C",
                    "{\"qty\":10,\"limit_price\":2.0,"
                        + "\"option_symbol\":\"NVDA  261224C00190000\"}"),
                row(
                    "10:00:05",
                    "PositionEntered",
                    "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00195000/" + SIG,
                    "{\"qty\":10,\"entry_premium\":1.5}"),
                // An earlier day's lot on the same contract: only its exit is in today's rows.
                row(
                    "10:30:00",
                    "PartialExitFilled",
                    "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/older",
                    "{\"signal_id\":\"flatten-stop_loss\",\"qty_filled\":5,"
                        + "\"avg_fill_price\":1.0}")))
            .legs()
            .get("NVDA/C");

    assertThat(o.state()).isEqualTo("ordered");
    assertThat(o.exits()).isEmpty();
  }

  // The row's Buy button buys through /live's manual entry, which can run under this strategy and
  // the same contract: that lot is the operator's, never the engine's outcome.
  @Test
  void theOperatorsOwnBuyOfTheSameContract_isNotTheEnginesLot() {
    String manual =
        "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/manual:4f1c2d9e";
    Row order =
        row(
            "10:00:00",
            "OrderSubmitted",
            WL + "NVDA/C",
            "{\"qty\":10,\"limit_price\":2.0,\"option_symbol\":\"NVDA  261224C00190000\"}");
    Row manualEntered =
        row("09:35:00", "PositionEntered", manual, "{\"qty\":3,\"entry_premium\":1.7}");

    LegOutcome engineBought =
        day(List.of(
                manualEntered,
                order,
                row(
                    "10:00:05",
                    "PositionEntered",
                    "t-staging_paper/s-watchlist-trigger-v1/pos/NVDA  261224C00190000/" + SIG,
                    "{\"qty\":10,\"entry_premium\":1.98}")))
            .legs()
            .get("NVDA/C");
    assertThat(engineBought.qty()).isEqualTo(10L);
    assertThat(engineBought.entryPrice()).isEqualByComparingTo("1.98");

    LegOutcome engineMissed =
        day(List.of(
                manualEntered, order, row("10:01:30", "TriggerEntryUnfilled", WL + "NVDA/C", "{}")))
            .legs()
            .get("NVDA/C");
    assertThat(engineMissed.state()).isEqualTo("unfilled");
  }

  @Test
  void aConfirmRejectionThenAFreshCross_theLaterOrderWins() {
    Row confirm =
        row(
            "13:20:32",
            "TriggerFireRejected",
            WL + "SPY/P",
            "{\"reason\":\"confirm_failed\",\"tick\":726.8977,\"bid\":730.36,\"ask\":730.37,"
                + "\"mid\":730.365,\"level\":728}");

    LegOutcome rejected = day(List.of(confirm, cancelledAtEod("SPY/P"))).legs().get("SPY/P");
    // The cancel at the end of the watch does not hide why the fire was refused.
    assertThat(rejected.state()).isEqualTo("rejected");
    assertThat(rejected.reason()).isEqualTo("confirm_failed");
    assertThat(rejected.tick()).isEqualByComparingTo("726.8977");
    assertThat(rejected.bid()).isEqualByComparingTo("730.36");
    assertThat(rejected.ask()).isEqualByComparingTo("730.37");

    LegOutcome ordered =
        day(List.of(
                confirm,
                row(
                    "14:02:10",
                    "OrderSubmitted",
                    WL + "SPY/P",
                    "{\"qty\":25,\"limit_price\":1.5,\"option_symbol\":\"" + SPY_OCC + "\"}")))
            .legs()
            .get("SPY/P");
    assertThat(ordered.state()).isEqualTo("ordered");
    assertThat(ordered.reason()).isNull();
  }

  @Test
  void riskRejection_carriesTheRiskCode_andSkipIsSkipped() {
    Day day =
        day(
            List.of(
                row(
                    "10:00:00",
                    "TriggerFireRejected",
                    WL + "NVDA/C",
                    "{\"reason\":\"risk\",\"reason_code\":\"MAX_POSITIONS_EXCEEDED\","
                        + "\"detail\":\"open=3\"}"),
                row("09:31:00", "TriggerSkipped", WL + "AMD/P", "{\"state\":\"SKIPPED\"}")));

    assertThat(day.legs().get("NVDA/C").reasonCode()).isEqualTo("MAX_POSITIONS_EXCEEDED");
    assertThat(day.legs().get("NVDA/C").detail()).isEqualTo("open=3");
    assertThat(day.legs().get("AMD/P").state()).isEqualTo("skipped");
  }

  @Test
  void rowsOutsideThisTenantsWatchlistForTheDay_areIgnored() {
    Day day =
        day(
            List.of(
                row(
                    "10:00:00",
                    "TriggerFireRejected",
                    "t-other/s-watchlist-trigger-v1/wl/2026-12-21/NVDA/C",
                    "{\"reason\":\"no_option_quote\"}"),
                row(
                    "10:00:00",
                    "TriggerFireRejected",
                    "t-staging_paper/s-watchlist-trigger-v1/wl/2026-12-18/NVDA/C",
                    "{\"reason\":\"no_option_quote\"}"),
                row("10:00:00", "TriggerFireRejected", null, "{\"reason\":\"no_option_quote\"}")));

    assertThat(day.legs()).isEmpty();
    assertThat(day.list()).isEqualTo("none");
  }

  @Test
  void exitRule_followsPositionWorkflowsSignalIds() {
    assertThat(WatchlistLegOutcomes.rule("t-a/s-b/pos/X/y:watchlist-target")).isEqualTo("target");
    assertThat(WatchlistLegOutcomes.rule("watchlist-target")).isEqualTo("target");
    assertThat(WatchlistLegOutcomes.rule("flatten-chandelier_trail")).isEqualTo("chandelier_trail");
    assertThat(WatchlistLegOutcomes.rule("trim:5f0c")).isEqualTo("trim");
    assertThat(WatchlistLegOutcomes.rule("something-else")).isNull();
  }

  // ---------- the read ----------

  @Test
  void read_isScopedToTheTenantTheStrategyAndTheEtDay_oldestFirst() {
    AtomicReference<String> sql = new AtomicReference<>();
    AtomicReference<Object[]> binds = new AtomicReference<>();
    WatchlistLegOutcomes reader =
        new WatchlistLegOutcomes(
            DSL.using(
                new MockConnection(
                    ctx -> {
                      sql.set(ctx.sql());
                      binds.set(ctx.bindings());
                      return answering(
                          new Object[] {
                            "2026-12-21T14:20:00Z", "WatchlistSessionStarted", WL + "session", "{}"
                          },
                          new Object[] {
                            "2026-12-21T14:54:01Z",
                            "TriggerFireRejected",
                            WL + "QQQ/P",
                            "{\"reason\":\"entry_filter\",\"detail\":\"option_volume_below_min\"}"
                          });
                    }),
                SQLDialect.POSTGRES),
            JSON);

    Day day = reader.read(TENANT, DAY);

    assertThat(day.list()).isEqualTo("posted");
    assertThat(day.legs().get("QQQ/P").detail()).isEqualTo("option_volume_below_min");
    assertThat(sql.get())
        .contains("from audit_log")
        .contains("tenant_id = ?")
        .contains("strategy_id = ?")
        .contains("occurred_at >= cast(? as timestamp with time zone)")
        .contains("occurred_at < cast(? as timestamp with time zone)")
        .contains("kind in (")
        .contains("order by occurred_at asc, id asc");
    assertThat(binds.get()[0]).isEqualTo(TENANT);
    assertThat(binds.get()[1]).isEqualTo("watchlist-trigger-v1");
    // The ET day: midnight to midnight New York time.
    assertThat(binds.get()[2]).hasToString("2026-12-21 00:00:00-05:00");
    assertThat(binds.get()[3]).hasToString("2026-12-22 00:00:00-05:00");
  }

  // A read that reaches the cap is missing part of the day (a close, an entry), so an outcome
  // derived from it could be wrong: it fails, and the page says the outcomes are unknown.
  @Test
  void read_atTheRowCap_throws_ratherThanDeriveFromPartOfTheDay() {
    Object[][] rows = new Object[WatchlistLegOutcomes.MAX_ROWS][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] =
          new Object[] {
            "2026-12-21T14:20:00Z", "TriggerFireRejected", WL + "QQQ/P", "{\"reason\":\"risk\"}"
          };
    }
    WatchlistLegOutcomes capped =
        new WatchlistLegOutcomes(
            DSL.using(new MockConnection(ctx -> answering(rows)), SQLDialect.POSTGRES), JSON);

    assertThatThrownBy(() -> capped.read(TENANT, DAY))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cap");
  }

  @Test
  void read_databaseError_throws_forTheCallerToDegrade() {
    WatchlistLegOutcomes failing =
        new WatchlistLegOutcomes(
            DSL.using(
                new MockConnection(
                    ctx -> {
                      throw new SQLException("connection refused");
                    }),
                SQLDialect.POSTGRES),
            JSON);

    assertThatThrownBy(() -> failing.read(TENANT, DAY)).isInstanceOf(RuntimeException.class);
  }

  /** A mock result of (occurred_at, kind, workflow_id, subject) rows, given oldest first. */
  private static MockResult[] answering(Object[]... rows) {
    DSLContext create = DSL.using(SQLDialect.POSTGRES);
    Field<OffsetDateTime> at = DSL.field("occurred_at", OffsetDateTime.class);
    Field<String> kind = DSL.field("kind", String.class);
    Field<String> wf = DSL.field("workflow_id", String.class);
    Field<String> subject = DSL.field("subject", String.class);
    Result<Record4<OffsetDateTime, String, String, String>> r =
        create.newResult(at, kind, wf, subject);
    for (Object[] row : rows) {
      Record4<OffsetDateTime, String, String, String> rec = create.newRecord(at, kind, wf, subject);
      rec.values(
          OffsetDateTime.parse((String) row[0]), (String) row[1], (String) row[2], (String) row[3]);
      r.add(rec);
    }
    return new MockResult[] {new MockResult(r.size(), r)};
  }

  private static void exit(Exit e, String rule, long qty, String price) {
    assertThat(e.rule()).isEqualTo(rule);
    assertThat(e.qty()).isEqualTo(qty);
    assertThat(e.price()).isEqualByComparingTo(new BigDecimal(price));
  }
}

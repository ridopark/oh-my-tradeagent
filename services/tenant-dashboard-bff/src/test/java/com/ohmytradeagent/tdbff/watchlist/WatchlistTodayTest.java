package com.ohmytradeagent.tdbff.watchlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient;
import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient.EquityBar;
import com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.Day;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.LegOutcome;
import com.ohmytradeagent.tdbff.watchlist.WatchlistToday.IdeaView;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WatchlistTodayTest {

  private static final LocalDate DAY = LocalDate.of(2026, 10, 15);
  // 10:58 ET (EDT, UTC-4).
  private static final Instant MIDDAY = Instant.parse("2026-10-15T14:58:00Z");

  private static final Idea NVDA_CALL =
      new Idea("NVDA", "C", new BigDecimal("185"), "ABOVE", new BigDecimal("181.00"));
  private static final Idea NVDA_PUT =
      new Idea("NVDA", "P", new BigDecimal("175"), "BELOW", new BigDecimal("178.00"));

  private static EquityBar bar(String t, String h, String l, String c) {
    return new EquityBar(Instant.parse(t), new BigDecimal(h), new BigDecimal(l), new BigDecimal(c));
  }

  private static final List<EquityBar> SESSION =
      List.of(
          bar("2026-10-15T13:30:00Z", "180.10", "179.60", "180.00"),
          bar("2026-10-15T14:42:00Z", "181.20", "180.70", "181.06"),
          bar("2026-10-15T14:57:00Z", "182.60", "182.10", "182.40"));

  @Test
  void firstCross_isTheFirstBarWhoseRangeReachesTheLevel() {
    assertThat(WatchlistCrossing.firstCross(SESSION, "ABOVE", new BigDecimal("181.00")))
        .isEqualTo(Instant.parse("2026-10-15T14:42:00Z"));
    assertThat(WatchlistCrossing.firstCross(SESSION, "BELOW", new BigDecimal("179.60")))
        .isEqualTo(Instant.parse("2026-10-15T13:30:00Z"));
    assertThat(WatchlistCrossing.firstCross(SESSION, "BELOW", new BigDecimal("178.00"))).isNull();
  }

  @Test
  void firstCross_touchingTheLevelExactlyCounts() {
    assertThat(WatchlistCrossing.firstCross(SESSION, "ABOVE", new BigDecimal("181.20")))
        .isEqualTo(Instant.parse("2026-10-15T14:42:00Z"));
    assertThat(WatchlistCrossing.firstCross(SESSION, "BELOW", new BigDecimal("180.70")))
        .isEqualTo(Instant.parse("2026-10-15T13:30:00Z"));
  }

  @Test
  void firstCross_countsAGapStraightPastTheLevel() {
    // Opened above the level: the strategy's band would skip this; the display shows it crossed.
    assertThat(WatchlistCrossing.firstCross(SESSION, "ABOVE", new BigDecimal("175.00")))
        .isEqualTo(Instant.parse("2026-10-15T13:30:00Z"));
  }

  @Test
  void today_marksEachIdea_andReadsEachTickerOnce() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL, NVDA_PUT));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);

    WatchlistToday.Today today = service(reader, md, MIDDAY).today("acme");

    assertThat(today.ideas()).hasSize(2);
    WatchlistToday.IdeaView call = today.ideas().get(0);
    assertThat(call.status()).isEqualTo("crossed");
    assertThat(call.crossedAt()).isEqualTo(Instant.parse("2026-10-15T14:42:00Z"));
    assertThat(call.last()).isEqualByComparingTo("182.40");
    assertThat(call.distancePct()).isEqualByComparingTo("0.77");
    assertThat(today.ideas().get(1).status()).isEqualTo("waiting");
    verify(md, times(1))
        .equityBars1m(
            "NVDA", Instant.parse("2026-10-15T13:30:00Z"), Instant.parse("2026-10-15T14:58:00Z"));
  }

  @Test
  void today_barsUnreadable_isUnknown_neverWaiting() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(null);

    WatchlistToday.IdeaView v = service(reader, md, MIDDAY).today("acme").ideas().get(0);

    assertThat(v.status()).isEqualTo("unknown");
    assertThat(v.crossedAt()).isNull();
  }

  @Test
  void today_beforeTheOpen_isWaiting_withoutReadingBars() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));

    WatchlistToday.IdeaView v =
        service(reader, md, Instant.parse("2026-10-15T12:20:00Z")).today("acme").ideas().get(0);

    assertThat(v.status()).isEqualTo("waiting");
    verify(md, never()).equityBars1m(any(), any(), any());
  }

  @Test
  void today_afterTheClose_readsOnlyTheRegularSession() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);

    service(reader, md, Instant.parse("2026-10-15T22:00:00Z")).today("acme");

    verify(md)
        .equityBars1m(
            "NVDA", Instant.parse("2026-10-15T13:30:00Z"), Instant.parse("2026-10-15T20:00:00Z"));
  }

  @Test
  void today_nothingPosted_isNullIdeas() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    when(reader.ideasFor(DAY)).thenReturn(null);

    WatchlistToday.Today today =
        service(reader, mock(MarketDataQuoteClient.class), MIDDAY).today("acme");

    assertThat(today.etDate()).isEqualTo(DAY);
    assertThat(today.ideas()).isNull();
    assertThat(today.previous()).isNull();
  }

  @Test
  void today_nothingPosted_carriesTheMostRecentEarlierList() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    WatchlistDailyReader.DatedIdeas earlier =
        new WatchlistDailyReader.DatedIdeas(DAY.minusDays(1), List.of(NVDA_CALL));
    when(reader.ideasFor(DAY)).thenReturn(null);
    when(reader.latestBefore(DAY)).thenReturn(earlier);

    WatchlistToday.Today today =
        service(reader, mock(MarketDataQuoteClient.class), MIDDAY).today("acme");

    assertThat(today.ideas()).isNull();
    assertThat(today.previous()).isEqualTo(earlier);
  }

  private static final Idea SPY_PUT =
      new Idea("SPY", "P", new BigDecimal("580"), "BELOW", new BigDecimal("582.00"));

  @Test
  void today_replicaForToday_carriesLiveStatus_andSharesTheBarsRead() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(reader.replicaOnOrBefore(DAY))
        .thenReturn(new WatchlistDailyReader.DatedIdeas(DAY, List.of(NVDA_PUT, SPY_PUT)));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);
    when(md.equityBars1m(eq("SPY"), any(), any())).thenReturn(null);

    WatchlistToday.Today today = service(reader, md, MIDDAY).today("acme");

    assertThat(today.ideas()).hasSize(1);
    WatchlistToday.Replica replica = today.replica();
    assertThat(replica.etDate()).isEqualTo(DAY);
    assertThat(replica.views())
        .extracting(WatchlistToday.IdeaView::status)
        .containsExactly("waiting", "unknown");
    assertThat(replica.views().get(0).last()).isEqualByComparingTo("182.40");
    verify(md, times(1)).equityBars1m(eq("NVDA"), any(), any());
  }

  @Test
  void today_replicaForToday_evenWhenNothingIsPosted() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(null);
    when(reader.replicaOnOrBefore(DAY))
        .thenReturn(new WatchlistDailyReader.DatedIdeas(DAY, List.of(NVDA_CALL)));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);

    WatchlistToday.Today today = service(reader, md, MIDDAY).today("acme");

    assertThat(today.ideas()).isNull();
    assertThat(today.replica().views().get(0).status()).isEqualTo("crossed");
  }

  @Test
  void today_replicaOnlyForAnEarlierDate_isStatic_andReadsNoBars() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    WatchlistDailyReader.DatedIdeas earlier =
        new WatchlistDailyReader.DatedIdeas(DAY.minusDays(1), List.of(SPY_PUT));
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(reader.replicaOnOrBefore(DAY)).thenReturn(earlier);
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);

    WatchlistToday.Today today = service(reader, md, MIDDAY).today("acme");

    assertThat(today.replica().etDate()).isEqualTo(DAY.minusDays(1));
    assertThat(today.replica().ideas()).containsExactly(SPY_PUT);
    assertThat(today.replica().views()).isNull();
    verify(md, never()).equityBars1m(eq("SPY"), any(), any());
  }

  @Test
  void today_noReplica_isNull() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    when(reader.ideasFor(DAY)).thenReturn(null);

    assertThat(service(reader, mock(MarketDataQuoteClient.class), MIDDAY).today("acme").replica())
        .isNull();
  }

  @Test
  void today_replicaReadFails_leavesThePostedListIntact() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(reader.replicaOnOrBefore(DAY))
        .thenThrow(new IllegalStateException("relation does not exist"));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);

    WatchlistToday.Today today = service(reader, md, MIDDAY).today("acme");

    assertThat(today.ideas()).hasSize(1);
    assertThat(today.ideas().get(0).status()).isEqualTo("crossed");
    assertThat(today.replica()).isNull();
  }

  @Test
  void today_reusesBarsWithinTheCacheWindow() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);
    WatchlistToday svc = service(reader, md, MIDDAY);

    svc.today("acme");
    svc.today("acme");

    verify(md, times(1)).equityBars1m(eq("NVDA"), any(), any());
  }

  // ---------- engine outcomes ----------

  private static LegOutcome outcome(String state) {
    return new LegOutcome(
        state,
        Instant.parse("2026-10-15T14:43:00Z"),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(),
        null);
  }

  /** The replica's NVDA call: same stock and side as the posted one, its own level and strike. */
  private static final Idea NVDA_CALL_REPLICA =
      new Idea("NVDA", "C", new BigDecimal("183"), "ABOVE", new BigDecimal("180.50"));

  @Test
  void today_outcomesGoOnTheListTheEngineArmed_only() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    WatchlistLegOutcomes outcomes = mock(WatchlistLegOutcomes.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(reader.replicaOnOrBefore(DAY))
        .thenReturn(new WatchlistDailyReader.DatedIdeas(DAY, List.of(NVDA_CALL_REPLICA, SPY_PUT)));
    when(md.equityBars1m(any(), any(), any())).thenReturn(SESSION);
    when(outcomes.read("acme", DAY))
        .thenReturn(
            new Day(
                "replicated", Map.of("NVDA/C", outcome("closed"), "SPY/P", outcome("rejected"))));

    WatchlistToday.Today today = service(reader, md, outcomes, MIDDAY).today("acme");

    assertThat(today.engineList()).isEqualTo("replicated");
    assertThat(today.replica().views())
        .extracting(v -> v.outcome().state())
        .containsExactly("closed", "rejected");
    // The posted NVDA call is a different contract the engine never armed today.
    assertThat(today.ideas()).singleElement().extracting(IdeaView::outcome).isNull();
    verify(outcomes).read("acme", DAY);
  }

  @Test
  void today_postedListArmed_carriesTheOutcomes_andTheReplicaNone() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    WatchlistLegOutcomes outcomes = mock(WatchlistLegOutcomes.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL, NVDA_PUT));
    when(reader.replicaOnOrBefore(DAY))
        .thenReturn(new WatchlistDailyReader.DatedIdeas(DAY, List.of(NVDA_CALL_REPLICA)));
    when(md.equityBars1m(any(), any(), any())).thenReturn(SESSION);
    when(outcomes.read("acme", DAY))
        .thenReturn(new Day("posted", Map.of("NVDA/C", outcome("open"))));

    WatchlistToday.Today today = service(reader, md, outcomes, MIDDAY).today("acme");

    assertThat(today.engineList()).isEqualTo("posted");
    assertThat(today.ideas().get(0).outcome().state()).isEqualTo("open");
    // Matched on ticker AND side: the put has no outcome of its own.
    assertThat(today.ideas().get(1).outcome()).isNull();
    assertThat(today.replica().views()).singleElement().extracting(IdeaView::outcome).isNull();
  }

  @Test
  void today_outcomesUnreadable_isUnknown_andTheListsStayIntact() {
    WatchlistDailyReader reader = mock(WatchlistDailyReader.class);
    MarketDataQuoteClient md = mock(MarketDataQuoteClient.class);
    WatchlistLegOutcomes outcomes = mock(WatchlistLegOutcomes.class);
    when(reader.ideasFor(DAY)).thenReturn(List.of(NVDA_CALL));
    when(md.equityBars1m(eq("NVDA"), any(), any())).thenReturn(SESSION);
    when(outcomes.read(any(), any())).thenThrow(new IllegalStateException("connection refused"));

    WatchlistToday.Today today = service(reader, md, outcomes, MIDDAY).today("acme");

    assertThat(today.engineList()).isEqualTo("unknown");
    assertThat(today.ideas())
        .singleElement()
        .satisfies(
            v -> {
              assertThat(v.status()).isEqualTo("crossed");
              assertThat(v.outcome()).isNull();
            });
  }

  private static WatchlistToday service(
      WatchlistDailyReader reader, MarketDataQuoteClient md, Instant now) {
    WatchlistLegOutcomes outcomes = mock(WatchlistLegOutcomes.class);
    when(outcomes.read(any(), any())).thenReturn(new Day("none", Map.of()));
    return service(reader, md, outcomes, now);
  }

  private static WatchlistToday service(
      WatchlistDailyReader reader,
      MarketDataQuoteClient md,
      WatchlistLegOutcomes outcomes,
      Instant now) {
    return new WatchlistToday(reader, md, outcomes, Clock.fixed(now, ZoneOffset.UTC));
  }
}

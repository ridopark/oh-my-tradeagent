package com.ohmytradeagent.tdbff.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ohmytradeagent.contract.CopytradeSignalPayload;
import com.ohmytradeagent.tdbff.platform.StrategyConfigReader;
import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient;
import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient.OptionQuote;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * PLAN-2026-08-10-live-manual-bto: web-layer guards for the operator manual-entry routes. The write
 * flag is ON here so the guard paths are exercised; the dark-launch (flag off → 404) case is in
 * {@link ManualEntryDarkLaunchTest}.
 *
 * <p>The single most load-bearing assertion in this file is {@link
 * #manual_startsCopytradeSignalWorkflowWithASyntheticBtoPayload()} — it pins the synthetic payload
 * field by field. That payload IS the contract between this service and the orchestrator's entry
 * path: get {@code source} wrong and a manual entry can auto-flatten a Discord leg; get {@code
 * tail} wrong and it trips the scale-in/de-risk cue matchers; get {@code price} wrong and the
 * marketable limit is anchored on a stale number.
 */
@WebMvcTest(ManualEntryController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(TenantContext.class)
@TestPropertySource(properties = "entries.manual.write-enabled=true")
class ManualEntryControllerWebMvcTest {

  private static final String OCC = "NVDA 260821C00225000";
  private static final String CANONICAL_OCC = "NVDA  260821C00225000";

  @Autowired private MockMvc mvc;
  @MockitoBean private WorkflowClient client;
  @MockitoBean private com.ohmytradeagent.tdbff.portfolio.PortfolioCache portfolioCache;
  @MockitoBean private com.ohmytradeagent.tdbff.live.OpenOccCache openOccCache;
  @MockitoBean private MarketDataQuoteClient quotes;
  @MockitoBean private com.ohmytradeagent.tdbff.watchlist.WatchlistToday watchlistToday;
  @MockitoBean private StrategyConfigReader strategyConfigs;

  private WorkflowStub stub;

  @BeforeEach
  void setUp() {
    stub = mock(WorkflowStub.class);
    when(client.newUntypedWorkflowStub(anyString(), any(WorkflowOptions.class))).thenReturn(stub);
    when(quotes.optionQuote(anyString()))
        .thenReturn(
            new OptionQuote(
                new BigDecimal("2.30"), new BigDecimal("2.33"), new BigDecimal("2.35")));
    when(strategyConfigs.configsForTenant("acme"))
        .thenReturn(List.of(Map.of("strategy_id", "copytrade-v1")));
  }

  private static String body(String quotedAt, String quotedAsk, int qty, String strategyId) {
    return "{\"occ\":\""
        + OCC
        + "\",\"strategy_id\":\""
        + strategyId
        + "\",\"qty\":"
        + qty
        + ",\"quoted_ask\":"
        + quotedAsk
        + ",\"quoted_at\":\""
        + quotedAt
        + "\",\"idempotency_key\":\"idem-1\"}";
  }

  private static String freshBody() {
    return body(OffsetDateTime.now(ZoneOffset.UTC).toString(), "2.35", 3, "copytrade-v1");
  }

  // ---------- quote ----------

  @Test
  void quote_returnsParsedContractAndNbbo() throws Exception {
    mvc.perform(get("/api/entries/quote").param("occ", OCC).header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.occ").value(CANONICAL_OCC))
        .andExpect(jsonPath("$.underlying").value("NVDA"))
        .andExpect(jsonPath("$.expiry").value("2026-08-21"))
        .andExpect(jsonPath("$.strike").value(225))
        .andExpect(jsonPath("$.right").value("C"))
        .andExpect(jsonPath("$.bid").value(2.30))
        .andExpect(jsonPath("$.ask").value(2.35));
  }

  @Test
  void quote_malformedOcc_is400() throws Exception {
    mvc.perform(get("/api/entries/quote").param("occ", "NOTANOCC").header("X-Tenant-Id", "acme"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("invalid_occ"));
  }

  @Test
  void quote_noAsk_is503_ratherThanAHalfPopulatedConfirmStep() throws Exception {
    when(quotes.optionQuote(anyString()))
        .thenReturn(new OptionQuote(new BigDecimal("2.30"), null, null));

    mvc.perform(get("/api/entries/quote").param("occ", OCC).header("X-Tenant-Id", "acme"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("quote_unavailable"));
  }

  @Test
  void quote_missingTenantHeader_is401() throws Exception {
    mvc.perform(get("/api/entries/quote").param("occ", OCC)).andExpect(status().isUnauthorized());
  }

  // ---------- chain picker ----------

  @Test
  void chainExpirations_normalizesTheTicker_andReturnsSpotAndDates() throws Exception {
    when(quotes.optionExpirations("NVDA"))
        .thenReturn(
            new MarketDataQuoteClient.ChainExpirations(
                new BigDecimal("182.40"), List.of(java.time.LocalDate.of(2026, 10, 16))));

    mvc.perform(
            get("/api/entries/chain/expirations")
                .param("underlying", " nvda ")
                .header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.underlying").value("NVDA"))
        .andExpect(jsonPath("$.spot").value(182.40))
        .andExpect(jsonPath("$.expirations[0]").value("2026-10-16"));
    verify(quotes, never()).equityPrice(anyString());
  }

  @Test
  void chainExpirations_readFailed_is503() throws Exception {
    when(quotes.optionExpirations("NVDA")).thenReturn(null);

    mvc.perform(
            get("/api/entries/chain/expirations")
                .param("underlying", "NVDA")
                .header("X-Tenant-Id", "acme"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("chain_unavailable"));
  }

  @Test
  void chain_returnsRows_withSpot() throws Exception {
    when(quotes.optionChain("NVDA", java.time.LocalDate.of(2026, 10, 16), "P"))
        .thenReturn(
            List.of(
                new MarketDataQuoteClient.ChainRow(
                    "NVDA261016P00180000",
                    new BigDecimal("180"),
                    new BigDecimal("2.10"),
                    new BigDecimal("2.15"),
                    new BigDecimal("2.20"),
                    new BigDecimal("0.44"),
                    new BigDecimal("-0.41"),
                    1200L)));
    when(quotes.equityPrice("NVDA")).thenReturn(new BigDecimal("182.40"));

    mvc.perform(
            get("/api/entries/chain")
                .param("underlying", "NVDA")
                .param("expiration", "2026-10-16")
                .param("right", "P")
                .header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.spot").value(182.40))
        .andExpect(jsonPath("$.contracts[0].occ").value("NVDA261016P00180000"))
        .andExpect(jsonPath("$.contracts[0].ask").value(2.20))
        .andExpect(jsonPath("$.contracts[0].volume").value(1200));
  }

  @Test
  void chain_rejectsBadInput_beforeReadingMarketData() throws Exception {
    org.junit.jupiter.api.Assertions.assertAll(
        () ->
            mvc.perform(
                    get("/api/entries/chain")
                        .param("underlying", "BRK.B")
                        .param("expiration", "2026-10-16")
                        .param("right", "C")
                        .header("X-Tenant-Id", "acme"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request")),
        () ->
            mvc.perform(
                    get("/api/entries/chain")
                        .param("underlying", "NVDA")
                        .param("expiration", "2026-10-16")
                        .param("right", "X")
                        .header("X-Tenant-Id", "acme"))
                .andExpect(status().isBadRequest()),
        () ->
            mvc.perform(
                    get("/api/entries/chain")
                        .param("underlying", "NVDA")
                        .param("expiration", "10/16/2026")
                        .param("right", "C")
                        .header("X-Tenant-Id", "acme"))
                .andExpect(status().isBadRequest()));

    verify(quotes, never()).optionChain(anyString(), any(), anyString());
  }

  @Test
  void chain_readFailed_is503() throws Exception {
    when(quotes.optionChain(anyString(), any(), anyString())).thenReturn(null);

    mvc.perform(
            get("/api/entries/chain")
                .param("underlying", "NVDA")
                .param("expiration", "2026-10-16")
                .param("right", "C")
                .header("X-Tenant-Id", "acme"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("chain_unavailable"));
  }

  // ---------- watchlist ----------

  @Test
  void watchlist_returnsEachIdeaWithItsCrossing() throws Exception {
    when(watchlistToday.today("acme"))
        .thenReturn(
            new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Today(
                java.time.LocalDate.of(2026, 10, 15),
                List.of(
                    new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.IdeaView(
                        new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea(
                            "NVDA", "C", new BigDecimal("185"), "ABOVE", new BigDecimal("181.00")),
                        "crossed",
                        java.time.Instant.parse("2026-10-15T14:42:00Z"),
                        new BigDecimal("182.40"),
                        new BigDecimal("0.77"),
                        null)),
                null,
                null,
                "none"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.et_date").value("2026-10-15"))
        .andExpect(jsonPath("$.posted").value(true))
        .andExpect(jsonPath("$.engine_list").value("none"))
        .andExpect(jsonPath("$.ideas[0].outcome").value(nullValue()))
        .andExpect(jsonPath("$.ideas[0].ticker").value("NVDA"))
        .andExpect(jsonPath("$.ideas[0].right").value("C"))
        .andExpect(jsonPath("$.ideas[0].strike").value(185))
        .andExpect(jsonPath("$.ideas[0].direction").value("ABOVE"))
        .andExpect(jsonPath("$.ideas[0].level").value(181.00))
        .andExpect(jsonPath("$.ideas[0].status").value("crossed"))
        .andExpect(jsonPath("$.ideas[0].crossed_at").value("2026-10-15T14:42:00Z"))
        .andExpect(jsonPath("$.ideas[0].last").value(182.40))
        .andExpect(jsonPath("$.ideas[0].distance_pct").value(0.77))
        .andExpect(jsonPath("$.replicated_et_date").doesNotExist())
        .andExpect(jsonPath("$.replicated_ideas").doesNotExist());
  }

  @Test
  void watchlist_nothingPostedToday_isPostedFalse() throws Exception {
    when(watchlistToday.today("acme"))
        .thenReturn(
            new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Today(
                java.time.LocalDate.of(2026, 10, 15), null, null, null, "none"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.posted").value(false))
        .andExpect(jsonPath("$.ideas").isEmpty())
        .andExpect(jsonPath("$.previous_et_date").doesNotExist());
  }

  // Nothing today: the last earlier list comes back dated and SEPARATE from `ideas`, which the
  // entry picker reads as today's.
  @Test
  void watchlist_nothingPostedToday_returnsThePreviousListWithItsDate() throws Exception {
    when(watchlistToday.today("acme"))
        .thenReturn(
            new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Today(
                java.time.LocalDate.of(2026, 10, 17),
                null,
                new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.DatedIdeas(
                    java.time.LocalDate.of(2026, 10, 16),
                    List.of(
                        new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea(
                            "NVDA",
                            "C",
                            new BigDecimal("185"),
                            "ABOVE",
                            new BigDecimal("181.00")))),
                null,
                "none"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.et_date").value("2026-10-17"))
        .andExpect(jsonPath("$.posted").value(false))
        .andExpect(jsonPath("$.ideas").isEmpty())
        .andExpect(jsonPath("$.previous_et_date").value("2026-10-16"))
        .andExpect(jsonPath("$.previous_ideas[0].ticker").value("NVDA"))
        .andExpect(jsonPath("$.previous_ideas[0].level").value(181.00))
        .andExpect(jsonPath("$.previous_ideas[0].status").doesNotExist());
  }

  // Today's replicated list: dated, separate from `ideas`, with the same live status as `ideas`.
  @Test
  void watchlist_replicaForToday_carriesLiveStatus() throws Exception {
    var spyPut =
        new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea(
            "SPY", "P", new BigDecimal("580"), "BELOW", new BigDecimal("582.00"));
    when(watchlistToday.today("acme"))
        .thenReturn(
            new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Today(
                java.time.LocalDate.of(2026, 10, 15),
                List.of(),
                null,
                new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Replica(
                    java.time.LocalDate.of(2026, 10, 15),
                    List.of(spyPut),
                    List.of(
                        new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.IdeaView(
                            spyPut,
                            "waiting",
                            null,
                            new BigDecimal("583.10"),
                            new BigDecimal("0.19"),
                            null))),
                "replicated"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.ideas").isEmpty())
        .andExpect(jsonPath("$.replicated_et_date").value("2026-10-15"))
        .andExpect(jsonPath("$.replicated_ideas[0].ticker").value("SPY"))
        .andExpect(jsonPath("$.replicated_ideas[0].right").value("P"))
        .andExpect(jsonPath("$.replicated_ideas[0].strike").value(580))
        .andExpect(jsonPath("$.replicated_ideas[0].direction").value("BELOW"))
        .andExpect(jsonPath("$.replicated_ideas[0].level").value(582.00))
        .andExpect(jsonPath("$.replicated_ideas[0].status").value("waiting"))
        .andExpect(jsonPath("$.replicated_ideas[0].last").value(583.10))
        .andExpect(jsonPath("$.replicated_ideas[0].distance_pct").value(0.19));
  }

  // An earlier replicated list: dated, static rows like `previous_ideas`.
  @Test
  void watchlist_replicaOnlyForAnEarlierDate_isStaticRows() throws Exception {
    when(watchlistToday.today("acme"))
        .thenReturn(
            new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Today(
                java.time.LocalDate.of(2026, 10, 17),
                null,
                null,
                new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Replica(
                    java.time.LocalDate.of(2026, 10, 16),
                    List.of(
                        new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea(
                            "QQQ", "C", new BigDecimal("500"), "ABOVE", new BigDecimal("498.50"))),
                    null),
                "none"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.posted").value(false))
        .andExpect(jsonPath("$.ideas").isEmpty())
        .andExpect(jsonPath("$.replicated_et_date").value("2026-10-16"))
        .andExpect(jsonPath("$.replicated_ideas[0].ticker").value("QQQ"))
        .andExpect(jsonPath("$.replicated_ideas[0].level").value(498.50))
        .andExpect(jsonPath("$.replicated_ideas[0].status").doesNotExist());
  }

  // The engine's outcome per idea: codes and numbers, every key present (null when n/a), so the
  // dashboard's LegOutcome type reads one shape. 2026-12-21: AAPL stopped out, MSFT vetoed.
  @Test
  void watchlist_outcomes_areCodesAndNumbers_onTheListTheEngineArmed() throws Exception {
    var aapl =
        new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea(
            "AAPL", "C", new BigDecimal("345"), "ABOVE", new BigDecimal("341"));
    var msft =
        new com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea(
            "MSFT", "C", new BigDecimal("470"), "ABOVE", new BigDecimal("465"));
    var stopped =
        new com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.LegOutcome(
            "closed",
            java.time.Instant.parse("2026-12-21T14:42:33Z"),
            null,
            null,
            null,
            null,
            null,
            null,
            "AAPL  261224C00345000",
            37L,
            new BigDecimal("1.6"),
            new BigDecimal("1.59"),
            List.of(
                new com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.Exit(
                    "stop_loss",
                    37L,
                    new BigDecimal("1.10"),
                    java.time.Instant.parse("2026-12-21T14:53:03Z"))),
            new BigDecimal("-30.82"));
    var vetoed =
        new com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.LegOutcome(
            "rejected",
            java.time.Instant.parse("2026-12-21T15:19:48Z"),
            "entry_veto",
            "spread_too_wide",
            null,
            new BigDecimal("3.05"),
            new BigDecimal("3.5"),
            null,
            null,
            null,
            null,
            null,
            List.of(),
            null);
    when(watchlistToday.today("acme"))
        .thenReturn(
            new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Today(
                java.time.LocalDate.of(2026, 12, 21),
                List.of(),
                null,
                new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.Replica(
                    java.time.LocalDate.of(2026, 12, 21),
                    List.of(aapl, msft),
                    List.of(
                        new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.IdeaView(
                            aapl, "crossed", null, null, null, stopped),
                        new com.ohmytradeagent.tdbff.watchlist.WatchlistToday.IdeaView(
                            msft, "crossed", null, null, null, vetoed))),
                "replicated"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.engine_list").value("replicated"))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.state").value("closed"))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.at").value("2026-12-21T14:42:33Z"))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.reason").value(nullValue()))
        .andExpect(
            jsonPath("$.replicated_ideas[0].outcome.option_symbol").value("AAPL  261224C00345000"))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.qty").value(37))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.limit_price").value(1.6))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.entry_price").value(1.59))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.exits[0].rule").value("stop_loss"))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.exits[0].qty").value(37))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.exits[0].price").value(1.10))
        .andExpect(
            jsonPath("$.replicated_ideas[0].outcome.exits[0].at").value("2026-12-21T14:53:03Z"))
        .andExpect(jsonPath("$.replicated_ideas[0].outcome.result_pct").value(-30.82))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.state").value("rejected"))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.reason").value("entry_veto"))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.detail").value("spread_too_wide"))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.reason_code").value(nullValue()))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.bid").value(3.05))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.ask").value(3.5))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.tick").value(nullValue()))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.qty").value(nullValue()))
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.exits").isEmpty())
        .andExpect(jsonPath("$.replicated_ideas[1].outcome.result_pct").value(nullValue()));
  }

  @Test
  void watchlist_unreadable_is503_notAnEmptyList() throws Exception {
    when(watchlistToday.today("acme")).thenThrow(new RuntimeException("db down"));

    mvc.perform(get("/api/entries/watchlist").header("X-Tenant-Id", "acme"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("watchlist_unavailable"));
  }

  // ---------- manual entry ----------

  @Test
  void manual_startsCopytradeSignalWorkflowWithASyntheticBtoPayload() throws Exception {
    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .header("X-Operator-Id", "ridopark@gmail.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(freshBody()))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.signal_id").value("manual:idem-1"))
        .andExpect(jsonPath("$.workflow_id").value("t-acme/s-copytrade-v1/sig/manual:idem-1"))
        .andExpect(jsonPath("$.anchor_ask").value(2.35));

    ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
    verify(stub).start(payloadCaptor.capture());
    CopytradeSignalPayload p = (CopytradeSignalPayload) payloadCaptor.getValue();

    assertThat(p.getAction()).isEqualTo(CopytradeSignalPayload.Action.BTO);
    assertThat(p.getTenantId()).isEqualTo("acme");
    assertThat(p.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(p.getSignalId()).isEqualTo("manual:idem-1");
    assertThat(p.getTicker()).isEqualTo("NVDA");
    assertThat(p.getExpiry()).hasToString("2026-08-21");
    assertThat(p.getStrike()).isEqualByComparingTo("225");
    assertThat(p.getRight()).isEqualTo(CopytradeSignalPayload.Right.C);
    // The anchor is the FRESH ask, which BtoPricing turns into the marketable limit.
    assertThat(p.getPrice()).isEqualByComparingTo("2.35");
    // source=manual is what suppresses the edited-signal supersede downstream.
    assertThat(p.getSource()).isEqualTo(CopytradeSignalPayload.Source.MANUAL);
    assertThat(p.getQtyOverride()).isEqualTo(3L);
    // EMPTY tail: a non-empty one feeds the scale-in / de-risk cue matchers.
    assertThat(p.getTail()).isEmpty();
    // Operator attribution flows into the author + raw_line for the audit trail.
    assertThat(p.getAuthor()).isEqualTo("tenant:acme:ridopark@gmail.com");
    assertThat(p.getRawLine()).contains("MANUAL BTO", CANONICAL_OCC, "qty=3");
  }

  @Test
  void manual_withoutOperatorHeader_attributesToTheTenant() throws Exception {
    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(freshBody()))
        .andExpect(status().isAccepted());

    ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
    verify(stub).start(captor.capture());
    assertThat(((CopytradeSignalPayload) captor.getValue()).getAuthor()).isEqualTo("tenant:acme");
  }

  @Test
  void manual_unknownStrategy_is403AndStartsNothing() throws Exception {
    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    body(
                        OffsetDateTime.now(ZoneOffset.UTC).toString(),
                        "2.35",
                        3,
                        "someone-elses-strategy")))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("unknown_strategy"));

    verify(stub, never()).start(any());
  }

  @Test
  void manual_staleQuote_is409AndStartsNothing() throws Exception {
    String old = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5).toString();

    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(old, "2.35", 3, "copytrade-v1")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("quote_stale"));

    verify(stub, never()).start(any());
  }

  @Test
  void manual_askRanAwayFromTheConfirmedPrice_is409AndStartsNothing() throws Exception {
    // Operator confirmed 2.00; the market is now 2.35 — a 17.5% gap, past the 10% tolerance.
    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    body(OffsetDateTime.now(ZoneOffset.UTC).toString(), "2.00", 3, "copytrade-v1")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("quote_moved"))
        .andExpect(jsonPath("$.confirmed_ask").value(2.00))
        .andExpect(jsonPath("$.current_ask").value(2.35));

    verify(stub, never()).start(any());
  }

  @Test
  void manual_askMovedDown_stillFillsBecauseThatIsABetterBuy() throws Exception {
    // Confirmed 3.00, market now 2.35. A cheaper ask is never a reason to refuse a BUY.
    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    body(OffsetDateTime.now(ZoneOffset.UTC).toString(), "3.00", 3, "copytrade-v1")))
        .andExpect(status().isAccepted());

    ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
    verify(stub).start(captor.capture());
    // …and the anchor is the CURRENT ask, not the confirmed one.
    assertThat(((CopytradeSignalPayload) captor.getValue()).getPrice())
        .isEqualByComparingTo("2.35");
  }

  @Test
  void manual_quoteUnavailableAtSubmit_is503AndStartsNothing() throws Exception {
    when(quotes.optionQuote(anyString())).thenReturn(null);

    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(freshBody()))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.error").value("quote_unavailable"));

    verify(stub, never()).start(any());
  }

  @Test
  void manual_duplicateSubmission_is409() throws Exception {
    // The dedupe that stops a double-click opening a SECOND real-money position.
    org.mockito.Mockito.doThrow(
            new WorkflowExecutionAlreadyStarted(
                io.temporal.api.common.v1.WorkflowExecution.newBuilder()
                    .setWorkflowId("t-acme/s-copytrade-v1/sig/manual:idem-1")
                    .build(),
                "CopytradeSignalWorkflow",
                null))
        .when(stub)
        .start(any());

    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(freshBody()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("duplicate_submission"));
  }

  @Test
  void manual_missingTenantHeader_is401AndStartsNothing() throws Exception {
    mvc.perform(
            post("/api/entries/manual")
                .contentType(MediaType.APPLICATION_JSON)
                .content(freshBody()))
        .andExpect(status().isUnauthorized());

    verify(stub, never()).start(any());
  }

  @Test
  void manual_qtyBelowOne_is400() throws Exception {
    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    body(OffsetDateTime.now(ZoneOffset.UTC).toString(), "2.35", 0, "copytrade-v1")))
        .andExpect(status().isBadRequest());

    verify(stub, never()).start(any());
  }

  @Test
  void manual_malformedOcc_is400AndStartsNothing() throws Exception {
    String malformed =
        "{\"occ\":\"NOTANOCC\",\"strategy_id\":\"copytrade-v1\",\"qty\":3,"
            + "\"quoted_ask\":2.35,\"quoted_at\":\""
            + OffsetDateTime.now(ZoneOffset.UTC)
            + "\",\"idempotency_key\":\"idem-1\"}";

    mvc.perform(
            post("/api/entries/manual")
                .header("X-Tenant-Id", "acme")
                .contentType(MediaType.APPLICATION_JSON)
                .content(malformed))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("invalid_occ"));

    verify(stub, never()).start(any());
  }
}

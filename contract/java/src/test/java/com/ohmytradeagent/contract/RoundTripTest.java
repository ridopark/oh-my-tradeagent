package com.ohmytradeagent.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Round-trip sanity test for the generated DTOs.
 *
 * <p>Fixture JSON files in contract/schemas/fixtures/ are the source of truth. This test asserts
 * the generated Java DTOs deserialize them losslessly and serialize back to a JSON document that
 * structurally matches the fixture. The same fixtures get round-tripped through the Python pydantic
 * models in a separate test; together they catch cross-language contract drift.
 */
class RoundTripTest {

  private static final Path FIXTURES = Path.of("../fixtures").toAbsolutePath();

  private final ObjectMapper mapper =
      new ObjectMapper()
          .registerModule(new JavaTimeModule())
          .findAndRegisterModules()
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

  @Test
  void strategyConfigCreateRequest_accountCap_roundTrips() throws Exception {
    // PLAN-2026-08-05: optional account_daily_loss_pct on the create request round-trips + is opt.
    StrategyConfigCreateRequest req = new StrategyConfigCreateRequest();
    req.setSchemaVersion(1L);
    req.setTenantId("new_tenant");
    req.setStrategyId("copytrade-v1");
    req.setOperatorId("op");
    req.setConfig(new StrategyConfig());
    req.setAccountDailyLossPct(new BigDecimal("0.20"));

    StrategyConfigCreateRequest back =
        mapper.readValue(mapper.writeValueAsString(req), StrategyConfigCreateRequest.class);
    assertThat(back.getAccountDailyLossPct()).isEqualByComparingTo("0.20");

    // Absent → null (optional).
    StrategyConfigCreateRequest noCap =
        mapper.readValue(
            "{\"schema_version\":1,\"tenant_id\":\"t\",\"strategy_id\":\"s\","
                + "\"operator_id\":\"op\",\"config\":{}}",
            StrategyConfigCreateRequest.class);
    assertThat(noCap.getAccountDailyLossPct()).isNull();
  }

  @Test
  void copytradeSignalPayload_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("copytrade-signal-payload-bto.json"));

    CopytradeSignalPayload deserialized = mapper.readValue(json, CopytradeSignalPayload.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(deserialized.getSignalId()).isEqualTo("1234567890123456789:0");
    assertThat(deserialized.getAction()).isEqualTo(CopytradeSignalPayload.Action.BTO);
    assertThat(deserialized.getTicker()).isEqualTo("NVDA");
    assertThat(deserialized.getRight()).isEqualTo(CopytradeSignalPayload.Right.C);

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void copytradeDeriskPayload_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("copytrade-derisk-payload.json"));

    CopytradeDeriskPayload deserialized = mapper.readValue(json, CopytradeDeriskPayload.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(deserialized.getAuthor()).isEqualTo("TradingTheTrend");
    assertThat(deserialized.getTicker()).isEqualTo("INTC");
    assertThat(deserialized.getRight()).isEqualTo(CopytradeDeriskPayload.Right.C);
    assertThat(deserialized.getTargetBtoSignalId()).isEqualTo("1234567890123456789:0");
    assertThat(deserialized.getTargetEntryPremium().doubleValue()).isEqualTo(1.34);
    assertThat(deserialized.getMatchedCue()).isEqualTo("0 or hero");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void copytradeDeriskPayload_requiredOnly_optionalsAbsent() throws Exception {
    // Attribution can resolve a target without a peak seed or matched-cue label, so the optional
    // target_entry_premium / matched_cue must be omissible and default to null.
    String json =
        "{\"schema_version\":1,\"tenant_id\":\"dev\",\"strategy_id\":\"copytrade-v1\","
            + "\"signal_id\":\"m2:derisk\",\"message_id\":\"m2\",\"author\":\"TradingTheTrend\","
            + "\"posted_at\":\"2026-07-31T17:56:00Z\",\"ticker\":\"INTC\",\"expiry\":\"2026-08-03\","
            + "\"strike\":95.0,\"right\":\"C\",\"target_bto_signal_id\":\"m1:0\","
            + "\"raw_line\":\"0 or hero\"}";

    CopytradeDeriskPayload deserialized = mapper.readValue(json, CopytradeDeriskPayload.class);

    assertThat(deserialized.getTargetEntryPremium()).isNull();
    assertThat(deserialized.getMatchedCue()).isNull();

    String reserialized = mapper.writeValueAsString(deserialized);
    assertThat(mapper.readTree(reserialized)).isEqualTo(mapper.readTree(json));
  }

  @Test
  void auditEvent_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("audit-event.json"));

    AuditEvent deserialized = mapper.readValue(json, AuditEvent.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getKind()).isEqualTo("SignalReceived");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void partialExitRequest_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("partial-exit-request.json"));

    PartialExitRequest deserialized = mapper.readValue(json, PartialExitRequest.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(deserialized.getFraction().doubleValue()).isEqualTo(0.5);
    assertThat(deserialized.getReason()).isEqualTo("stc_signal");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void premiumTick_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("premium-tick.json"));

    PremiumTick deserialized = mapper.readValue(json, PremiumTick.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getContractSymbol()).isEqualTo("NVDA  260516C00140000");
    assertThat(deserialized.getPremium().doubleValue()).isEqualTo(2.95);

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void armChandelierPayload_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("arm-chandelier-payload.json"));

    ArmChandelierPayload deserialized = mapper.readValue(json, ArmChandelierPayload.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getPeakPremium().doubleValue()).isEqualTo(2.85);
    assertThat(deserialized.getGivebackPct().doubleValue()).isEqualTo(0.15);

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void subscribePremiumRequest_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("subscribe-premium-request.json"));

    SubscribePremiumRequest deserialized = mapper.readValue(json, SubscribePremiumRequest.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getContractSymbol()).isEqualTo("NVDA  260516C00140000");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void subscribePremiumResult_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("subscribe-premium-result.json"));

    SubscribePremiumResult deserialized = mapper.readValue(json, SubscribePremiumResult.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getSubscriptionId()).isEqualTo("sub-7f3b1d40");
    assertThat(deserialized.getStatus()).isEqualTo(SubscribePremiumResult.Status.SUBSCRIBED);

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void getOptionQuoteRequest_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("get-option-quote-request.json"));

    GetOptionQuoteRequest deserialized = mapper.readValue(json, GetOptionQuoteRequest.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(deserialized.getContractSymbol()).isEqualTo("NVDA  260516C00140000");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void optionQuoteResult_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("option-quote-result.json"));

    OptionQuoteResult deserialized = mapper.readValue(json, OptionQuoteResult.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getContractSymbol()).isEqualTo("NVDA  260516C00140000");
    assertThat(deserialized.getBid().doubleValue()).isEqualTo(2.90);
    assertThat(deserialized.getMid().doubleValue()).isEqualTo(2.95);
    assertThat(deserialized.getAsk().doubleValue()).isEqualTo(3.00);
    assertThat(deserialized.getStatus()).isEqualTo(OptionQuoteResult.Status.OK);

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void getEquityQuoteRequest_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("get-equity-quote-request.json"));

    GetEquityQuoteRequest deserialized = mapper.readValue(json, GetEquityQuoteRequest.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("staging_paper");
    assertThat(deserialized.getStrategyId()).isEqualTo("watchlist-trigger-v1");
    assertThat(deserialized.getTicker()).isEqualTo("SPY");

    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(mapper.writeValueAsString(deserialized));
    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void equityQuoteResult_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("equity-quote-result.json"));

    EquityQuoteResult deserialized = mapper.readValue(json, EquityQuoteResult.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTicker()).isEqualTo("SPY");
    assertThat(deserialized.getBid()).isEqualByComparingTo("730.36");
    assertThat(deserialized.getAsk()).isEqualByComparingTo("730.37");
    assertThat(deserialized.getQuotedAt().toString()).isEqualTo("2026-12-21T18:20:32Z");
    assertThat(deserialized.getStatus()).isEqualTo(EquityQuoteResult.Status.OK);
    assertThat(deserialized.getError()).isNull();

    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(mapper.writeValueAsString(deserialized));
    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void watchlistMirrorPayload_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("watchlist-mirror-payload.json"));

    WatchlistMirrorPayload deserialized = mapper.readValue(json, WatchlistMirrorPayload.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(deserialized.getEtDate().toString()).isEqualTo("2026-06-03");
    assertThat(deserialized.getAuthor()).isEqualTo("TradingTheTrend");
    assertThat(deserialized.getSourceMessageId()).isEqualTo("1234567890123456789");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void preTradeCheckRequest_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("pre-trade-check-request.json"));

    PreTradeCheckRequest deserialized = mapper.readValue(json, PreTradeCheckRequest.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    assertThat(deserialized.getBrokerTarget()).isEqualTo(PreTradeCheckRequest.BrokerTarget.PAPER);
    assertThat(deserialized.getSide()).isEqualTo(PreTradeCheckRequest.Side.BUY);
    assertThat(deserialized.getQty()).isEqualTo(1L);

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void brokerCredentialAuditRequest_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("broker-credential-audit-request.json"));

    BrokerCredentialAuditRequest deserialized =
        mapper.readValue(json, BrokerCredentialAuditRequest.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getProvider()).isEqualTo("alpaca");
    assertThat(deserialized.getChangeType())
        .isEqualTo(BrokerCredentialAuditRequest.ChangeType.ROTATE);
    assertThat(deserialized.getOutcome()).isEqualTo(BrokerCredentialAuditRequest.Outcome.SAVED);
    assertThat(deserialized.getBrokerAccountId()).isEqualTo("PA3FKGPFYPLH");
    assertThat(deserialized.getCredentialVersion()).isEqualTo(2L);
    assertThat(deserialized.getKekVersion()).isEqualTo(1L);
    assertThat(deserialized.getCorrelationId()).isEqualTo("req-7f3b1d40");

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void preTradeCheckResult_roundTrips() throws Exception {
    String json = Files.readString(FIXTURES.resolve("pre-trade-check-result.json"));

    PreTradeCheckResult deserialized = mapper.readValue(json, PreTradeCheckResult.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getAllowed()).isTrue();
    assertThat(deserialized.getPdtStatus()).isEqualTo(PreTradeCheckResult.PdtStatus.OK);
    assertThat(deserialized.getMarginSufficient()).isTrue();

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void strategyConfig_roundTrips_andCapitalSourceDefaultsToStatic() throws Exception {
    String json = Files.readString(FIXTURES.resolve("strategy-config-copytrade-v1.json"));

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);

    assertThat(deserialized.getSchemaVersion()).isEqualTo(1L);
    assertThat(deserialized.getTenantId()).isEqualTo("dev");
    assertThat(deserialized.getStrategyId()).isEqualTo("copytrade-v1");
    // dynamic-account-cash-sizing: the fixture sets capital_source=static explicitly.
    assertThat(deserialized.getCapitalSource()).isEqualTo(StrategyConfig.CapitalSource.STATIC);
    // Phase 0 watchlist-trigger fields: the fixture carries their defaults explicitly.
    assertThat(deserialized.getEntryMode()).isEqualTo(StrategyConfig.EntryMode.BREAKOUT);
    assertThat(deserialized.getEnabled()).isTrue();

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode original = mapper.readTree(json);
    JsonNode roundTripped = mapper.readTree(reserialized);

    assertThat(roundTripped).isEqualTo(original);
  }

  @Test
  void strategyConfig_absentCapitalSource_defaultsToStatic() throws Exception {
    // Back-compat: a config with NO capital_source key deserializes to STATIC (the generated DTO's
    // default-initialized value), preserving today's behavior for every existing strategy.
    String json =
        "{\"schema_version\":1,\"tenant_id\":\"dev\",\"strategy_id\":\"copytrade-v1\","
            + "\"broker_target\":\"alpaca-paper\",\"author_whitelist\":[\"a\"],"
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":5,"
            + "\"capital_weight\":0.2,\"min_contracts\":1,\"max_contracts\":5}";

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);

    assertThat(deserialized.getCapitalSource()).isEqualTo(StrategyConfig.CapitalSource.STATIC);
  }

  @Test
  void strategyConfig_accountCash_roundTrips() throws Exception {
    String json =
        "{\"schema_version\":1,\"tenant_id\":\"dev\",\"strategy_id\":\"copytrade-v1\","
            + "\"broker_target\":\"alpaca-live\",\"author_whitelist\":[\"a\"],"
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":5,"
            + "\"capital_weight\":0.2,\"capital_source\":\"account_cash\","
            + "\"min_contracts\":1,\"max_contracts\":5}";

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);
    assertThat(deserialized.getCapitalSource())
        .isEqualTo(StrategyConfig.CapitalSource.ACCOUNT_CASH);

    String reserialized = mapper.writeValueAsString(deserialized);
    assertThat(mapper.readTree(reserialized).get("capital_source").asText())
        .isEqualTo("account_cash");
  }

  @Test
  void strategyConfig_condorFields_roundTrip() throws Exception {
    // PLAN-2026-10-05 gated-condor Phase 1: the seven optional condor fields.
    String json =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\",\"strategy_id\":\"gated_condor\","
            + "\"broker_target\":\"alpaca-paper\","
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":1,"
            + "\"capital_weight\":1000,\"min_contracts\":1,\"max_contracts\":1,"
            + "\"condor_entry_et\":\"14:00\",\"condor_short_offset_pct\":0.0015,"
            + "\"condor_wing_offset_pct\":0.006,\"richness_gate_lookback_days\":60,"
            + "\"richness_gate_min_quantile\":0.5,\"condor_skip_event_days\":true,"
            + "\"condor_hold_to_settle\":true}";

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);
    assertThat(deserialized.getCondorEntryEt()).isEqualTo("14:00");
    assertThat(deserialized.getCondorShortOffsetPct()).isEqualByComparingTo("0.0015");
    assertThat(deserialized.getCondorWingOffsetPct()).isEqualByComparingTo("0.006");
    assertThat(deserialized.getRichnessGateLookbackDays()).isEqualTo(60L);
    assertThat(deserialized.getRichnessGateMinQuantile()).isEqualByComparingTo("0.5");
    assertThat(deserialized.getCondorSkipEventDays()).isTrue();
    assertThat(deserialized.getCondorHoldToSettle()).isTrue();

    String reserialized = mapper.writeValueAsString(deserialized);
    JsonNode reread = mapper.readTree(reserialized);
    for (String field :
        new String[] {
          "condor_entry_et",
          "condor_short_offset_pct",
          "condor_wing_offset_pct",
          "richness_gate_lookback_days",
          "richness_gate_min_quantile",
          "condor_skip_event_days",
          "condor_hold_to_settle"
        }) {
      assertThat(reread.get(field)).as(field).isEqualTo(mapper.readTree(json).get(field));
    }
  }

  @Test
  void strategyConfig_condorFieldsAbsent_areNull() throws Exception {
    // Absent = fully dark: every existing strategy row deserializes with all condor fields null.
    String json = Files.readString(FIXTURES.resolve("strategy-config-copytrade-v1.json"));

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);

    assertThat(deserialized.getCondorEntryEt()).isNull();
    assertThat(deserialized.getCondorShortOffsetPct()).isNull();
    assertThat(deserialized.getCondorWingOffsetPct()).isNull();
    assertThat(deserialized.getRichnessGateLookbackDays()).isNull();
    assertThat(deserialized.getRichnessGateMinQuantile()).isNull();
    assertThat(deserialized.getCondorSkipEventDays()).isNull();
    assertThat(deserialized.getCondorHoldToSettle()).isNull();
  }

  @Test
  void strategyConfig_bounceEntryEt_roundTrip() throws Exception {
    // PLAN-2026-12-23 Closing Bell Bounce Phase 1: bounce_entry_et optional field.
    String json =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\",\"strategy_id\":\"bounce_v1\","
            + "\"broker_target\":\"alpaca-paper\","
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":1,"
            + "\"capital_weight\":1000,\"min_contracts\":1,\"max_contracts\":10,"
            + "\"bounce_entry_et\":\"15:55\"}";

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);
    assertThat(deserialized.getBounceEntryEt()).isEqualTo("15:55");

    String reserialized = mapper.writeValueAsString(deserialized);
    assertThat(mapper.readTree(reserialized).get("bounce_entry_et"))
        .isEqualTo(mapper.readTree(json).get("bounce_entry_et"));
  }

  @Test
  void strategyConfig_bounceEntryEtAbsent_isNull() throws Exception {
    // Absent = fully dark: every existing strategy row deserializes with bounce_entry_et null.
    String json = Files.readString(FIXTURES.resolve("strategy-config-copytrade-v1.json"));

    StrategyConfig deserialized = mapper.readValue(json, StrategyConfig.class);

    assertThat(deserialized.getBounceEntryEt()).isNull();
  }

  @Test
  void strategyConfig_bouncePlaceOrders_roundTrip() throws Exception {
    // PLAN-2026-12-24 Closing Bell Bounce Phase 3: bounce_place_orders optional boolean field.
    String withTrue =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\",\"strategy_id\":\"bounce_v1\","
            + "\"broker_target\":\"alpaca-paper\","
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":2,"
            + "\"capital_weight\":0.08,\"min_contracts\":1,\"max_contracts\":100,"
            + "\"bounce_entry_et\":\"15:55\",\"bounce_place_orders\":true}";

    StrategyConfig withOrders = mapper.readValue(withTrue, StrategyConfig.class);
    assertThat(withOrders.getBouncePlaceOrders()).isTrue();

    String reserialized = mapper.writeValueAsString(withOrders);
    assertThat(mapper.readTree(reserialized).get("bounce_place_orders").asBoolean()).isTrue();

    // Absent -> null: existing strategy rows without the field remain unaffected (record-only).
    String withoutField =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\",\"strategy_id\":\"bounce_v1\","
            + "\"broker_target\":\"alpaca-paper\","
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":2,"
            + "\"capital_weight\":0.08,\"min_contracts\":1,\"max_contracts\":100,"
            + "\"bounce_entry_et\":\"15:55\"}";
    StrategyConfig noOrders = mapper.readValue(withoutField, StrategyConfig.class);
    assertThat(noOrders.getBouncePlaceOrders()).isNull();
  }

  @Test
  void copytradeSignalPayload_manualEntryFields_roundTrip() throws Exception {
    // PLAN-2026-08-10-live-manual-bto: the /live manual BTO is a synthetic CopytradeSignalPayload,
    // distinguished from a sidecar-emitted one by source=manual + an operator qty_override.
    String base = Files.readString(FIXTURES.resolve("copytrade-signal-payload-bto.json"));
    JsonNode enriched =
        ((com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(base))
            .put("source", "manual")
            .put("qty_override", 3);

    CopytradeSignalPayload manual =
        mapper.readValue(mapper.writeValueAsString(enriched), CopytradeSignalPayload.class);

    assertThat(manual.getSource()).isEqualTo(CopytradeSignalPayload.Source.MANUAL);
    assertThat(manual.getQtyOverride()).isEqualTo(3L);
    assertThat(mapper.readTree(mapper.writeValueAsString(manual))).isEqualTo(enriched);
  }

  @Test
  void copytradeSignalPayload_manualEntryFields_absentAreNull() throws Exception {
    // The ship-order gate depends on this: every sidecar-emitted signal omits both fields, so they
    // MUST deserialize to null (not a default) and MUST NOT be emitted on re-serialization —
    // otherwise the orchestrator's manual-entry branches would fire on ordinary Discord signals.
    String json = Files.readString(FIXTURES.resolve("copytrade-signal-payload-bto.json"));

    CopytradeSignalPayload deserialized = mapper.readValue(json, CopytradeSignalPayload.class);

    assertThat(deserialized.getSource()).isNull();
    assertThat(deserialized.getQtyOverride()).isNull();
    assertThat(mapper.readTree(mapper.writeValueAsString(deserialized)))
        .isEqualTo(mapper.readTree(json));
  }

  @Test
  void strategyConfig_nextSessionExitEt_roundTrips() throws Exception {
    // PLAN-2026-12-23 closing-bell-bounce: next_session_exit_et on StrategyConfig is optional;
    // when set it deserializes correctly and serializes back; when absent it deserializes to null.
    String withField =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\","
            + "\"strategy_id\":\"closing-bell-bounce-v1\","
            + "\"broker_target\":\"alpaca-paper\","
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":2,"
            + "\"capital_weight\":0.08,\"min_contracts\":1,\"max_contracts\":100,"
            + "\"next_session_exit_et\":\"09:45\"}";

    StrategyConfig withEt = mapper.readValue(withField, StrategyConfig.class);
    assertThat(withEt.getNextSessionExitEt()).isEqualTo("09:45");
    assertThat(mapper.readTree(mapper.writeValueAsString(withEt)).get("next_session_exit_et"))
        .isEqualTo(mapper.readTree("\"09:45\""));

    // Absent -> null (opt-in field, legacy configs unaffected).
    String withoutField =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\","
            + "\"strategy_id\":\"closing-bell-bounce-v1\","
            + "\"broker_target\":\"alpaca-paper\","
            + "\"max_signal_age_bto_secs\":30,\"max_signal_age_stc_secs\":60,\"max_positions\":2,"
            + "\"capital_weight\":0.08,\"min_contracts\":1,\"max_contracts\":100}";
    StrategyConfig noEt = mapper.readValue(withoutField, StrategyConfig.class);
    assertThat(noEt.getNextSessionExitEt()).isNull();
  }

  @Test
  void positionWorkflowInput_scheduledExitAt_roundTrips() throws Exception {
    // PLAN-2026-12-23 closing-bell-bounce: scheduled_exit_at on PositionWorkflowInput is optional;
    // when set it deserializes correctly and serializes back; when absent it deserializes to null.
    String withField =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\","
            + "\"strategy_id\":\"closing-bell-bounce-v1\","
            + "\"entry_signal_id\":\"sig-1\",\"contract_symbol\":\"SPY251219C00590000\","
            + "\"qty\":1,\"entry_premium\":1.50,"
            + "\"scheduled_exit_at\":\"2026-12-22T14:45:00Z\"}";

    PositionWorkflowInput withExit = mapper.readValue(withField, PositionWorkflowInput.class);
    assertThat(withExit.getScheduledExitAt()).isEqualTo("2026-12-22T14:45:00Z");
    assertThat(
            mapper.readTree(mapper.writeValueAsString(withExit)).get("scheduled_exit_at").asText())
        .isEqualTo("2026-12-22T14:45:00Z");

    // Absent -> null (legacy inputs replay unchanged).
    String withoutField =
        "{\"schema_version\":1,\"tenant_id\":\"staging_paper\","
            + "\"strategy_id\":\"closing-bell-bounce-v1\","
            + "\"entry_signal_id\":\"sig-1\",\"contract_symbol\":\"SPY251219C00590000\","
            + "\"qty\":1,\"entry_premium\":1.50}";
    PositionWorkflowInput noExit = mapper.readValue(withoutField, PositionWorkflowInput.class);
    assertThat(noExit.getScheduledExitAt()).isNull();
  }

  @Test
  void copytradeEntryStatus_roundTrips() throws Exception {
    // Required-only: the transient PENDING a query sees before any gate has resolved.
    CopytradeEntryStatus pending =
        mapper.readValue(
            "{\"schema_version\":1,\"state\":\"PENDING\"}", CopytradeEntryStatus.class);
    assertThat(pending.getState()).isEqualTo(CopytradeEntryStatus.State.PENDING);
    assertThat(pending.getReasonCode()).isNull();
    assertThat(pending.getContracts()).isNull();

    // Terminal REJECTED carries the gate that refused the entry — the whole point of the Query.
    String rejected =
        "{\"schema_version\":1,\"state\":\"REJECTED\",\"reason_code\":\"NOTIONAL_CAP_EXCEEDED\","
            + "\"reason_detail\":\"manual_qty_exceeds_headroom requested=10 headroom=2\","
            + "\"option_symbol\":\"NVDA  260821C00225000\"}";
    CopytradeEntryStatus deserialized = mapper.readValue(rejected, CopytradeEntryStatus.class);
    assertThat(deserialized.getState()).isEqualTo(CopytradeEntryStatus.State.REJECTED);
    assertThat(deserialized.getReasonCode()).isEqualTo("NOTIONAL_CAP_EXCEEDED");
    assertThat(mapper.readTree(mapper.writeValueAsString(deserialized)))
        .isEqualTo(mapper.readTree(rejected));

    // Terminal FILLED carries the broker's fill economics.
    String filled =
        "{\"schema_version\":1,\"state\":\"FILLED\",\"option_symbol\":\"NVDA  260821C00225000\","
            + "\"contracts\":3,\"broker_order_id\":\"bo-1\",\"filled_qty\":3,"
            + "\"avg_fill_price\":2.34}";
    CopytradeEntryStatus fill = mapper.readValue(filled, CopytradeEntryStatus.class);
    assertThat(fill.getState()).isEqualTo(CopytradeEntryStatus.State.FILLED);
    assertThat(fill.getContracts()).isEqualTo(3L);
    assertThat(fill.getFilledQty()).isEqualTo(3L);
    assertThat(fill.getAvgFillPrice()).isEqualByComparingTo("2.34");
    assertThat(mapper.readTree(mapper.writeValueAsString(fill))).isEqualTo(mapper.readTree(filled));
  }
}

package com.ohmytradeagent.tdbff.bounce;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ohmytradeagent.tdbff.web.TenantContext;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Web-layer test for {@link BounceController}: guards the tenant-header contract and the response
 * shape documented in the controller javadoc.
 */
@WebMvcTest(BounceController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(TenantContext.class)
class BounceControllerWebMvcTest {

  @Autowired private MockMvc mvc;

  @MockitoBean private BounceService bounceService;

  @Test
  void missingTenantHeaderIs401() throws Exception {
    mvc.perform(get("/api/bounce")).andExpect(status().isUnauthorized());
  }

  @Test
  void emptyStrategiesReturnsOkWithEmptyList() throws Exception {
    when(bounceService.bounce(eq("staging_paper"), any()))
        .thenReturn(new BounceReader.StrategyResult("ok", List.of()));

    mvc.perform(get("/api/bounce").header("X-Tenant-Id", "staging_paper"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tenant_id").value("staging_paper"))
        .andExpect(jsonPath("$.strategies").isArray())
        .andExpect(jsonPath("$.strategies").isEmpty());
  }

  @Test
  void returnsTodayDecisionAndOpenAndHistory() throws Exception {
    BounceReader.EntryState entryState =
        new BounceReader.EntryState(
            "filled",
            null,
            null,
            66L,
            new BigDecimal("1.20"),
            new BigDecimal("1.21"),
            "2026-12-29T14:45:00Z",
            "2026-12-24T20:55:03Z");
    BounceReader.FundRow fund =
        new BounceReader.FundRow(
            "SPY",
            "C",
            null,
            new BigDecimal("581.0"),
            new BigDecimal("579.0"),
            new BigDecimal("0.35"),
            new BigDecimal("580.0"),
            new BigDecimal("14.5"),
            new BigDecimal("1.0"),
            "full",
            "SPY   261231C00580000",
            new BigDecimal("1.15"),
            new BigDecimal("1.25"),
            "2026-12-31",
            null,
            "C",
            null,
            null,
            entryState);
    BounceReader.OpenLot open =
        new BounceReader.OpenLot(
            "t-staging_paper/s-closing-bell-bounce-v1/pos/SPY   261231C00580000/bounce/2026-12-23/SPY",
            "SPY   261231C00580000",
            66L,
            new BigDecimal("1.21"),
            "2026-12-24T14:45:00Z");
    BounceReader.HistoryRow history =
        new BounceReader.HistoryRow(
            "2026-12-23",
            "SPY",
            "SPY   261231C00580000",
            new BigDecimal("1.20"),
            new BigDecimal("1.35"),
            new BigDecimal("0.1250"),
            null,
            null,
            null,
            "untraded");
    BounceReader.StrategyEntry entry =
        new BounceReader.StrategyEntry(
            "closing-bell-bounce-v1",
            "2026-12-24",
            "ok",
            null,
            List.of(fund),
            List.of(open),
            "ok",
            List.of(history));

    when(bounceService.bounce(eq("staging_paper"), any()))
        .thenReturn(new BounceReader.StrategyResult("ok", List.of(entry)));

    mvc.perform(get("/api/bounce").header("X-Tenant-Id", "staging_paper"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tenant_id").value("staging_paper"))
        .andExpect(jsonPath("$.strategies[0].strategy_id").value("closing-bell-bounce-v1"))
        .andExpect(jsonPath("$.strategies[0].et_date").value("2026-12-24"))
        .andExpect(jsonPath("$.strategies[0].status").value("ok"))
        .andExpect(jsonPath("$.strategies[0].open_status").value("ok"))
        .andExpect(jsonPath("$.strategies[0].funds[0].symbol").value("SPY"))
        .andExpect(jsonPath("$.strategies[0].funds[0].decision").value("C"))
        .andExpect(jsonPath("$.strategies[0].funds[0].entry.state").value("filled"))
        .andExpect(jsonPath("$.strategies[0].funds[0].entry.qty").value(66))
        .andExpect(
            jsonPath("$.strategies[0].open[0].contract_symbol").value("SPY   261231C00580000"))
        .andExpect(
            jsonPath("$.strategies[0].open[0].scheduled_exit_at").value("2026-12-24T14:45:00Z"))
        .andExpect(jsonPath("$.strategies[0].history[0].et_date").value("2026-12-23"))
        .andExpect(jsonPath("$.strategies[0].history[0].quote_pct").value(0.125))
        .andExpect(jsonPath("$.strategies[0].funds[0].rule_signal").value("C"))
        .andExpect(jsonPath("$.strategies[0].funds[0].ratio").isEmpty())
        .andExpect(jsonPath("$.strategies[0].funds[0].target_premium").isEmpty());
  }

  @Test
  void fundRow_v2Fields_serialisedToJson() throws Exception {
    // A fund row with all three v2 fields set (stock with ratio and target_premium)
    BounceReader.EntryState entryState =
        new BounceReader.EntryState("recording_only", null, null, null, null, null, null, null);
    BounceReader.FundRow fund =
        new BounceReader.FundRow(
            "AAPL",
            null,
            "vix_above_19",
            new BigDecimal("250.0"),
            new BigDecimal("248.0"),
            new BigDecimal("-0.80"),
            new BigDecimal("252.0"),
            new BigDecimal("20.0"),
            null,
            null,
            null,
            null,
            null,
            "2026-12-31",
            null,
            "P",
            new BigDecimal("1.800"),
            new BigDecimal("0.90"),
            entryState);
    BounceReader.StrategyEntry entry =
        new BounceReader.StrategyEntry(
            "closing-bell-bounce-v1",
            "2026-12-24",
            "ok",
            null,
            List.of(fund),
            List.of(),
            "ok",
            List.of());

    when(bounceService.bounce(eq("staging_paper"), any()))
        .thenReturn(new BounceReader.StrategyResult("ok", List.of(entry)));

    mvc.perform(get("/api/bounce").header("X-Tenant-Id", "staging_paper"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.strategies[0].funds[0].rule_signal").value("P"))
        .andExpect(jsonPath("$.strategies[0].funds[0].ratio").value(1.800))
        .andExpect(jsonPath("$.strategies[0].funds[0].target_premium").value(0.90));
  }
}

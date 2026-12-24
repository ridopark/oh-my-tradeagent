package com.ohmytradeagent.orchestrator.activities;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.KillSwitchState;
import com.ohmytradeagent.contract.StrategyConfig;
import com.ohmytradeagent.contract.activities.PreTradeCheckActivity;
import com.ohmytradeagent.orchestrator.domain.RejectionReason;
import com.ohmytradeagent.orchestrator.domain.RiskDecision;
import com.ohmytradeagent.orchestrator.workflows.AccountKillSwitchWorkflow;
import com.ohmytradeagent.orchestrator.workflows.KillSwitchWorkflow;
import io.temporal.client.WorkflowClient;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Phase 3 (PLAN-2026-12-24): {@link RiskActivitiesImpl#checkBounceEntry} runs ONLY the
 * strategy-agnostic risk gates (kill switch, account kill switch, {@code max_positions}, and the
 * Issue #6 portfolio stream). Mirrors the fixture setup of {@link
 * RiskActivitiesWatchlistEntryTest}.
 */
class RiskActivitiesBounceEntryTest {

  private static final Instant FIXED_NOW = Instant.parse("2026-12-24T14:55:00Z");

  private Clock clock;
  private long openCount;
  private WorkflowClient workflowClient;
  private KillSwitchWorkflow killSwitchStub;
  private AccountKillSwitchWorkflow accountKillSwitchStub;
  private PortfolioSnapshot portfolioSnapshot;
  private DailyTradeCounter dailyTradeCounter;
  private DrawdownVelocitySampler drawdownSampler;
  private PreTradeCheckActivity preTradeCheck;
  private RiskActivitiesImpl risk;

  @BeforeEach
  void setUp() {
    clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    openCount = 0L;
    workflowClient = mock(WorkflowClient.class);
    killSwitchStub = mock(KillSwitchWorkflow.class);
    when(workflowClient.newWorkflowStub(eq(KillSwitchWorkflow.class), anyString()))
        .thenReturn(killSwitchStub);
    when(killSwitchStub.killswitchState()).thenReturn(notTrippedState());
    accountKillSwitchStub = mock(AccountKillSwitchWorkflow.class);
    when(workflowClient.newWorkflowStub(eq(AccountKillSwitchWorkflow.class), anyString()))
        .thenReturn(accountKillSwitchStub);
    when(accountKillSwitchStub.killswitchState()).thenReturn(notTrippedState());

    portfolioSnapshot = mock(PortfolioSnapshot.class);
    when(portfolioSnapshot.openPositions(anyString(), anyString())).thenReturn(List.of());

    dailyTradeCounter = mock(DailyTradeCounter.class);
    when(dailyTradeCounter.count(anyString(), anyString(), any())).thenReturn(0L);

    drawdownSampler = mock(DrawdownVelocitySampler.class);
    when(drawdownSampler.sampleLossRatePerMinute(anyString(), anyString()))
        .thenReturn(BigDecimal.ZERO);

    preTradeCheck = mock(PreTradeCheckActivity.class);

    risk =
        new RiskActivitiesImpl(
            (tenant, strategy) -> openCount,
            clock,
            workflowClient,
            portfolioSnapshot,
            SectorResolver.CONFIG_BACKED,
            dailyTradeCounter,
            drawdownSampler,
            preTradeCheck);
  }

  @Test
  void approves_whenAllAgnosticGatesPass() {
    RiskDecision d =
        risk.checkBounceEntry(
            "staging_paper",
            "bounce_v1",
            "SPY",
            config(),
            new BigDecimal("1.20"),
            new BigDecimal("100000"));
    assertThat(d.allowed()).isTrue();
    assertThat(d.reason()).isNull();
  }

  @Test
  void rejects_whenKillSwitchTripped() {
    KillSwitchState tripped = notTrippedState();
    tripped.setTripped(true);
    tripped.setReason("manual halt");
    when(killSwitchStub.killswitchState()).thenReturn(tripped);

    RiskDecision d =
        risk.checkBounceEntry(
            "staging_paper",
            "bounce_v1",
            "SPY",
            config(),
            new BigDecimal("1.20"),
            new BigDecimal("100000"));
    assertThat(d.allowed()).isFalse();
    assertThat(d.reason()).isEqualTo(RejectionReason.KILL_SWITCH_TRIPPED);
  }

  @Test
  void rejects_whenAccountKillSwitchTripped() {
    KillSwitchState accountTripped = notTrippedState();
    accountTripped.setTripped(true);
    accountTripped.setReason("auto:account_daily_loss");
    when(accountKillSwitchStub.killswitchState()).thenReturn(accountTripped);

    RiskDecision d =
        risk.checkBounceEntry(
            "staging_paper",
            "bounce_v1",
            "SPY",
            config(),
            new BigDecimal("1.20"),
            new BigDecimal("100000"));
    assertThat(d.allowed()).isFalse();
    assertThat(d.reason()).isEqualTo(RejectionReason.KILL_SWITCH_TRIPPED);
    assertThat(d.detail()).contains("auto:account_daily_loss");
  }

  @Test
  void rejects_whenMaxPositionsExceeded() {
    openCount = 2L; // config max_positions = 2
    RiskDecision d =
        risk.checkBounceEntry(
            "staging_paper",
            "bounce_v1",
            "SPY",
            config(),
            new BigDecimal("1.20"),
            new BigDecimal("100000"));
    assertThat(d.allowed()).isFalse();
    assertThat(d.reason()).isEqualTo(RejectionReason.MAX_POSITIONS_EXCEEDED);
  }

  @Test
  void approves_whenOpenCountBelowMaxPositions() {
    openCount = 1L; // config max_positions = 2 → still one slot open
    RiskDecision d =
        risk.checkBounceEntry(
            "staging_paper",
            "bounce_v1",
            "SPY",
            config(),
            new BigDecimal("1.20"),
            new BigDecimal("100000"));
    assertThat(d.allowed()).isTrue();
  }

  // ----- helpers -----

  private static KillSwitchState notTrippedState() {
    KillSwitchState s = new KillSwitchState();
    s.setSchemaVersion(1L);
    s.setTripped(false);
    s.setReason("");
    s.setActor("");
    return s;
  }

  private static StrategyConfig config() {
    StrategyConfig c = new StrategyConfig();
    c.setSchemaVersion(1L);
    c.setTenantId("staging_paper");
    c.setStrategyId("bounce_v1");
    c.setBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_PAPER);
    c.setMaxPositions(2L);
    c.setCapitalWeight(new BigDecimal("0.08"));
    c.setMaxContracts(100L);
    return c;
  }
}

package com.ohmytradeagent.contract.identity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Pins the canonical credential-audit workflow-id shape. UI-P2-a's api-gateway caller and the
 * orchestrator's {@code BrokerCredentialAuditWorkflow} must agree on this literal string (it is the
 * dedup key — the {@code correlation_id} embedded in the id makes a retried api-gateway call
 * collide on {@code REJECT_DUPLICATE} rather than double-audit). It deliberately does NOT route
 * through {@link WorkflowIds#tenantStrategy} (no {@code s-} segment) because a credential is {@code
 * (tenant, provider)}-scoped and strategy-agnostic; the {@code _broker} chain that P6-d committed
 * to is encoded directly here.
 */
class WorkflowIdsTest {

  @Test
  void brokerCredentialAuditIsTheBrokerChainShapeWithoutStrategySegment() {
    assertThat(WorkflowIds.brokerCredentialAudit("acme", "corr-123"))
        .isEqualTo("t-acme/_broker/cred-audit/corr-123");
  }

  /**
   * UI-P3-b: the config-write workflow id IS strategy-scoped (it routes through {@link
   * WorkflowIds#tenantStrategy}, so it carries the {@code s-} segment, unlike the credential audit)
   * and embeds the {@code correlation_id} so a retried api-gateway call dedups on {@code
   * REJECT_DUPLICATE}. api-gateway's caller and the orchestrator's {@code
   * StrategyConfigUpdateWorkflow} must agree on this literal.
   */
  @Test
  void strategyConfigUpdateIsTheTenantStrategyShapeWithCorrelationId() {
    assertThat(WorkflowIds.strategyConfigUpdate("acme", "copytrade-v1", "corr-123"))
        .isEqualTo("t-acme/s-copytrade-v1/cfg-write/corr-123");
  }

  /**
   * Phase I-1b: the create-tenant workflow id is the tenant/strategy shape with a {@code
   * /cfg-create/} segment + correlation id (REJECT_DUPLICATE dedup). api-gateway's caller and the
   * orchestrator's {@code StrategyConfigCreateWorkflow} must agree on this literal.
   */
  @Test
  void strategyConfigCreateIsTheTenantStrategyShapeWithCorrelationId() {
    assertThat(WorkflowIds.strategyConfigCreate("acme", "copytrade-v1", "corr-123"))
        .isEqualTo("t-acme/s-copytrade-v1/cfg-create/corr-123");
  }

  /**
   * PLAN-2026-07-03 Phase 4: the tenant-delete teardown workflow id IS strategy-scoped (routes
   * through {@link WorkflowIds#tenantStrategy}) with a {@code /tenant-delete/} segment +
   * correlation id. api-gateway's {@code TenantDeleteWorkflowClient} and the orchestrator {@code
   * TenantDeleteWorkflow} must agree on this literal.
   */
  @Test
  void tenantDeleteIsTheTenantStrategyShapeWithCorrelationId() {
    assertThat(WorkflowIds.tenantDelete("acme", "copytrade-v1", "corr-123"))
        .isEqualTo("t-acme/s-copytrade-v1/tenant-delete/corr-123");
  }

  /**
   * PLAN-2026-07-03 Phase 4: the audit-emit workflow id is keyed by {@code correlationId} + event
   * {@code kind}, with a caller-supplied {@code uuid} for per-event uniqueness (no {@code
   * tenantStrategy} routing, best-effort audit).
   */
  @Test
  void auditEmitIsCorrelationKindUuidShape() {
    assertThat(WorkflowIds.auditEmit("corr-123", "TenantDeleteRequested", "uuid-abc"))
        .isEqualTo("audit-emit/corr-123/TenantDeleteRequested/uuid-abc");
  }

  /**
   * Phase 6: the account-level kill switch is tenant-scoped (NO {@code s-} segment) — the cap spans
   * every strategy on the tenant's shared broker_target.
   */
  @Test
  void accountKillswitchIsTenantScopedWithoutStrategySegment() {
    assertThat(WorkflowIds.accountKillswitch("acme")).isEqualTo("t-acme/account/killswitch");
  }

  /**
   * Armed-watchlist Redis set key: raw {@code tenant}/{@code strategy} form (no {@code t-}/{@code
   * s-} prefixes) consistent with {@code PositionLookupActivitiesImpl}'s {@code pos:} key. The
   * orchestrator (seed on arm) and the BFF (enumerate the watchlist) both build this literal — a
   * single source so the two cannot drift on the key shape.
   */
  @Test
  void armedWatchlistCacheKeyIsRawTenantStrategyDateForm() {
    assertThat(
            WorkflowIds.armedWatchlistCacheKey(
                "acme", "watchlist-trigger-v1", java.time.LocalDate.of(2026, 6, 24)))
        .isEqualTo("wl-armed:acme:watchlist-trigger-v1:2026-06-24");
  }

  /**
   * #718: the OCC must be recoverable FROM a position workflow id. When recon adopts a position it
   * mints a new workflow id, so an operator's cached id goes dead — but the dead id still names the
   * contract, which is what lets the server find the live owner instead of telling the operator
   * "position_already_closed" about a position that is still open.
   */
  @Test
  void occFromPositionRoundTripsWhatPositionBuilds() {
    String occ = "AMD   260819C00530000"; // padded OCC — embedded spaces are the normal case
    String id = WorkflowIds.position("prod-kipark", "copytrade-v1", occ, "chat-messages-77-15:0");
    assertThat(WorkflowIds.occFromPosition(id)).isEqualTo(occ);
  }

  /** The literal id observed live on 2026-08-17, whose entry signal id carries a trailing ":0". */
  @Test
  void occFromPositionParsesTheProductionId() {
    assertThat(
            WorkflowIds.occFromPosition(
                "t-prod-kipark/s-copytrade-v1/pos/AMD   260819C00530000/"
                    + "chat-messages-769797179992571914-1538925306302439515:0"))
        .isEqualTo("AMD   260819C00530000");
  }

  /**
   * A watchlist entry signal id contains slashes of its own, so the parse must stop at the FIRST
   * separator after the OCC rather than splitting the whole id.
   */
  @Test
  void occFromPositionStopsAtTheOccWhenTheSignalIdContainsSlashes() {
    assertThat(
            WorkflowIds.occFromPosition(
                "t-acme/s-watchlist-trigger-v1/pos/SPY   260817C00500000/wl/2026-08-17/SPY/C"))
        .isEqualTo("SPY   260817C00500000");
  }

  /** Anything that is not a position id yields null — the caller must not guess a contract. */
  @Test
  void occFromPositionRejectsNonPositionIds() {
    assertThat(WorkflowIds.occFromPosition(WorkflowIds.killswitch("acme", "copytrade-v1")))
        .isNull();
    assertThat(WorkflowIds.occFromPosition("t-acme/s-copytrade-v1/pos/")).isNull();
    assertThat(WorkflowIds.occFromPosition("t-acme/s-copytrade-v1/pos/SPY   260817C00500000"))
        .isNull();
    assertThat(WorkflowIds.occFromPosition(null)).isNull();
    assertThat(WorkflowIds.occFromPosition("")).isNull();
  }

  /**
   * #783: the trade-context recorder keys its rows by the entry signal id, which the position
   * workflow id already embeds after the OCC segment. It must round-trip what {@link
   * WorkflowIds#position} builds — INCLUDING signal ids that contain slashes of their own
   * (watchlist ids look like {@code wl/&lt;date&gt;/&lt;sym&gt;/&lt;right&gt;}).
   */
  @Test
  void entrySignalIdFromPositionRoundTripsWhatPositionBuilds() {
    String occ = "AMD   260819C00530000";
    String signal = "chat-messages-769797179992571914-1538925306302439515:0";
    String id = WorkflowIds.position("prod-kipark", "copytrade-v1", occ, signal);
    assertThat(WorkflowIds.entrySignalIdFromPosition(id)).isEqualTo(signal);
  }

  @Test
  void entrySignalIdFromPositionKeepsEmbeddedSlashes() {
    String id =
        WorkflowIds.position(
            "acme", "watchlist-trigger-v1", "SPY   260609P00731000", "wl/2026-06-09/SPY/P");
    assertThat(WorkflowIds.entrySignalIdFromPosition(id)).isEqualTo("wl/2026-06-09/SPY/P");
  }

  /**
   * Issue #1029: {@code audit_log.workflow_id} and {@code correlation_id} are both {@code
   * VARCHAR(256)}; every id that {@link WorkflowIds#position} can build must fit. Worst case:
   * 64-char tenant, 64-char strategy, 21-char OCC (standard padded OCC with embedded spaces),
   * 59-char signal id. Formula: 2+64+3+64+5+21+1+59 = 219. If this assertion fails, the plan must
   * be revisited: 256 is the wrong ceiling and the migration width must increase too.
   */
  @Test
  void positionWorstCaseIdFitsInAuditLogColumnWidth() {
    String tenant = "a".repeat(64);
    String strategy = "b".repeat(64);
    String occ = "SMCI  261120C00050000"; // 21 chars, embedded spaces are the standard OCC form
    String signalId = "c".repeat(59);

    String id = WorkflowIds.position(tenant, strategy, occ, signalId);

    assertThat(id.length())
        .as(
            "Worst-case WorkflowIds.position() length must be ≤ 256 (audit_log.workflow_id"
                + " / correlation_id width). Actual length: %d",
            id.length())
        .isLessThanOrEqualTo(256);
    assertThat(id.length())
        .as("Expected worst-case length to be 219 (2+64+3+64+5+21+1+59); got %d", id.length())
        .isEqualTo(219);
  }

  @Test
  void entrySignalIdFromPositionRefusesMalformedIds() {
    assertThat(WorkflowIds.entrySignalIdFromPosition("t-a/s-b/sig/some-signal")).isNull();
    assertThat(WorkflowIds.entrySignalIdFromPosition("t-a/s-b/pos/OCCONLY")).isNull();
    assertThat(WorkflowIds.entrySignalIdFromPosition("t-a/s-b/pos/OCC/")).isNull();
    assertThat(WorkflowIds.entrySignalIdFromPosition(null)).isNull();
    assertThat(WorkflowIds.entrySignalIdFromPosition("")).isNull();
  }

  // ---- PLAN-2026-12-24 Phase 3: BounceEntryWorkflow ids ----

  /**
   * bounceEntry must produce the canonical {@code t-<t>/s-<s>/bounce/<etDate>/<SYMBOL>} shape.
   * Symbol is uppercased so "spy" and "SPY" produce the same id (the signal id embeds it in the
   * position id as well).
   */
  @Test
  void bounceEntryIsTheTenantStrategyBounceEtDateSymbolShape() {
    assertThat(WorkflowIds.bounceEntry("staging_paper", "bounce_v1", "2026-12-24", "SPY"))
        .isEqualTo("t-staging_paper/s-bounce_v1/bounce/2026-12-24/SPY");
    // Lower-case symbol is normalised to upper case.
    assertThat(WorkflowIds.bounceEntry("staging_paper", "bounce_v1", "2026-12-24", "spy"))
        .isEqualTo("t-staging_paper/s-bounce_v1/bounce/2026-12-24/SPY");
  }

  /**
   * occFromPosition must return null for a bounceEntry id: the id does not contain {@code /pos/}
   * and must not be confused with a position id.
   */
  @Test
  void occFromPositionReturnsNullForBounceEntryId() {
    String bounceId = WorkflowIds.bounceEntry("staging_paper", "bounce_v1", "2026-12-24", "SPY");
    assertThat(WorkflowIds.occFromPosition(bounceId)).isNull();
    assertThat(WorkflowIds.entrySignalIdFromPosition(bounceId)).isNull();
  }

  /**
   * A position workflow whose entrySignalId is a bounce signal id ({@code
   * bounce/<etDate>/<SYMBOL>}) must round-trip through {@link WorkflowIds#position} and {@link
   * WorkflowIds#entrySignalIdFromPosition}.
   */
  @Test
  void positionWithBounceSignalIdRoundTripsEntrySignalId() {
    String occ = "SPY261229C00580000";
    String signalId = "bounce/2026-12-24/SPY";
    String posId = WorkflowIds.position("staging_paper", "bounce_v1", occ, signalId);
    assertThat(WorkflowIds.entrySignalIdFromPosition(posId)).isEqualTo(signalId);
    assertThat(WorkflowIds.occFromPosition(posId)).isEqualTo(occ);
  }
}

package com.ohmytradeagent.orchestrator.workflows;

import java.math.BigDecimal;

/**
 * Input for {@link BounceEntryWorkflow} — one fund's limit-order placement for one trading day.
 * Serialized to Temporal history; schemaVersion guards replay safety. All Instant fields are
 * ISO-8601 string representations of UTC instants (e.g. "2026-12-24T20:55:00Z").
 *
 * <p>PLAN-2026-12-24 Phase 3 Step 2.
 */
public final class BounceEntryWorkflowInput {

  private long schemaVersion = 1L;
  private String tenantId;
  private String strategyId;

  /** ISO trading date in ET (e.g. "2026-12-24"). */
  private String etDate;

  /** Ticker, one of {@code BounceRules.SYMBOLS}. */
  private String symbol;

  /** Option right: "C" or "P". */
  private String right;

  /** OCC option symbol (e.g. "SPY261229C00595000"). */
  private String occ;

  /** ISO expiry date (e.g. "2026-12-29"). */
  private String expiry;

  /** Bid at decision time (15:55 ET). */
  private BigDecimal decisionTimeBid;

  /** Ask at decision time (15:55 ET) — used as the initial order limit. */
  private BigDecimal decisionTimeAsk;

  /** VIX size multiplier (1.0 or 0.5). */
  private BigDecimal sizeMultiplier;

  /** Reason the size multiplier was halved, or null for full size. */
  private String sizeReason;

  /**
   * ISO-8601 UTC instant at which the PositionWorkflow should sell the lot (09:45 ET next trading
   * day, computed by the session via NextSessionExit).
   */
  private String scheduledExitAt;

  /**
   * ISO-8601 UTC instant at which any resting entry order must be cancelled (15:59 ET on etDate =
   * bounce_entry_et + ENTRY_WINDOW).
   */
  private String cancelAt;

  /** Broker target string (e.g. "alpaca-paper"). Must end with "-paper" for orders. */
  private String brokerTarget;

  public BounceEntryWorkflowInput() {}

  public long getSchemaVersion() {
    return schemaVersion;
  }

  public void setSchemaVersion(long schemaVersion) {
    this.schemaVersion = schemaVersion;
  }

  public String getTenantId() {
    return tenantId;
  }

  public void setTenantId(String tenantId) {
    this.tenantId = tenantId;
  }

  public String getStrategyId() {
    return strategyId;
  }

  public void setStrategyId(String strategyId) {
    this.strategyId = strategyId;
  }

  public String getEtDate() {
    return etDate;
  }

  public void setEtDate(String etDate) {
    this.etDate = etDate;
  }

  public String getSymbol() {
    return symbol;
  }

  public void setSymbol(String symbol) {
    this.symbol = symbol;
  }

  public String getRight() {
    return right;
  }

  public void setRight(String right) {
    this.right = right;
  }

  public String getOcc() {
    return occ;
  }

  public void setOcc(String occ) {
    this.occ = occ;
  }

  public String getExpiry() {
    return expiry;
  }

  public void setExpiry(String expiry) {
    this.expiry = expiry;
  }

  public BigDecimal getDecisionTimeBid() {
    return decisionTimeBid;
  }

  public void setDecisionTimeBid(BigDecimal decisionTimeBid) {
    this.decisionTimeBid = decisionTimeBid;
  }

  public BigDecimal getDecisionTimeAsk() {
    return decisionTimeAsk;
  }

  public void setDecisionTimeAsk(BigDecimal decisionTimeAsk) {
    this.decisionTimeAsk = decisionTimeAsk;
  }

  public BigDecimal getSizeMultiplier() {
    return sizeMultiplier;
  }

  public void setSizeMultiplier(BigDecimal sizeMultiplier) {
    this.sizeMultiplier = sizeMultiplier;
  }

  public String getSizeReason() {
    return sizeReason;
  }

  public void setSizeReason(String sizeReason) {
    this.sizeReason = sizeReason;
  }

  public String getScheduledExitAt() {
    return scheduledExitAt;
  }

  public void setScheduledExitAt(String scheduledExitAt) {
    this.scheduledExitAt = scheduledExitAt;
  }

  public String getCancelAt() {
    return cancelAt;
  }

  public void setCancelAt(String cancelAt) {
    this.cancelAt = cancelAt;
  }

  public String getBrokerTarget() {
    return brokerTarget;
  }

  public void setBrokerTarget(String brokerTarget) {
    this.brokerTarget = brokerTarget;
  }
}

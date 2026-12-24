package com.ohmytradeagent.tdbff.bounce;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.tdbff.bounce.BounceReader.BounceRow;
import com.ohmytradeagent.tdbff.bounce.BounceReader.StrategyResult;
import com.ohmytradeagent.tdbff.positions.PositionsReader;
import com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.Record4;
import org.jooq.Result;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * Reads the Closing Bell Bounce view: queries {@code audit_log} for every bounce strategy of the
 * tenant and delegates derivation to {@link BounceReader}.
 *
 * <p>The row window starts at 2026-12-23 (Phase 1 start) so the history covers the full forward
 * test. Each strategy is queried independently; at the 5000-row cap the strategy answer is {@code
 * unknown} rather than a partial derivation.
 */
@Component
public class BounceService {

  private static final Logger log = LoggerFactory.getLogger(BounceService.class);

  /**
   * Earliest inclusive date to read from {@code audit_log}. Phase 1 began recording on 2026-12-23;
   * rows before that date do not exist.
   */
  static final LocalDate HISTORY_FROM = LocalDate.of(2026, 12, 23);

  /** Row cap: a read that reaches this count returns unknown rather than a partial derivation. */
  static final int MAX_ROWS = BounceReader.MAX_ROWS;

  private static final List<String> KINDS =
      List.of(
          BounceReader.KIND_SESSION_SKIP,
          BounceReader.KIND_DECISION,
          BounceReader.KIND_QUOTE,
          BounceReader.KIND_ENTRY_SKIPPED,
          BounceReader.KIND_ORDER_SUBMITTED,
          BounceReader.KIND_ENTRY_FILLED,
          BounceReader.KIND_ENTRY_UNFILLED,
          BounceReader.KIND_PARTIAL_EXIT_FILLED,
          BounceReader.KIND_NEXT_SESSION_FLATTEN_REQUESTED,
          BounceReader.KIND_NEXT_SESSION_FLATTENED,
          BounceReader.KIND_POSITION_CLOSED);

  private final DSLContext orchestratorDsl;
  private final ObjectMapper objectMapper;
  private final PositionsReader positionsReader;

  public BounceService(
      @Qualifier("orchestratorDsl") DSLContext orchestratorDsl,
      ObjectMapper objectMapper,
      PositionsReader positionsReader) {
    this.orchestratorDsl = orchestratorDsl;
    this.objectMapper = objectMapper;
    this.positionsReader = positionsReader;
  }

  /**
   * Returns the bounce view for the tenant's bounce strategies. The ET calendar date is determined
   * from the caller's clock (passed as {@code today} for testability). Open positions are read once
   * and shared across strategies.
   *
   * <p>{@code today} must be the current ET calendar date so yesterday's decision is never shown as
   * today's.
   */
  public StrategyResult bounce(String tenantId, LocalDate today) {
    // Fix 1: find only strategies that have bounce activity — do NOT query all tenant strategies.
    List<String> bouncingIds = findBouncingStrategyIds(tenantId);
    if (bouncingIds.isEmpty()) {
      return new StrategyResult("ok", List.of());
    }

    // Fix 2: call openPositions only when bounce strategies exist; track success/failure.
    String openStatus;
    List<OpenPosition> openPositions;
    try {
      openPositions = positionsReader.openPositions(tenantId);
      openStatus = "ok";
    } catch (RuntimeException e) {
      log.warn("open-positions read failed for bounce tenant={}: {}", tenantId, e.getMessage());
      openPositions = List.of();
      openStatus = "unknown";
    }

    List<BounceReader.StrategyEntry> allEntries = new ArrayList<>();
    for (String strategyId : bouncingIds) {
      List<BounceRow> rows = queryRows(tenantId, strategyId);
      StrategyResult sr = BounceReader.derive(tenantId, strategyId, rows, today, openPositions);
      if ("unknown".equals(sr.status())) {
        allEntries.add(
            new BounceReader.StrategyEntry(
                strategyId,
                today.toString(),
                "unknown",
                null,
                List.of(),
                List.of(),
                openStatus,
                List.of()));
      } else {
        // Fix 2: patch each entry with the actual openStatus from this positions read.
        for (BounceReader.StrategyEntry e : sr.strategies()) {
          allEntries.add(
              new BounceReader.StrategyEntry(
                  e.strategyId(),
                  e.etDate(),
                  e.status(),
                  e.sessionSkipReason(),
                  e.funds(),
                  e.open(),
                  openStatus,
                  e.history()));
        }
      }
    }

    return new StrategyResult("ok", allEntries);
  }

  /**
   * Fix 1: returns the strategy ids for this tenant that have at least one {@code BounceDecision}
   * or {@code BounceSessionSkip} row since {@link #HISTORY_FROM}. Called once per request; each
   * strategy returned will then have its full row set fetched by {@link #queryRows}.
   *
   * <p>Package-private for testability (overridable in a test subclass).
   */
  List<String> findBouncingStrategyIds(String tenantId) {
    OffsetDateTime from = HISTORY_FROM.atStartOfDay(BounceReader.ET).toOffsetDateTime();
    return orchestratorDsl
        .selectDistinct(DSL.field("strategy_id", String.class))
        .from(DSL.table("audit_log"))
        .where(
            DSL.field("tenant_id", String.class)
                .eq(tenantId)
                .and(
                    DSL.field("kind", String.class)
                        .in(BounceReader.KIND_DECISION, BounceReader.KIND_SESSION_SKIP))
                .and(DSL.field("occurred_at", OffsetDateTime.class).ge(from)))
        .orderBy(DSL.field("strategy_id").asc())
        .fetch(DSL.field("strategy_id", String.class));
  }

  /**
   * Queries audit rows for one strategy. Returns null when the row count hits the cap (the caller
   * treats null as unknown).
   *
   * <p>Package-private for testability (overridable in a test subclass).
   */
  List<BounceRow> queryRows(String tenantId, String strategyId) {
    OffsetDateTime from = HISTORY_FROM.atStartOfDay(BounceReader.ET).toOffsetDateTime();

    Result<Record4<OffsetDateTime, String, String, String>> fetched =
        orchestratorDsl
            .select(
                DSL.field("occurred_at", OffsetDateTime.class),
                DSL.field("kind", String.class),
                DSL.field("workflow_id", String.class),
                DSL.field("subject").cast(String.class))
            .from(DSL.table("audit_log"))
            .where(
                DSL.field("tenant_id", String.class)
                    .eq(tenantId)
                    .and(DSL.field("strategy_id", String.class).eq(strategyId))
                    .and(DSL.field("occurred_at", OffsetDateTime.class).ge(from))
                    .and(DSL.field("kind", String.class).in(KINDS)))
            .orderBy(DSL.field("occurred_at").asc(), DSL.field("id").asc())
            .limit(MAX_ROWS)
            .fetch();

    if (fetched.size() >= MAX_ROWS) {
      log.warn("bounce audit_log read hit cap tenant={} strategy={}", tenantId, strategyId);
      return null;
    }

    List<BounceRow> rows = new ArrayList<>(fetched.size());
    for (Record4<OffsetDateTime, String, String, String> r : fetched) {
      rows.add(new BounceRow(r.value1().toInstant(), r.value2(), r.value3(), parse(r.value4())));
    }
    return rows;
  }

  private JsonNode parse(String subject) {
    try {
      return objectMapper.readTree(subject);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("audit_log.subject is not JSON", e);
    }
  }
}

package com.ohmytradeagent.tdbff.bounce;

import com.fasterxml.jackson.databind.JsonNode;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure derivation of the Closing Bell Bounce view from {@code audit_log} rows.
 *
 * <p>Rows covered:
 *
 * <ul>
 *   <li>{@code BounceSessionSkip} — a session-level skip for the day.
 *   <li>{@code BounceDecision} — per-fund decision (price, EMA-10, VIX, multiplier).
 *   <li>{@code BounceQuote} — option quote at a named mark ({@code entry}, {@code entry+2m}, {@code
 *       entry+4m}, {@code next_open}).
 *   <li>{@code BounceEntrySkipped} — the child workflow refused to place an order.
 *   <li>{@code OrderSubmitted} — an order was placed (carries {@code et_date} + {@code symbol}).
 *   <li>{@code EntryFilled} — the order was filled.
 *   <li>{@code BounceEntryUnfilled} — the order expired unfilled.
 *   <li>{@code PartialExitFilled} with {@code signal_id=flatten-next_session} — the overnight lot
 *       was sold.
 *   <li>{@code NextSessionFlattened} — the terminal close confirmation.
 *   <li>{@code NextSessionFlattenRequested}, {@code PositionClosed} — context.
 * </ul>
 *
 * <p>All fields are taken from the actual emitter subjects. The derivation is stateless and pure: a
 * test can call {@link #derive} directly with literal rows.
 */
public final class BounceReader {

  /** ET time zone, the same zone the orchestrator session uses. */
  static final ZoneId ET = ZoneId.of("America/New_York");

  /**
   * Row cap: if the caller passes null (or the caller detected >= 5000 rows), the derivation says
   * unknown rather than derive from a potentially truncated set.
   */
  static final int MAX_ROWS = 5000;

  // Audit kinds this reader cares about.
  static final String KIND_SESSION_SKIP = "BounceSessionSkip";
  static final String KIND_DECISION = "BounceDecision";
  static final String KIND_QUOTE = "BounceQuote";
  static final String KIND_ENTRY_SKIPPED = "BounceEntrySkipped";
  static final String KIND_ORDER_SUBMITTED = "OrderSubmitted";
  static final String KIND_ENTRY_FILLED = "EntryFilled";
  static final String KIND_ENTRY_UNFILLED = "BounceEntryUnfilled";
  static final String KIND_PARTIAL_EXIT_FILLED = "PartialExitFilled";
  static final String KIND_NEXT_SESSION_FLATTENED = "NextSessionFlattened";
  static final String KIND_NEXT_SESSION_FLATTEN_REQUESTED = "NextSessionFlattenRequested";
  static final String KIND_POSITION_CLOSED = "PositionClosed";

  /** Signal id the PositionWorkflow uses for a next-session flatten sell. */
  private static final String FLATTEN_NEXT_SESSION_SIGNAL = "flatten-next_session";

  private BounceReader() {}

  // -------------------------------------------------------------------------
  // Data model
  // -------------------------------------------------------------------------

  /**
   * One row from the {@code audit_log}: occurred time, audit kind, the workflow that emitted it,
   * and the parsed JSON subject.
   */
  public record BounceRow(Instant at, String kind, String workflowId, JsonNode subject) {}

  /**
   * The entry state of a fund for one day: recording-only (no order), skipped, ordered, filled or
   * unfilled.
   */
  public record EntryState(
      String state,
      String reason,
      String reasonCode,
      Long qty,
      BigDecimal limitPrice,
      BigDecimal fillPrice,
      String scheduledExitAt,
      String at) {}

  /**
   * One fund's data for today: price inputs, the contract chosen, and the entry outcome. Fields not
   * applicable to a skip/no-trade day are null.
   */
  public record FundRow(
      String symbol,
      String decision,
      String reason,
      BigDecimal price,
      BigDecimal prevClose,
      BigDecimal changePct,
      BigDecimal ema10,
      BigDecimal vixClose,
      BigDecimal sizeMultiplier,
      String sizeReason,
      String occ,
      BigDecimal bid,
      BigDecimal ask,
      String expiry,
      EntryState entry) {}

  /** An open bounce lot from an open {@code PositionWorkflow}, with its planned sale time. */
  public record OpenLot(
      String workflowId,
      String contractSymbol,
      long qty,
      BigDecimal entryPremium,
      String scheduledExitAt) {}

  /**
   * One past (et_date, symbol) entry in the history table. {@code state} is {@code "untraded"} when
   * no order was placed and {@code "traded"} when an order was filled.
   */
  public record HistoryRow(
      String etDate,
      String symbol,
      String occ,
      BigDecimal askEntry,
      BigDecimal bidNextOpen,
      BigDecimal quotePct,
      BigDecimal fillPrice,
      BigDecimal sellPrice,
      BigDecimal fillPct,
      String state) {}

  /** Per-strategy derived view. */
  public record StrategyEntry(
      String strategyId,
      String etDate,
      String status,
      String sessionSkipReason,
      List<FundRow> funds,
      List<OpenLot> open,
      List<HistoryRow> history) {}

  /**
   * Top-level result. {@code status} is {@code "ok"} when the derivation completed normally, or
   * {@code "unknown"} when the row cap was hit.
   */
  public record StrategyResult(String status, List<StrategyEntry> strategies) {}

  // -------------------------------------------------------------------------
  // Derivation
  // -------------------------------------------------------------------------

  /** Convenience overload: derive without open positions (useful for unit tests). */
  public static StrategyResult derive(
      String tenantId, String strategyId, List<BounceRow> rows, LocalDate today) {
    return derive(tenantId, strategyId, rows, today, List.of());
  }

  /**
   * Derives the bounce view for one strategy from literal audit rows and open-position state.
   *
   * <p>Returns {@code status="unknown"} when {@code rows} is null (the caller saw the cap). Returns
   * an empty {@code strategies} list when no {@code BounceDecision} rows exist (the page hides the
   * section). Otherwise returns one {@code StrategyEntry} per strategy (always one here — the
   * caller creates a new BounceReader invocation per strategy).
   */
  public static StrategyResult derive(
      String tenantId,
      String strategyId,
      List<BounceRow> rows,
      LocalDate today,
      List<OpenPosition> openPositions) {

    if (rows == null) {
      return new StrategyResult("unknown", List.of());
    }

    // Check for BounceDecision rows — if none, the section is hidden.
    boolean hasDecision = false;
    for (BounceRow r : rows) {
      if (KIND_DECISION.equals(r.kind())) {
        hasDecision = true;
        break;
      }
    }
    if (!hasDecision) {
      return new StrategyResult("ok", List.of());
    }

    // -----------------------------------------------------------------------
    // Partition rows by role
    // -----------------------------------------------------------------------

    String sessionPrefix = WorkflowIds.bounceSessionPrefix(tenantId, strategyId);

    // Session-level rows: BounceSessionSkip grouped by ET date, keyed by date string.
    Map<String, String> skipByDate = new LinkedHashMap<>(); // et_date → reason
    // Per-(et_date, symbol) decision rows — keep last seen.
    Map<String, Map<String, BounceRow>> decisionByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) entry BounceQuote rows.
    Map<String, Map<String, BounceRow>> entryQuoteByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) next_open BounceQuote rows.
    Map<String, Map<String, BounceRow>> nextOpenQuoteByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) entry-state rows: last decisive kind wins.
    Map<String, Map<String, BounceRow>> entryStateByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) EntryFilled rows — for fill_price and scheduled_exit_at.
    Map<String, Map<String, BounceRow>> entryFilledByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) sell-price from PartialExitFilled (signal=flatten-next_session).
    Map<String, Map<String, BigDecimal>> sellPriceByDateAndSymbol = new LinkedHashMap<>();

    for (BounceRow r : rows) {
      String wfId = r.workflowId();
      String kind = r.kind();
      JsonNode s = r.subject();

      switch (kind) {
        case KIND_SESSION_SKIP -> {
          // No et_date in subject: derive from occurred_at → ET date.
          String etDate = r.at().atZone(ET).toLocalDate().toString();
          skipByDate.put(etDate, text(s, "reason"));
        }

        case KIND_DECISION -> {
          String etDate = text(s, "et_date");
          String symbol = text(s, "symbol");
          if (etDate != null && symbol != null) {
            decisionByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .put(symbol, r);
          }
        }

        case KIND_QUOTE -> {
          String symbol = text(s, "symbol");
          String mark = text(s, "mark");
          if (symbol != null && mark != null) {
            // et_date not in subject: derive from the session's et_date by looking at the workflow.
            // The session workflow emits BounceQuote rows; we infer the session date from
            // BounceDecision rows in the same workflow.
            if ("entry".equals(mark) && wfId != null && wfId.startsWith(sessionPrefix)) {
              // Store by workflow_id + symbol; resolve et_date in a second pass.
              entryQuoteByDateAndSymbol
                  .computeIfAbsent("@wf:" + wfId, k -> new LinkedHashMap<>())
                  .put(symbol, r);
            } else if ("next_open".equals(mark) && wfId != null && wfId.startsWith(sessionPrefix)) {
              nextOpenQuoteByDateAndSymbol
                  .computeIfAbsent("@wf:" + wfId, k -> new LinkedHashMap<>())
                  .put(symbol, r);
            }
          }
        }

        case KIND_ENTRY_SKIPPED, KIND_ORDER_SUBMITTED, KIND_ENTRY_UNFILLED -> {
          // All have et_date + symbol in subject.
          String etDate = text(s, "et_date");
          String symbol = text(s, "symbol");
          if (etDate != null && symbol != null) {
            entryStateByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .merge(symbol, r, (old, newer) -> higherPriority(old, newer));
          }
        }

        case KIND_ENTRY_FILLED -> {
          String etDate = text(s, "et_date");
          String symbol = text(s, "symbol");
          if (etDate != null && symbol != null) {
            entryFilledByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .put(symbol, r);
            // EntryFilled also wins as the entry state.
            entryStateByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .merge(symbol, r, (old, newer) -> higherPriority(old, newer));
          }
        }

        case KIND_PARTIAL_EXIT_FILLED -> {
          // signal_id=flatten-next_session → sell price for a bounce lot.
          String signalId = text(s, "signal_id");
          if (FLATTEN_NEXT_SESSION_SIGNAL.equals(signalId) && wfId != null) {
            // wfId = t-<tenant>/s-<strategy>/pos/<OCC>/bounce/<etDate>/<SYMBOL>
            String entrySignalId = WorkflowIds.entrySignalIdFromPosition(wfId);
            if (entrySignalId != null && entrySignalId.startsWith("bounce/")) {
              // parse "bounce/<etDate>/<SYMBOL>"
              String[] parts = entrySignalId.split("/", 3);
              if (parts.length == 3) {
                String etDate = parts[1];
                String symbol = parts[2];
                BigDecimal price = decimal(s, "avg_fill_price");
                if (price != null) {
                  sellPriceByDateAndSymbol
                      .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                      .put(symbol, price);
                }
              }
            }
          }
        }

        default -> {
          // Other kinds (NextSessionFlattened, NextSessionFlattenRequested, PositionClosed)
          // are carried but not directly processed here.
        }
      }
    }

    // Resolve BounceQuote rows from "@wf:<wfId>" keys to et_date keys by matching workflow_id
    // to the et_date seen in BounceDecision rows from the same workflow.
    Map<String, String> wfToEtDate = new LinkedHashMap<>();
    for (BounceRow r : rows) {
      if (KIND_DECISION.equals(r.kind())) {
        String etDate = text(r.subject(), "et_date");
        if (etDate != null && r.workflowId() != null) {
          wfToEtDate.put(r.workflowId(), etDate);
        }
      }
    }
    // Also derive et_date for session skips (from occurred_at).
    for (BounceRow r : rows) {
      if (KIND_SESSION_SKIP.equals(r.kind()) && r.workflowId() != null) {
        String etDate = r.at().atZone(ET).toLocalDate().toString();
        wfToEtDate.putIfAbsent(r.workflowId(), etDate);
      }
    }

    // Re-index BounceQuote maps from "@wf:<wfId>" to actual et_date.
    Map<String, Map<String, BounceRow>> resolvedEntryQuote = new LinkedHashMap<>();
    for (Map.Entry<String, Map<String, BounceRow>> e : entryQuoteByDateAndSymbol.entrySet()) {
      String key = e.getKey();
      if (key.startsWith("@wf:")) {
        String wfId = key.substring(4);
        String etDate = wfToEtDate.get(wfId);
        if (etDate != null) {
          resolvedEntryQuote.merge(
              etDate,
              e.getValue(),
              (a, b) -> {
                a.putAll(b);
                return a;
              });
        }
      } else {
        resolvedEntryQuote.merge(
            key,
            e.getValue(),
            (a, b) -> {
              a.putAll(b);
              return a;
            });
      }
    }
    Map<String, Map<String, BounceRow>> resolvedNextOpenQuote = new LinkedHashMap<>();
    for (Map.Entry<String, Map<String, BounceRow>> e : nextOpenQuoteByDateAndSymbol.entrySet()) {
      String key = e.getKey();
      if (key.startsWith("@wf:")) {
        String wfId = key.substring(4);
        String etDate = wfToEtDate.get(wfId);
        if (etDate != null) {
          resolvedNextOpenQuote.merge(
              etDate,
              e.getValue(),
              (a, b) -> {
                a.putAll(b);
                return a;
              });
        }
      } else {
        resolvedNextOpenQuote.merge(
            key,
            e.getValue(),
            (a, b) -> {
              a.putAll(b);
              return a;
            });
      }
    }

    // -----------------------------------------------------------------------
    // Build today's fund rows
    // -----------------------------------------------------------------------

    String todayStr = today.toString();
    String sessionSkipReason = skipByDate.get(todayStr);

    List<FundRow> todayFunds = new ArrayList<>();
    Map<String, BounceRow> todayDecisions =
        decisionByDateAndSymbol.getOrDefault(todayStr, Map.of());

    for (Map.Entry<String, BounceRow> de : todayDecisions.entrySet()) {
      String symbol = de.getKey();
      JsonNode ds = de.getValue().subject();

      // Entry BounceQuote for the entry mark.
      BounceRow entryQuoteRow = resolvedEntryQuote.getOrDefault(todayStr, Map.of()).get(symbol);

      String occ = entryQuoteRow != null ? text(entryQuoteRow.subject(), "occ") : null;
      BigDecimal bid = entryQuoteRow != null ? decimal(entryQuoteRow.subject(), "bid") : null;
      BigDecimal ask = entryQuoteRow != null ? decimal(entryQuoteRow.subject(), "ask") : null;

      // Determine entry state.
      BounceRow stateRow = entryStateByDateAndSymbol.getOrDefault(todayStr, Map.of()).get(symbol);
      EntryState entryState = entryState(stateRow);

      FundRow fund =
          new FundRow(
              symbol,
              text(ds, "decision"),
              text(ds, "reason"),
              decimal(ds, "price"),
              decimal(ds, "prev_close"),
              decimal(ds, "change_pct"),
              decimal(ds, "ema10"),
              decimal(ds, "vix_close"),
              decimal(ds, "size_multiplier"),
              text(ds, "size_reason"),
              occ,
              bid,
              ask,
              text(ds, "expiry"),
              entryState);
      todayFunds.add(fund);
    }

    // -----------------------------------------------------------------------
    // Build open lots (filtered to this strategy's bounce positions)
    // -----------------------------------------------------------------------

    // Index EntryFilled by contract_symbol (option_symbol field) for joining.
    // Keep the most-recent EntryFilled per contract symbol (or per workflow_id).
    Map<String, BounceRow> entryFilledByPositionWfId = new LinkedHashMap<>();
    for (Map<String, BounceRow> bySymbol : entryFilledByDateAndSymbol.values()) {
      for (BounceRow r : bySymbol.values()) {
        String posWfId = text(r.subject(), "position_workflow_id");
        if (posWfId != null) {
          entryFilledByPositionWfId.put(posWfId, r);
        }
      }
    }

    List<OpenLot> openLots = new ArrayList<>();
    for (OpenPosition pos : openPositions) {
      if (!strategyId.equals(pos.strategyId())) {
        continue;
      }
      // Verify this is a bounce position: entrySignalId starts with "bounce/"
      String entrySignalId = WorkflowIds.entrySignalIdFromPosition(pos.workflowId());
      if (entrySignalId == null || !entrySignalId.startsWith("bounce/")) {
        continue;
      }

      String scheduledExitAt = null;
      BounceRow ef = entryFilledByPositionWfId.get(pos.workflowId());
      if (ef != null) {
        scheduledExitAt = text(ef.subject(), "scheduled_exit_at");
      }

      openLots.add(
          new OpenLot(
              pos.workflowId(),
              pos.contractSymbol(),
              pos.remainingQty(),
              pos.entryPremium(),
              scheduledExitAt));
    }

    // -----------------------------------------------------------------------
    // Build history rows (all et_dates before today that have a BounceDecision)
    // -----------------------------------------------------------------------

    List<HistoryRow> historyRows = new ArrayList<>();
    // Collect all (et_date, symbol) pairs from BounceDecision rows, excluding today.
    // Use a LinkedHashMap to dedup by (et_date, symbol) and preserve order.
    Map<String, Map<String, Boolean>> historySeen = new LinkedHashMap<>();
    for (BounceRow r : rows) {
      if (!KIND_DECISION.equals(r.kind())) {
        continue;
      }
      String etDate = text(r.subject(), "et_date");
      String symbol = text(r.subject(), "symbol");
      if (etDate == null || symbol == null || todayStr.equals(etDate)) {
        continue;
      }
      historySeen.computeIfAbsent(etDate, k -> new LinkedHashMap<>()).put(symbol, true);
    }

    for (Map.Entry<String, Map<String, Boolean>> dateEntry : historySeen.entrySet()) {
      String etDate = dateEntry.getKey();
      for (String symbol : dateEntry.getValue().keySet()) {
        // Entry quote (ask_entry)
        BounceRow eq = resolvedEntryQuote.getOrDefault(etDate, Map.of()).get(symbol);
        BigDecimal askEntry = eq != null ? decimal(eq.subject(), "ask") : null;

        // Next-open quote (bid_next_open)
        BounceRow nq = resolvedNextOpenQuote.getOrDefault(etDate, Map.of()).get(symbol);
        BigDecimal bidNextOpen = nq != null ? decimal(nq.subject(), "bid") : null;

        // OCC from entry quote
        String occ = eq != null ? text(eq.subject(), "occ") : null;

        // quote_pct = (bid_next_open - ask_entry) / ask_entry
        BigDecimal quotePct = null;
        if (askEntry != null && askEntry.signum() > 0 && bidNextOpen != null) {
          quotePct = bidNextOpen.subtract(askEntry).divide(askEntry, 4, RoundingMode.HALF_UP);
        }

        // fill_price from EntryFilled.avg_fill_price
        BounceRow ef = entryFilledByDateAndSymbol.getOrDefault(etDate, Map.of()).get(symbol);
        BigDecimal fillPrice = ef != null ? decimal(ef.subject(), "avg_fill_price") : null;

        // sell_price from PartialExitFilled (signal_id=flatten-next_session)
        BigDecimal sellPrice = sellPriceByDateAndSymbol.getOrDefault(etDate, Map.of()).get(symbol);

        // fill_pct = (sell_price - fill_price) / fill_price
        BigDecimal fillPct = null;
        if (fillPrice != null && fillPrice.signum() > 0 && sellPrice != null) {
          fillPct = sellPrice.subtract(fillPrice).divide(fillPrice, 4, RoundingMode.HALF_UP);
        }

        // state: "traded" if there's a fill_price (order was filled); "untraded" otherwise.
        String state = fillPrice != null ? "traded" : "untraded";

        historyRows.add(
            new HistoryRow(
                etDate,
                symbol,
                occ,
                askEntry,
                bidNextOpen,
                quotePct,
                fillPrice,
                sellPrice,
                fillPct,
                state));
      }
    }

    // -----------------------------------------------------------------------
    // Compose the result
    // -----------------------------------------------------------------------

    StrategyEntry strategyEntry =
        new StrategyEntry(
            strategyId, todayStr, "ok", sessionSkipReason, todayFunds, openLots, historyRows);

    return new StrategyResult("ok", List.of(strategyEntry));
  }

  // -------------------------------------------------------------------------
  // Helpers
  // -------------------------------------------------------------------------

  /**
   * Derives the entry state from the highest-priority row for a fund. Priority (descending):
   * EntryFilled > BounceEntryUnfilled > OrderSubmitted > BounceEntrySkipped.
   */
  private static EntryState entryState(BounceRow row) {
    if (row == null) {
      return new EntryState("recording_only", null, null, null, null, null, null, null);
    }
    JsonNode s = row.subject();
    return switch (row.kind()) {
      case KIND_ENTRY_FILLED ->
          new EntryState(
              "filled",
              null,
              null,
              whole(s, "filled_qty"),
              decimal(s, "limit_price"),
              decimal(s, "avg_fill_price"),
              text(s, "scheduled_exit_at"),
              row.at().toString());
      case KIND_ENTRY_UNFILLED ->
          new EntryState(
              "unfilled",
              text(s, "reason"),
              null,
              null,
              decimal(s, "limit_price"),
              null,
              null,
              row.at().toString());
      case KIND_ORDER_SUBMITTED ->
          new EntryState(
              "ordered",
              null,
              null,
              whole(s, "qty"),
              decimal(s, "limit_price"),
              null,
              null,
              row.at().toString());
      case KIND_ENTRY_SKIPPED ->
          new EntryState(
              "skipped",
              text(s, "reason"),
              text(s, "reason_code"),
              null,
              null,
              null,
              null,
              row.at().toString());
      default -> new EntryState("recording_only", null, null, null, null, null, null, null);
    };
  }

  /**
   * Returns whichever of two rows has higher entry-state priority. EntryFilled >
   * BounceEntryUnfilled > OrderSubmitted > BounceEntrySkipped > others.
   */
  private static BounceRow higherPriority(BounceRow a, BounceRow b) {
    return priority(b.kind()) > priority(a.kind()) ? b : a;
  }

  private static int priority(String kind) {
    return switch (kind) {
      case KIND_ENTRY_FILLED -> 4;
      case KIND_ENTRY_UNFILLED -> 3;
      case KIND_ORDER_SUBMITTED -> 2;
      case KIND_ENTRY_SKIPPED -> 1;
      default -> 0;
    };
  }

  static String text(JsonNode subject, String key) {
    if (subject == null) {
      return null;
    }
    JsonNode v = subject.get(key);
    return v == null || v.isNull() ? null : v.asText();
  }

  static BigDecimal decimal(JsonNode subject, String key) {
    if (subject == null) {
      return null;
    }
    JsonNode v = subject.get(key);
    if (v == null || v.isNull()) {
      return null;
    }
    if (v.isNumber()) {
      return v.decimalValue();
    }
    try {
      return new BigDecimal(v.asText().trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Long whole(JsonNode subject, String key) {
    BigDecimal v = decimal(subject, key);
    return v == null ? null : v.longValue();
  }
}

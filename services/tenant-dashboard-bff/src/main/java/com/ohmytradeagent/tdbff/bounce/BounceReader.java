package com.ohmytradeagent.tdbff.bounce;

import com.fasterxml.jackson.databind.JsonNode;
import com.ohmytradeagent.tdbff.positions.PositionsReader.OpenPosition;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 *   <li>{@code PartialExitFilled} — the overnight lot was sold (all signal_ids counted).
 *   <li>{@code NextSessionFlattened} — the terminal close confirmation.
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
   *
   * <p>{@code pickReason} is non-null when the entry {@link BounceQuote} had no {@code occ}
   * (contract pick failed); it carries the {@code reason} field from that quote.
   *
   * <p>{@code ruleSignal}, {@code ratio}, {@code targetPremium} are v2 fields; they are null on
   * rows written before the v2 deploy.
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
      String pickReason,
      String ruleSignal,
      BigDecimal ratio,
      BigDecimal targetPremium,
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
      /** Whether the open-positions read succeeded. {@code "ok"} or {@code "unknown"}. */
      String openStatus,
      List<HistoryRow> history) {}

  /**
   * Top-level result. {@code status} is {@code "ok"} when the derivation completed normally, or
   * {@code "unknown"} when the row cap was hit.
   */
  public record StrategyResult(String status, List<StrategyEntry> strategies) {}

  // -------------------------------------------------------------------------
  // Sell-fill accumulator (replaces three parallel maps)
  // -------------------------------------------------------------------------

  /** Accumulates deduped sell fills for one position workflow. */
  private static final class SellFillAccum {
    final Set<String> seenKeys = new HashSet<>();
    final List<Long> qtys = new ArrayList<>();
    final List<BigDecimal> prices = new ArrayList<>();

    void add(String dedupeKey, long qty, BigDecimal price) {
      if (seenKeys.add(dedupeKey)) {
        qtys.add(qty);
        prices.add(price);
      }
    }
  }

  // -------------------------------------------------------------------------
  // Derivation
  // -------------------------------------------------------------------------

  /** Convenience overload: derive without open positions (useful for unit tests). */
  public static StrategyResult derive(String strategyId, List<BounceRow> rows, LocalDate today) {
    return derive(strategyId, rows, today, List.of(), "ok");
  }

  /** Convenience overload: derive without an explicit openStatus (defaults to "ok"). */
  public static StrategyResult derive(
      String strategyId, List<BounceRow> rows, LocalDate today, List<OpenPosition> openPositions) {
    return derive(strategyId, rows, today, openPositions, "ok");
  }

  /**
   * Derives the bounce view for one strategy from literal audit rows and open-position state.
   *
   * <p>Returns {@code status="unknown"} when {@code rows} is null (the caller saw the cap). Returns
   * an empty {@code strategies} list when neither {@code BounceDecision} nor {@code
   * BounceSessionSkip} rows exist (the page hides the section). Otherwise returns one {@code
   * StrategyEntry} (always one — the caller invokes this method per strategy). {@code openStatus}
   * is passed through to the {@link StrategyEntry} so the caller does not need to rebuild the
   * record after the fact.
   */
  public static StrategyResult derive(
      String strategyId,
      List<BounceRow> rows,
      LocalDate today,
      List<OpenPosition> openPositions,
      String openStatus) {

    if (rows == null) {
      return new StrategyResult("unknown", List.of());
    }

    // Show the strategy when it has any bounce activity row (Decision or Skip).
    boolean hasBounceActivity = false;
    for (BounceRow r : rows) {
      if (KIND_DECISION.equals(r.kind()) || KIND_SESSION_SKIP.equals(r.kind())) {
        hasBounceActivity = true;
        break;
      }
    }
    if (!hasBounceActivity) {
      return new StrategyResult("ok", List.of());
    }

    // -----------------------------------------------------------------------
    // Build wfId → et_date map first (single map, no "@wf:" trick).
    // This lets BounceQuote rows be indexed directly by et_date.
    // -----------------------------------------------------------------------

    Map<String, String> wfToEtDate = new LinkedHashMap<>();
    for (BounceRow r : rows) {
      if (KIND_DECISION.equals(r.kind())) {
        String etDate = text(r.subject(), "et_date");
        if (etDate != null && r.workflowId() != null) {
          wfToEtDate.put(r.workflowId(), etDate);
        }
      }
    }
    for (BounceRow r : rows) {
      if (KIND_SESSION_SKIP.equals(r.kind()) && r.workflowId() != null) {
        String etDate = r.at().atZone(ET).toLocalDate().toString();
        wfToEtDate.putIfAbsent(r.workflowId(), etDate);
      }
    }

    // -----------------------------------------------------------------------
    // Partition rows by role
    // -----------------------------------------------------------------------

    // Session-level rows: BounceSessionSkip grouped by ET date, keyed by date string.
    Map<String, String> skipByDate = new LinkedHashMap<>(); // et_date → reason
    // Per-(et_date, symbol) decision rows — keep last seen.
    Map<String, Map<String, BounceRow>> decisionByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) entry BounceQuote rows (indexed directly by et_date).
    Map<String, Map<String, BounceRow>> entryQuoteByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) next_open BounceQuote rows.
    Map<String, Map<String, BounceRow>> nextOpenQuoteByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) entry-state rows: last decisive kind wins.
    Map<String, Map<String, BounceRow>> entryStateByDateAndSymbol = new LinkedHashMap<>();
    // Per-(et_date, symbol) EntryFilled rows — for fill_price and scheduled_exit_at.
    Map<String, Map<String, BounceRow>> entryFilledByDateAndSymbol = new LinkedHashMap<>();
    // Per-position-workflow sell fills (all signal_ids), deduped by (broker_order_id, qty_filled,
    // remaining_qty_after).
    Map<String, SellFillAccum> sellFillsByWfId = new LinkedHashMap<>();

    for (BounceRow r : rows) {
      String wfId = r.workflowId();
      String kind = r.kind();
      JsonNode s = r.subject();

      switch (kind) {
        case KIND_SESSION_SKIP -> {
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
          String etDate = wfId != null ? wfToEtDate.get(wfId) : null;
          if (symbol != null && mark != null && etDate != null) {
            if ("entry".equals(mark)) {
              entryQuoteByDateAndSymbol
                  .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                  .put(symbol, r);
            } else if ("next_open".equals(mark)) {
              nextOpenQuoteByDateAndSymbol
                  .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                  .put(symbol, r);
            }
          }
        }

        case KIND_ENTRY_SKIPPED, KIND_ORDER_SUBMITTED, KIND_ENTRY_UNFILLED -> {
          String etDate = text(s, "et_date");
          String symbol = text(s, "symbol");
          if (etDate != null && symbol != null) {
            entryStateByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .merge(symbol, r, BounceReader::higherPriority);
          }
        }

        case KIND_ENTRY_FILLED -> {
          String etDate = text(s, "et_date");
          String symbol = text(s, "symbol");
          if (etDate != null && symbol != null) {
            entryFilledByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .put(symbol, r);
            entryStateByDateAndSymbol
                .computeIfAbsent(etDate, k -> new LinkedHashMap<>())
                .merge(symbol, r, BounceReader::higherPriority);
          }
        }

        case KIND_PARTIAL_EXIT_FILLED -> {
          // Collect ALL PartialExitFilled rows (any signal_id).
          // Dedup by (broker_order_id, qty_filled, remaining_qty_after) to survive Temporal
          // retries.
          if (wfId != null) {
            String brokerId = text(s, "broker_order_id");
            Long qtyFilled = whole(s, "qty_filled");
            Long remainingAfter = whole(s, "remaining_qty_after");
            BigDecimal price = decimal(s, "avg_fill_price");
            if (qtyFilled != null && qtyFilled > 0 && price != null) {
              String dedupeKey = brokerId + ":" + qtyFilled + ":" + remainingAfter;
              sellFillsByWfId
                  .computeIfAbsent(wfId, k -> new SellFillAccum())
                  .add(dedupeKey, qtyFilled, price);
            }
          }
        }

        default -> {
          // NextSessionFlattened and others — context only.
        }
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

      BounceRow entryQuoteRow =
          entryQuoteByDateAndSymbol.getOrDefault(todayStr, Map.of()).get(symbol);
      String occ = entryQuoteRow != null ? text(entryQuoteRow.subject(), "occ") : null;
      BigDecimal bid = entryQuoteRow != null ? decimal(entryQuoteRow.subject(), "bid") : null;
      BigDecimal ask = entryQuoteRow != null ? decimal(entryQuoteRow.subject(), "ask") : null;
      // Carry the entry BounceQuote's reason as pick_reason when no contract was found.
      String pickReason =
          (occ == null && entryQuoteRow != null) ? text(entryQuoteRow.subject(), "reason") : null;

      BounceRow stateRow = entryStateByDateAndSymbol.getOrDefault(todayStr, Map.of()).get(symbol);
      EntryState entryState = entryState(stateRow);

      todayFunds.add(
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
              pickReason,
              text(ds, "rule_signal"),
              decimal(ds, "ratio"),
              decimal(ds, "target_premium"),
              entryState));
    }

    // -----------------------------------------------------------------------
    // Open lots filtered by strategy_id only (not bounce/ signal prefix).
    // scheduled_exit_at falls back to EntryFilled matching option_symbol.
    // -----------------------------------------------------------------------

    // Index EntryFilled by position_workflow_id for primary lookup.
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

      String scheduledExitAt = null;
      // Primary: match by position_workflow_id
      BounceRow ef = entryFilledByPositionWfId.get(pos.workflowId());
      if (ef == null) {
        // Fallback: match by contract_symbol (option_symbol field in EntryFilled subject)
        ef = findEntryFilledByOptionSymbol(entryFilledByDateAndSymbol, pos.contractSymbol());
      }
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
    // History: days with an entry BounceQuote with a non-null occ; newest first.
    // Sell price is quantity-weighted across all matching PartialExitFilled rows.
    // -----------------------------------------------------------------------

    List<HistoryRow> historyRows = new ArrayList<>();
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
        // Skip days where no contract was picked (no entry BounceQuote with an occ).
        BounceRow eq = entryQuoteByDateAndSymbol.getOrDefault(etDate, Map.of()).get(symbol);
        if (eq == null) {
          continue;
        }
        String occ = text(eq.subject(), "occ");
        if (occ == null) {
          continue;
        }

        BigDecimal askEntry = decimal(eq.subject(), "ask");

        BounceRow nq = nextOpenQuoteByDateAndSymbol.getOrDefault(etDate, Map.of()).get(symbol);
        BigDecimal bidNextOpen = nq != null ? decimal(nq.subject(), "bid") : null;

        BigDecimal quotePct = null;
        if (askEntry != null && askEntry.signum() > 0 && bidNextOpen != null) {
          quotePct = bidNextOpen.subtract(askEntry).divide(askEntry, 4, RoundingMode.HALF_UP);
        }

        BounceRow ef = entryFilledByDateAndSymbol.getOrDefault(etDate, Map.of()).get(symbol);
        BigDecimal fillPrice = ef != null ? decimal(ef.subject(), "avg_fill_price") : null;
        Long entryFilledQty = ef != null ? whole(ef.subject(), "filled_qty") : null;

        // Compute quantity-weighted sell price from all matching PartialExitFilled rows,
        // keyed by the position workflow id from EntryFilled.
        BigDecimal sellPrice = null;
        if (ef != null) {
          String posWfId = text(ef.subject(), "position_workflow_id");
          sellPrice = computeWeightedSellPrice(posWfId, entryFilledQty, sellFillsByWfId);
        }

        BigDecimal fillPct = null;
        if (fillPrice != null && fillPrice.signum() > 0 && sellPrice != null) {
          fillPct = sellPrice.subtract(fillPrice).divide(fillPrice, 4, RoundingMode.HALF_UP);
        }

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

    // Sort history newest first.
    historyRows.sort(Comparator.comparing(HistoryRow::etDate).reversed());

    // -----------------------------------------------------------------------
    // Compose the result.
    // -----------------------------------------------------------------------

    StrategyEntry strategyEntry =
        new StrategyEntry(
            strategyId,
            todayStr,
            "ok",
            sessionSkipReason,
            todayFunds,
            openLots,
            openStatus,
            historyRows);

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

  /**
   * Searches all EntryFilled rows for one whose {@code option_symbol} matches {@code
   * contractSymbol}. Returns the first match, or {@code null} if none found.
   */
  private static BounceRow findEntryFilledByOptionSymbol(
      Map<String, Map<String, BounceRow>> entryFilledByDateAndSymbol, String contractSymbol) {
    if (contractSymbol == null) {
      return null;
    }
    for (Map<String, BounceRow> bySymbol : entryFilledByDateAndSymbol.values()) {
      for (BounceRow r : bySymbol.values()) {
        if (contractSymbol.equals(text(r.subject(), "option_symbol"))) {
          return r;
        }
      }
    }
    return null;
  }

  /**
   * Computes the quantity-weighted sell price from all PartialExitFilled rows collected for the
   * position workflow. Returns {@code null} when the total sold quantity is less than the entry
   * filled quantity (position not yet fully closed) or when there are no sell fills.
   *
   * @param posWfId the position workflow id from the EntryFilled subject
   * @param entryFilledQty the entry filled quantity; if null the qty check is skipped
   */
  private static BigDecimal computeWeightedSellPrice(
      String posWfId, Long entryFilledQty, Map<String, SellFillAccum> sellFillsByWfId) {
    if (posWfId == null) {
      return null;
    }
    SellFillAccum accum = sellFillsByWfId.get(posWfId);
    if (accum == null || accum.qtys.isEmpty()) {
      return null;
    }
    long totalQty = 0;
    BigDecimal totalWeighted = BigDecimal.ZERO;
    for (int i = 0; i < accum.qtys.size(); i++) {
      long q = accum.qtys.get(i);
      totalQty += q;
      totalWeighted = totalWeighted.add(accum.prices.get(i).multiply(BigDecimal.valueOf(q)));
    }
    if (totalQty <= 0) {
      return null;
    }
    // Only report the sell price when the sold quantity covers the entry filled quantity.
    if (entryFilledQty != null && totalQty < entryFilledQty) {
      return null;
    }
    return totalWeighted.divide(BigDecimal.valueOf(totalQty), 4, RoundingMode.HALF_UP);
  }
}

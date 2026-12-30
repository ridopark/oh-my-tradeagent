package com.ohmytradeagent.tdbff.watchlist;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Record4;
import org.jooq.Result;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * What this account's watchlist engine did today with each leg (one ticker and side), from the
 * orchestrator's {@code audit_log}: bought (open or closed, how it exited and for what result), or
 * not bought and why. /live shows it under each idea because "TRIGGERED" comes from 1-minute bars
 * and says nothing about the engine: on 2026-12-21 three triggered ideas looked like missed entries
 * while AAPL had been bought and stopped out and the QQQ put and MSFT call had been rejected.
 *
 * <p>Three workflows write the rows, all under the tenant and {@code watchlist-trigger-v1}:
 *
 * <ul>
 *   <li>the leg, {@code t-<tenant>/s-watchlist-trigger-v1/wl/<date>/<TICKER>/<C|P>}: rejected,
 *       skipped, cancelled, ordered, filled or unfilled;
 *   <li>the position it started, {@code .../pos/<OCC>/<signal id>}, linked to the leg by the
 *       contract the leg ordered (the id carries the OCC): the true entered quantity ({@code
 *       EntryFilled} on the leg can be only the first slice of a split fill), the exits and whether
 *       it closed;
 *   <li>the day's session, {@code .../wl/<date>/session}: which list the engine armed. It arms ONE
 *       list a day, the posted one or the replicated one, so an outcome belongs to that list only.
 * </ul>
 *
 * <p>Read-only, one query per call. Throws on a database error, or a day past {@link #MAX_ROWS}, so
 * the caller can say the outcome is unknown rather than show every idea as untouched.
 */
@Component
public class WatchlistLegOutcomes {

  static final String STRATEGY_ID = "watchlist-trigger-v1";

  /**
   * A day is a few dozen rows; the cap only bounds a runaway. A read that reaches it is missing
   * part of the day (an entry, a close), so it fails and the page says unknown rather than derive
   * outcomes from part of it.
   */
  static final int MAX_ROWS = 5000;

  /** The entry signal id ManualEntryController gives /live's own buys ({@code manual:<key>}). */
  private static final String MANUAL_SIGNAL_PREFIX = "manual:";

  // Leg workflow (WatchlistTriggerWorkflowImpl).
  private static final String FIRE_REJECTED = "TriggerFireRejected";
  private static final String SKIPPED = "TriggerSkipped";
  private static final String CANCELLED = "TriggerCancelled";
  private static final String ORDER_SUBMITTED = "OrderSubmitted";
  private static final String ENTRY_FILLED = "EntryFilled";
  private static final String ENTRY_UNFILLED = "TriggerEntryUnfilled";
  // Position workflow (PositionWorkflowImpl).
  private static final String POSITION_ENTERED = "PositionEntered";
  private static final String ENTRY_INCREASED = "PositionEntryIncreased";
  private static final String EXIT_FILLED = "PartialExitFilled";
  private static final String POSITION_CLOSED = "PositionClosed";
  // Session workflow (WatchlistTriggerSessionWorkflowImpl).
  private static final String SESSION_STARTED = "WatchlistSessionStarted";
  private static final String REPLICA_BUILT = "WatchlistReplicaBuilt";

  private static final List<String> KINDS =
      List.of(
          FIRE_REJECTED,
          SKIPPED,
          CANCELLED,
          ORDER_SUBMITTED,
          ENTRY_FILLED,
          ENTRY_UNFILLED,
          POSITION_ENTERED,
          ENTRY_INCREASED,
          EXIT_FILLED,
          POSITION_CLOSED,
          SESSION_STARTED,
          REPLICA_BUILT);

  /**
   * One exit order's fills, merged: the rule that sold, how many, their average price and the time
   * of the last fill.
   */
  public record Exit(String rule, long qty, BigDecimal price, Instant at) {}

  /**
   * One leg's outcome. {@code state}: rejected, skipped, cancelled (the watch ended without a
   * fire), ordered (waiting for the fill), unfilled, open or closed. {@code at} is when the engine
   * acted: the order, the rejection, the skip or the cancel. A rejection carries the audit's {@code
   * reason} and {@code detail} codes and, when the audit has them, the risk gate's {@code
   * reasonCode} and the {@code bid}/{@code ask}/{@code tick} it judged. An order carries its {@code
   * optionSymbol}, {@code qty} and {@code limitPrice}; a bought leg also the true entered {@code
   * qty}, the {@code entryPrice}, its {@code exits} and {@code resultPct}, the result on the
   * contracts sold so far. Fields that do not apply are null; {@code exits} is never null.
   */
  public record LegOutcome(
      String state,
      Instant at,
      String reason,
      String detail,
      String reasonCode,
      BigDecimal bid,
      BigDecimal ask,
      BigDecimal tick,
      String optionSymbol,
      Long qty,
      BigDecimal limitPrice,
      BigDecimal entryPrice,
      List<Exit> exits,
      BigDecimal resultPct) {}

  /**
   * {@code list}: which list the engine armed for the day, {@code posted}, {@code replicated} or
   * {@code none}. {@code legs}: the outcome per {@link #key leg}; a leg the engine has not acted on
   * yet has none.
   */
  public record Day(String list, Map<String, LegOutcome> legs) {}

  /** One audit row. */
  record Row(Instant at, String kind, String workflowId, JsonNode subject) {}

  /** The leg key an idea is matched on: its ticker and side ({@code C} above, {@code P} below). */
  static String key(String ticker, String right) {
    return ticker + "/" + right;
  }

  private final DSLContext orchestratorDsl;
  private final ObjectMapper objectMapper;

  public WatchlistLegOutcomes(
      @Qualifier("orchestratorDsl") DSLContext orchestratorDsl, ObjectMapper objectMapper) {
    this.orchestratorDsl = orchestratorDsl;
    this.objectMapper = objectMapper;
  }

  /** The tenant's outcomes for the ET day {@code etDate}. Throws on a database error. */
  public Day read(String tenantId, LocalDate etDate) {
    OffsetDateTime from = etDate.atStartOfDay(WatchlistToday.ET).toOffsetDateTime();
    OffsetDateTime to = etDate.plusDays(1).atStartOfDay(WatchlistToday.ET).toOffsetDateTime();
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
                    .and(DSL.field("strategy_id", String.class).eq(STRATEGY_ID))
                    .and(DSL.field("occurred_at", OffsetDateTime.class).ge(from))
                    .and(DSL.field("occurred_at", OffsetDateTime.class).lt(to))
                    .and(DSL.field("kind", String.class).in(KINDS)))
            .orderBy(DSL.field("occurred_at").asc(), DSL.field("id").asc())
            .limit(MAX_ROWS)
            .fetch();
    if (fetched.size() >= MAX_ROWS) {
      throw new IllegalStateException(
          "watchlist outcome read hit its "
              + MAX_ROWS
              + "-row cap tenant="
              + tenantId
              + " et_date="
              + etDate);
    }
    List<Row> rows = new ArrayList<>(fetched.size());
    for (Record4<OffsetDateTime, String, String, String> r : fetched) {
      rows.add(new Row(r.value1().toInstant(), r.value2(), r.value3(), parse(r.value4())));
    }
    return derive(tenantId, etDate, rows);
  }

  private JsonNode parse(String subject) {
    try {
      return objectMapper.readTree(subject);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("audit_log.subject is not JSON", e);
    }
  }

  /**
   * The day's outcomes from its rows, oldest first. Rows of any other tenant or day are ignored.
   */
  static Day derive(String tenantId, LocalDate etDate, List<Row> rows) {
    String base = WorkflowIds.tenantStrategy(tenantId, STRATEGY_ID);
    String dayPrefix = base + "/wl/" + etDate + "/";
    String session = dayPrefix + "session";
    String positionPrefix = base + "/pos/";
    Map<String, List<Row>> legs = new LinkedHashMap<>();
    Map<String, List<Row>> positions = new LinkedHashMap<>();
    boolean armed = false;
    boolean replicated = false;
    for (Row r : rows) {
      String wf = r.workflowId();
      if (wf == null) {
        continue;
      }
      if (wf.equals(session)) {
        armed = true;
        replicated |= REPLICA_BUILT.equals(r.kind());
      } else if (wf.startsWith(dayPrefix)) {
        String[] leg = wf.substring(dayPrefix.length()).split("/");
        if (leg.length == 2) {
          legs.computeIfAbsent(key(leg[0], leg[1]), k -> new ArrayList<>()).add(r);
        }
      } else if (wf.startsWith(positionPrefix)) {
        positions.computeIfAbsent(wf, k -> new ArrayList<>()).add(r);
      }
    }
    Map<String, LegOutcome> outcomes = new LinkedHashMap<>();
    legs.forEach(
        (k, legRows) -> {
          LegOutcome o = outcome(legRows, positions);
          if (o != null) {
            outcomes.put(k, o);
          }
        });
    // Leg rows without a session row still came from a session, and posted is the default list.
    String list = replicated ? "replicated" : armed || !legs.isEmpty() ? "posted" : "none";
    return new Day(list, outcomes);
  }

  /**
   * The latest decisive event wins. An order is the last thing a leg does (it fires once), so it
   * outranks any rejection before it, such as a refused confirm the leg kept watching after; a
   * cancel at the end of the watch only counts when nothing else happened.
   */
  private static LegOutcome outcome(List<Row> leg, Map<String, List<Row>> positions) {
    Row order = last(leg, ORDER_SUBMITTED);
    if (order != null) {
      return ordered(leg, order, positions);
    }
    Row decided = null;
    for (Row r : leg) {
      if (FIRE_REJECTED.equals(r.kind()) || SKIPPED.equals(r.kind())) {
        decided = r;
      }
    }
    if (decided != null) {
      JsonNode s = decided.subject();
      return new LegOutcome(
          FIRE_REJECTED.equals(decided.kind()) ? "rejected" : "skipped",
          decided.at(),
          text(s, "reason"),
          text(s, "detail"),
          text(s, "reason_code"),
          decimal(s, "bid"),
          decimal(s, "ask"),
          decimal(s, "tick"),
          null,
          null,
          null,
          null,
          List.of(),
          null);
    }
    Row cancelled = last(leg, CANCELLED);
    if (cancelled == null) {
      return null;
    }
    return new LegOutcome(
        "cancelled",
        cancelled.at(),
        text(cancelled.subject(), "reason"),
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

  private static LegOutcome ordered(List<Row> leg, Row order, Map<String, List<Row>> positions) {
    JsonNode o = order.subject();
    String occ = text(o, "option_symbol");
    BigDecimal limit = decimal(o, "limit_price");
    Position p = position(occ, positions);
    if (p != null) {
      return new LegOutcome(
          p.closed() ? "closed" : "open",
          order.at(),
          null,
          null,
          null,
          null,
          null,
          null,
          occ,
          p.qty(),
          limit,
          p.entryPrice(),
          p.exits(),
          resultPct(p.entryPrice(), p.exits()));
    }
    Row fill = null;
    for (Row r : leg) {
      Long filled = whole(r.subject(), "filled_qty");
      if (ENTRY_FILLED.equals(r.kind()) && filled != null && filled > 0) {
        fill = r;
      }
    }
    if (fill != null) {
      // Filled, and the position has not reported yet. The leg's fill can be the first slice of a
      // split fill, so this stands only until PositionEntered lands with the true quantity.
      return new LegOutcome(
          "open",
          order.at(),
          null,
          null,
          null,
          null,
          null,
          null,
          occ,
          whole(fill.subject(), "filled_qty"),
          limit,
          decimal(fill.subject(), "avg_fill_price"),
          List.of(),
          null);
    }
    return new LegOutcome(
        last(leg, ENTRY_UNFILLED) != null ? "unfilled" : "ordered",
        order.at(),
        null,
        null,
        null,
        null,
        null,
        null,
        occ,
        whole(o, "qty"),
        limit,
        null,
        List.of(),
        null);
  }

  private record Position(
      Instant enteredAt, long qty, BigDecimal entryPrice, List<Exit> exits, boolean closed) {}

  /**
   * The engine's position entered today on {@code occ}: the earliest, if recon adopted the lot
   * under a second id. A position with no PositionEntered today is an earlier day's lot, and one
   * the operator bought through /live (the row's Buy button can buy the same contract under this
   * strategy) is not the engine's; neither is linked.
   */
  private static Position position(String occ, Map<String, List<Row>> positions) {
    if (occ == null) {
      return null;
    }
    String wanted = occ.replace(" ", "");
    Position found = null;
    for (Map.Entry<String, List<Row>> e : positions.entrySet()) {
      String positionOcc = WorkflowIds.occFromPosition(e.getKey());
      if (positionOcc == null || !positionOcc.replace(" ", "").equals(wanted)) {
        continue;
      }
      String signalId = WorkflowIds.entrySignalIdFromPosition(e.getKey());
      if (signalId != null && signalId.startsWith(MANUAL_SIGNAL_PREFIX)) {
        continue;
      }
      Position p = summarize(e.getValue());
      if (p != null && (found == null || p.enteredAt().isBefore(found.enteredAt()))) {
        found = p;
      }
    }
    return found;
  }

  private static Position summarize(List<Row> rows) {
    Row entered = last(rows, POSITION_ENTERED);
    if (entered == null) {
      return null;
    }
    Long enteredQty = whole(entered.subject(), "qty");
    long qty = enteredQty == null ? 0L : enteredQty;
    BigDecimal entry = decimal(entered.subject(), "entry_premium");
    Map<String, ExitFills> exits = new LinkedHashMap<>();
    boolean closed = false;
    for (Row r : rows) {
      JsonNode s = r.subject();
      switch (r.kind()) {
        case ENTRY_INCREASED -> {
          Long added = whole(s, "qty_added");
          qty += added == null ? 0L : added;
          // The entry order's cumulative average: the running cost of the whole lot.
          BigDecimal average = decimal(s, "avg_fill_price");
          if (average != null) {
            entry = average;
          }
        }
        case EXIT_FILLED -> {
          // One exit order can fill in slices; they share its signal id.
          String signalId = text(s, "signal_id");
          exits
              .computeIfAbsent(String.valueOf(signalId), k -> new ExitFills(rule(signalId)))
              .add(whole(s, "qty_filled"), decimal(s, "avg_fill_price"), r.at());
        }
        case POSITION_CLOSED -> closed = true;
        default -> {}
      }
    }
    return new Position(
        entered.at(), qty, entry, exits.values().stream().map(ExitFills::exit).toList(), closed);
  }

  /** The exit rule from its signal id, as PositionWorkflowImpl names its exit legs. */
  static String rule(String signalId) {
    if (signalId == null) {
      return null;
    }
    // "<position workflow id>:watchlist-target" before 2026-12-30.
    if (signalId.endsWith("watchlist-target")) {
      return "target";
    }
    if (signalId.startsWith("flatten-")) {
      return signalId.substring("flatten-".length());
    }
    if (signalId.startsWith("trim:")) {
      return "trim";
    }
    return null;
  }

  private static final class ExitFills {
    private final String rule;
    private long qty;
    private long pricedQty;
    private BigDecimal proceeds = BigDecimal.ZERO;
    private Instant at;

    ExitFills(String rule) {
      this.rule = rule;
    }

    void add(Long filled, BigDecimal price, Instant when) {
      long q = filled == null ? 0L : filled;
      qty += q;
      if (price != null) {
        pricedQty += q;
        proceeds = proceeds.add(price.multiply(BigDecimal.valueOf(q)));
      }
      at = when;
    }

    Exit exit() {
      BigDecimal price =
          pricedQty == 0
              ? null
              : proceeds.divide(BigDecimal.valueOf(pricedQty), 4, RoundingMode.HALF_UP);
      return new Exit(rule, qty, price, at);
    }
  }

  /** The result in percent on every contract sold at a known price; null before any is. */
  private static BigDecimal resultPct(BigDecimal entry, List<Exit> exits) {
    if (entry == null || entry.signum() <= 0) {
      return null;
    }
    BigDecimal proceeds = BigDecimal.ZERO;
    long sold = 0;
    for (Exit e : exits) {
      if (e.price() != null) {
        proceeds = proceeds.add(e.price().multiply(BigDecimal.valueOf(e.qty())));
        sold += e.qty();
      }
    }
    if (sold == 0) {
      return null;
    }
    BigDecimal cost = entry.multiply(BigDecimal.valueOf(sold));
    return proceeds
        .subtract(cost)
        .multiply(BigDecimal.valueOf(100))
        .divide(cost, 2, RoundingMode.HALF_UP);
  }

  private static Row last(List<Row> rows, String kind) {
    Row found = null;
    for (Row r : rows) {
      if (kind.equals(r.kind())) {
        found = r;
      }
    }
    return found;
  }

  private static String text(JsonNode subject, String key) {
    JsonNode v = subject.get(key);
    return v == null || v.isNull() ? null : v.asText();
  }

  private static BigDecimal decimal(JsonNode subject, String key) {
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

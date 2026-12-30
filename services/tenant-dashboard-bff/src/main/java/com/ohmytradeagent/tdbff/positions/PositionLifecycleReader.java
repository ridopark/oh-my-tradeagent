package com.ohmytradeagent.tdbff.positions;

import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.tdbff.portfolio.BrokerPositionsClient;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * A position's entry and exit history from the audit trail: how much it ORIGINALLY entered (so
 * Holdings can show "entered -> remaining"), and how much it has already SOLD and for what (so the
 * row can show total money made, not only the paper gain on what is left).
 *
 * <p>The second half matters more than it sounds. {@code unrealized_pl} is {@code (mark - entry) x
 * remaining_qty x 100} — the REMAINING lot only — so a position that has been trimmed reports a
 * fraction of what it actually made. Live example: a prod_real GOOGL position entered 10 at 2.76
 * and sold 3 at 3.75, 3 at 4.25 and 2 at 6.07. It has banked $1,406, and the row shows roughly
 * $168.
 *
 * <p>Derived from the audit trail, which is the only correct source:
 *
 * <ul>
 *   <li>{@code trade_context.entry_qty} is NOT it. Its own schema calls it "remaining qty at first
 *       observation", and live data proves the difference — a prod_real SMCI position reads 2 there
 *       while it actually entered 21.
 *   <li>a lone {@code EntryFilled} is not it either: an entry can GROW after the first fill (#738
 *       books the rest of our own entry report as {@code PositionEntryIncreased}). That same
 *       position is EntryFilled 2 then +19.
 * </ul>
 *
 * So entered = sum(EntryFilled.filled_qty) + sum(PositionEntryIncreased.qty_added), per entry
 * signal AND contract. Keyed on {@code correlation_id}, which both kinds carry as the entry signal
 * id, plus {@code option_symbol}: every leg of a watchlist shares one signal id, so the signal
 * alone added a post's legs together (2026-12-30: 25 MSFT + 14 QQQ + 18 SPY shown as "57" on each
 * row).
 *
 * <p>FAIL-SOFT: any failure yields an empty map and the column falls back to showing the remaining
 * qty alone. A missing number must never cost the operator their Holdings table.
 */
@Component
public class PositionLifecycleReader {

  private static final Logger log = LoggerFactory.getLogger(PositionLifecycleReader.class);

  private final DSLContext orchestratorDsl;

  public PositionLifecycleReader(@Qualifier("orchestratorDsl") DSLContext orchestratorDsl) {
    this.orchestratorDsl = orchestratorDsl;
  }

  /**
   * What a position entered, what it has already sold, and what those sales brought in — keyed by
   * POSITION WORKFLOW ID.
   *
   * <p>{@code exitedQty} and {@code proceeds} count ONLY exits that carried a price. An exit whose
   * broker report had no avg_fill_price (#753 leaves it null) is excluded from BOTH, so the
   * realized figure derived from them stays internally consistent rather than counting quantity it
   * cannot value.
   */
  public record Lifecycle(
      long enteredQty,
      long exitedQty,
      java.math.BigDecimal proceeds,
      java.time.OffsetDateTime enteredAt) {

    /** For callers that do not need the entry time; {@code enteredAt} is unknown (null). */
    public Lifecycle(long enteredQty, long exitedQty, java.math.BigDecimal proceeds) {
      this(enteredQty, exitedQty, proceeds, null);
    }
  }

  /** One contract bought off one post. {@code occ} is space-free. */
  private record Leg(String signalId, String occ) {}

  /** One pass over the audit trail for every open position in the list. */
  public Map<String, Lifecycle> lifecycleByWorkflowId(
      String tenantId, Collection<String> positionWorkflowIds) {
    if (positionWorkflowIds.isEmpty()) {
      return Map.of();
    }
    // A LIST per leg: two open positions can parse to the same signal id and contract, and both
    // should
    // report the same entered quantity rather than one silently losing it.
    Map<Leg, List<String>> workflowsByLeg = new LinkedHashMap<>();
    for (String wf : positionWorkflowIds) {
      String signalId = WorkflowIds.entrySignalIdFromPosition(wf);
      if (signalId != null) {
        String occ = BrokerPositionsClient.compactOcc(WorkflowIds.occFromPosition(wf));
        workflowsByLeg.computeIfAbsent(new Leg(signalId, occ), k -> new ArrayList<>()).add(wf);
      }
    }
    if (workflowsByLeg.isEmpty()) {
      return Map.of();
    }
    try {
      Result<Record> rows =
          orchestratorDsl.fetch(
              "SELECT correlation_id, replace(subject->>'option_symbol', ' ', '') AS occ,"
                  + " COALESCE(SUM((subject->>'filled_qty')::bigint)"
                  + "   FILTER (WHERE kind = 'EntryFilled'), 0)"
                  + " + COALESCE(SUM((subject->>'qty_added')::bigint)"
                  + "   FILTER (WHERE kind = 'PositionEntryIncreased'), 0) AS entered,"
                  + " COALESCE(SUM((subject->>'qty_filled')::bigint)"
                  + "   FILTER (WHERE kind = 'PartialExitFilled'"
                  + "     AND subject->>'avg_fill_price' IS NOT NULL), 0) AS exited,"
                  + " COALESCE(SUM((subject->>'avg_fill_price')::numeric"
                  + "   * (subject->>'qty_filled')::bigint)"
                  + "   FILTER (WHERE kind = 'PartialExitFilled'"
                  + "     AND subject->>'avg_fill_price' IS NOT NULL), 0) AS proceeds,"
                  + " MIN(occurred_at) FILTER (WHERE kind = 'EntryFilled') AS entered_at"
                  + " FROM audit_log"
                  + " WHERE tenant_id = ? AND correlation_id = ANY(?)"
                  + "   AND kind IN ('EntryFilled', 'PositionEntryIncreased', 'PartialExitFilled')"
                  + " GROUP BY 1, 2",
              tenantId,
              workflowsByLeg.keySet().stream()
                  .map(Leg::signalId)
                  .distinct()
                  .toArray(String[]::new));
      Map<String, Lifecycle> out = new HashMap<>();
      for (Record r : rows) {
        Leg leg = new Leg(r.get(0, String.class), r.get(1, String.class));
        Long entered = r.get(2, Long.class);
        Long exited = r.get(3, Long.class);
        java.math.BigDecimal proceeds = r.get(4, java.math.BigDecimal.class);
        if (entered == null || entered <= 0) {
          continue;
        }
        Lifecycle lc =
            new Lifecycle(
                entered,
                exited == null ? 0L : exited,
                proceeds == null ? java.math.BigDecimal.ZERO : proceeds,
                r.get(5, java.time.OffsetDateTime.class));
        for (String wf : workflowsByLeg.getOrDefault(leg, List.of())) {
          out.put(wf, lc);
        }
      }
      return out;
    } catch (RuntimeException e) {
      log.debug("position-lifecycle read failed tenant={}: {}", tenantId, e.toString());
      return Map.of();
    }
  }
}

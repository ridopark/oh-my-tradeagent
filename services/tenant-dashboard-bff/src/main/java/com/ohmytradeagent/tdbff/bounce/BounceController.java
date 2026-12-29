package com.ohmytradeagent.tdbff.bounce;

import com.ohmytradeagent.tdbff.bounce.BounceReader.StrategyResult;
import com.ohmytradeagent.tdbff.web.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/bounce} — read-only Closing Bell Bounce view.
 *
 * <p>Response shape:
 *
 * <pre>{@code
 * {
 *   "tenant_id": "<tenantId>",
 *   "strategies": [
 *     {
 *       "strategy_id": "<strategyId>",
 *       "et_date": "<YYYY-MM-DD>",
 *       "status": "ok" | "unknown",
 *       "session_skip_reason": "<reason>" | null,
 *       "open_status": "ok" | "unknown",
 *       "funds": [
 *         {
 *           "symbol": "<SPY|QQQ|AAPL|MSFT|NVDA|AMZN|GOOGL|META|TSLA>",
 *           "decision": "<C|P|null>",
 *           "reason": "<skip reason or null>",
 *           "price": <number>,
 *           "prev_close": <number>,
 *           "change_pct": <number>,
 *           "ema10": <number>,
 *           "vix_close": <number>,
 *           "size_multiplier": <number>,
 *           "size_reason": "<full|half|...>",
 *           "occ": "<OCC string>",
 *           "bid": <number>,
 *           "ask": <number>,
 *           "expiry": "<YYYY-MM-DD>",
 *           "pick_reason": "<reason code or null>",
 *           "rule_signal": "<C|P|null>",
 *           "ratio": "<number or null>",
 *           "target_premium": "<number or null>",
 *           "entry": {
 *             "state": "recording_only|skipped|ordered|filled|unfilled",
 *             "reason": "<reason code or null>",
 *             "reason_code": "<risk reason code or null>",
 *             "qty": <number or null>,
 *             "limit_price": <number or null>,
 *             "fill_price": <number or null>,
 *             "scheduled_exit_at": "<ISO instant or null>",
 *             "at": "<ISO instant or null>"
 *           }
 *         }
 *       ],
 *       "open": [
 *         {
 *           "workflow_id": "<workflowId>",
 *           "contract_symbol": "<OCC>",
 *           "qty": <number>,
 *           "entry_premium": <number>,
 *           "scheduled_exit_at": "<ISO instant or null>"
 *         }
 *       ],
 *       "history": [
 *         {
 *           "et_date": "<YYYY-MM-DD>",
 *           "symbol": "<SPY|QQQ>",
 *           "occ": "<OCC string>",
 *           "ask_entry": <number>,
 *           "bid_next_open": <number>,
 *           "quote_pct": <number>,
 *           "fill_price": <number or null>,
 *           "sell_price": <number or null>,
 *           "fill_pct": <number or null>,
 *           "state": "untraded|traded"
 *         }
 *       ]
 *     }
 *   ]
 * }
 * }</pre>
 *
 * <p>No buttons, no mutations, no client islands. The dashboard renders this read-only.
 *
 * <p>When {@code status == "unknown"} the page shows "Bounce view unavailable" rather than an empty
 * table: a cap hit means the derivation is incomplete, never an empty history. When {@code
 * strategies} is empty the section is hidden (no bounce strategy yet active for this tenant).
 */
@RestController
@RequestMapping("/api/bounce")
public class BounceController {

  private static final ZoneId ET = ZoneId.of("America/New_York");

  private final BounceService bounceService;
  private final TenantContext ctx;

  public BounceController(BounceService bounceService, TenantContext ctx) {
    this.bounceService = bounceService;
    this.ctx = ctx;
  }

  /**
   * Returns today's bounce decisions, open lots and history for the tenant's bounce strategies.
   * "Today" is the current ET calendar date so yesterday's decision is never shown as today's.
   */
  @GetMapping
  public ResponseEntity<Map<String, Object>> bounce(HttpServletRequest req) {
    String tenantId = ctx.tenantId(req);
    LocalDate today = LocalDate.now(ET);
    StrategyResult result = bounceService.bounce(tenantId, today);

    List<Map<String, Object>> strategies =
        result.strategies().stream().map(BounceController::serializeStrategyEntry).toList();

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("tenant_id", tenantId);
    body.put("strategies", strategies);
    return ResponseEntity.ok(body);
  }

  private static Map<String, Object> serializeStrategyEntry(BounceReader.StrategyEntry entry) {
    List<Map<String, Object>> funds =
        entry.funds().stream().map(BounceController::serializeFund).toList();
    List<Map<String, Object>> open =
        entry.open().stream().map(BounceController::serializeLot).toList();
    List<Map<String, Object>> history =
        entry.history().stream().map(BounceController::serializeHistory).toList();

    Map<String, Object> m = new LinkedHashMap<>();
    m.put("strategy_id", entry.strategyId());
    m.put("et_date", entry.etDate());
    m.put("status", entry.status());
    m.put("session_skip_reason", entry.sessionSkipReason());
    m.put("open_status", entry.openStatus());
    m.put("funds", funds);
    m.put("open", open);
    m.put("history", history);
    return m;
  }

  private static Map<String, Object> serializeFund(BounceReader.FundRow fund) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("symbol", fund.symbol());
    m.put("decision", fund.decision());
    m.put("reason", fund.reason());
    m.put("price", fund.price());
    m.put("prev_close", fund.prevClose());
    m.put("change_pct", fund.changePct());
    m.put("ema10", fund.ema10());
    m.put("vix_close", fund.vixClose());
    m.put("size_multiplier", fund.sizeMultiplier());
    m.put("size_reason", fund.sizeReason());
    m.put("occ", fund.occ());
    m.put("bid", fund.bid());
    m.put("ask", fund.ask());
    m.put("expiry", fund.expiry());
    m.put("pick_reason", fund.pickReason());
    m.put("rule_signal", fund.ruleSignal());
    m.put("ratio", fund.ratio());
    m.put("target_premium", fund.targetPremium());
    m.put("entry", serializeEntryState(fund.entry()));
    return m;
  }

  private static Map<String, Object> serializeEntryState(BounceReader.EntryState entry) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("state", entry.state());
    m.put("reason", entry.reason());
    m.put("reason_code", entry.reasonCode());
    m.put("qty", entry.qty());
    m.put("limit_price", entry.limitPrice());
    m.put("fill_price", entry.fillPrice());
    m.put("scheduled_exit_at", entry.scheduledExitAt());
    m.put("at", entry.at());
    return m;
  }

  private static Map<String, Object> serializeLot(BounceReader.OpenLot lot) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("workflow_id", lot.workflowId());
    m.put("contract_symbol", lot.contractSymbol());
    m.put("qty", lot.qty());
    m.put("entry_premium", lot.entryPremium());
    m.put("scheduled_exit_at", lot.scheduledExitAt());
    return m;
  }

  private static Map<String, Object> serializeHistory(BounceReader.HistoryRow h) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("et_date", h.etDate());
    m.put("symbol", h.symbol());
    m.put("occ", h.occ());
    m.put("ask_entry", h.askEntry());
    m.put("bid_next_open", h.bidNextOpen());
    m.put("quote_pct", h.quotePct());
    m.put("fill_price", h.fillPrice());
    m.put("sell_price", h.sellPrice());
    m.put("fill_pct", h.fillPct());
    m.put("state", h.state());
    return m;
  }
}

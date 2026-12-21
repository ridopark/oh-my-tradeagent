package com.ohmytradeagent.contract.activities;

import com.ohmytradeagent.contract.EquityQuoteResult;
import com.ohmytradeagent.contract.GetEquityQuoteRequest;
import io.temporal.activity.ActivityInterface;

/**
 * PLAN-2026-12-21 Phase 2: the latest NBBO of an underlying stock, read by {@code
 * WatchlistTriggerWorkflow} when a BREAKOUT leg decides to fire, so one off-market trade print
 * cannot buy an option on its own. Implementation lives in {@code services/market-data} on the
 * {@code market-data} task queue; the orchestrator declares its stub against this interface.
 *
 * <p>Pure read. Never throws for a data problem: a failed read, a missing field or a quote older
 * than 15 seconds returns {@code status=UNAVAILABLE} with the reason in {@code error}, so the leg
 * rejects the fire and keeps watching instead of going into Temporal retry.
 */
@ActivityInterface
public interface GetEquityQuoteActivity {

  EquityQuoteResult getEquityQuote(GetEquityQuoteRequest req);
}

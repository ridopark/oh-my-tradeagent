package com.ohmytradeagent.contract.activities;

import io.temporal.activity.ActivityInterface;
import java.time.LocalDate;

/**
 * The per-ticker figures the replicated watchlist is computed from ({@code
 * StrategyConfig.watchlist_list_source = replicated}). Served by market-data-svc on the {@code
 * market-data} task queue.
 */
@ActivityInterface
public interface WatchlistReferenceActivity {

  /** Sessions whose true range is averaged into {@link Reference#avgRangePct}. */
  int RANGE_SESSIONS = 14;

  /**
   * The reference figures for {@code ticker} on {@code etDate}, or null when they are unusable:
   * fewer than {@link #RANGE_SESSIONS} + 1 daily bars before {@code etDate}, a non-positive prior
   * close, an average range outside (0, 1), or a failed read.
   */
  Reference reference(String ticker, LocalDate etDate);

  /**
   * @param priorClose close of the last session before {@code etDate}
   * @param avgRangePct mean true range of the {@link #RANGE_SESSIONS} sessions before {@code
   *     etDate}, as a fraction of {@code priorClose}
   * @param price close of the last 1-minute bar starting in [04:00, 09:15) New York time on {@code
   *     etDate}; {@code priorClose} when there is none
   */
  record Reference(double priorClose, double avgRangePct, double price) {}
}

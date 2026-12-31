package com.ohmytradeagent.orchestrator.domain;

import com.ohmytradeagent.contract.CopytradeSignalPayload;
import com.ohmytradeagent.contract.StrategyConfig;

/** Pure predicates over {@link StrategyConfig}. Determinism-safe — callable from workflow code. */
public final class StrategyConfigs {

  private StrategyConfigs() {}

  /**
   * Issue #336: the single source of truth for "is the notional-cap gate configured" — the
   * canonical {@code notional_cap_pct_of_capital_base} being set. The workflow's AccountSnapshot-
   * dispatch guard and {@code RiskActivitiesImpl#resolveNotionalCapPct} MUST agree on enablement:
   * if the guard skips the cash dispatch while the resolver still resolves a cap, {@code
   * checkNotionalCap} rejects every entry with {@code cash_unavailable} (the #336 regression). Keep
   * the two in lockstep through this predicate.
   *
   * <p>#338: the deprecated {@code notional_cap_pct_of_equity} alias was removed once every live
   * tenant had migrated. It is gone from the schema, so there is no second field to consult.
   */
  public static boolean notionalCapConfigured(StrategyConfig config) {
    return config.getNotionalCapPctOfCapitalBase() != null;
  }

  /**
   * True when capital-weight sizing should size from the broker account's live CASH balance rather
   * than the static global capital base. Back-compat: null/absent {@code capital_source} is treated
   * as {@code static} (the generated DTO also defaults the field to {@code static}), so this is
   * false unless the strategy explicitly opted into {@code account_cash}. The workflow uses this in
   * two lockstep places — the account-snapshot dispatch enablement (so cash is fetched even with no
   * notional cap) and the sizing-source switch — exactly as {@link #notionalCapConfigured} keeps
   * the dispatch guard and the notional-cap resolver in lockstep.
   */
  public static boolean accountCashSizing(StrategyConfig config) {
    return config.getCapitalSource() == StrategyConfig.CapitalSource.ACCOUNT_CASH;
  }

  /**
   * #790: {@code capital_source == account_equity} — size from live net-liquidation equity, with
   * {@code capital_weight} a plain fraction of the account. Used in the same two lockstep places as
   * {@link #accountCashSizing}: the account-snapshot dispatch enablement and the sizing-source
   * switch. Null/absent {@code capital_source} stays {@code static}; this is false unless the
   * strategy explicitly opted in.
   */
  public static boolean accountEquitySizing(StrategyConfig config) {
    return config.getCapitalSource() == StrategyConfig.CapitalSource.ACCOUNT_EQUITY;
  }

  /**
   * Issue #3: pick the per-side signal-age ceiling. BTO and AVG (treated as a buy-to-open variant
   * by the rest of the pipeline) use {@code max_signal_age_bto_secs}; STC uses {@code
   * max_signal_age_stc_secs}. The deprecated {@code max_signal_age_secs} is consulted only as a
   * last resort for back-compat with old fixtures/audit records. The schema's per-side fields are
   * required, so any value set in YAML is by definition an explicit per-strategy override; the
   * "explicit override above 120s" policy from Issue #3 is enforced at the configuration layer
   * (YAML review) rather than at runtime, because the schema cap of 3600s + the required field
   * already make any wide window visible in the diff.
   */
  public static long maxSignalAgeSecs(StrategyConfig config, CopytradeSignalPayload.Action action) {
    Long perSide =
        action == CopytradeSignalPayload.Action.STC
            ? config.getMaxSignalAgeStcSecs()
            : config.getMaxSignalAgeBtoSecs();
    if (perSide != null) {
      return perSide;
    }
    // Back-compat: only reached if per-side fields are absent (older fixtures).
    Long legacy = config.getMaxSignalAgeSecs();
    if (legacy != null) {
      return legacy;
    }
    // Defensive: both unset is a config error; fall back to the documented BTO default
    // rather than NPE in the hot path.
    return 30L;
  }
}

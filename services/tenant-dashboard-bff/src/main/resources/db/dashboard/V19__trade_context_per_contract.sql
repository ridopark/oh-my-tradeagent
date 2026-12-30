-- trade_context: one row per (signal, tenant, CONTRACT) instead of one per (signal, tenant).
--
-- Every leg of a watchlist shares one entry signal id, so the old primary key kept only the first
-- leg: the others had no recorded starting price or peak on /live (2026-12-30: SPY and QQQ, bought
-- off the same post as MSFT).
--
-- The contract is compared without spaces because the same OCC is written both padded
-- ('SPY   261231P00733000') and compact, and recon adoption may re-mint a position in the other
-- form. An expression cannot be part of a PRIMARY KEY, hence a unique index. Every existing row is
-- already unique on the narrower key, so this cannot fail on data.
--
-- The recorder's INSERT names this index as its ON CONFLICT arbiter. While only one of the two
-- services has rolled, that INSERT fails, is logged, and is retried on the next ~1-minute poll.
CREATE UNIQUE INDEX trade_context_leg_key
  ON trade_context (signal_id, tenant_id, (replace(contract_symbol, ' ', '')));
ALTER TABLE trade_context DROP CONSTRAINT trade_context_pkey;

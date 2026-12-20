-- The replicated watchlist (strategy setting watchlist_list_source = replicated): the author's
-- stock names and sides plus SPY and QQQ on both sides, with OUR levels and strikes. One shared
-- daily list (not per tenant): the first trigger session of the day builds and stores it, and
-- every later session arms the stored list, so all tenants trade the same levels.
--
-- One row per ET date; the first writer wins (ON CONFLICT (et_date) DO NOTHING). `ideas` has the
-- same shape as watchlist_daily.ideas: [{ticker, right: C|P, strike, direction: ABOVE|BELOW, level}].
CREATE TABLE watchlist_replica_daily (
  et_date            DATE         PRIMARY KEY,
  source_message_id  VARCHAR(64)  NOT NULL,
  ideas              JSONB        NOT NULL,
  recorded_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- The runtime role INSERTs and reads the stored list back (SELECT is also needed for the ON
-- CONFLICT arbiter on PG16); no UPDATE or DELETE — the day's list is write-once.
GRANT SELECT, INSERT ON watchlist_replica_daily TO orchestrator_runtime;

-- The tenant-dashboard BFF reads it as bff_readonly. That role is provisioned out of band (see
-- infra/secrets-template/secrets.template.yaml), so grant only where it exists — a dev or CI
-- database without it must still migrate.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bff_readonly') THEN
    GRANT SELECT ON watchlist_replica_daily TO bff_readonly;
  END IF;
END
$$;

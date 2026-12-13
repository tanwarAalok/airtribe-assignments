-- Performance lab. Run after seeding to ~1M ledger entries:
--   psql -f seed.sql -c "SELECT seed_demo_data(1000, 2000, 500000)"   -- 500k transfers = 1M entries
--   psql -f perf.sql
-- Adds one "whale" wallet with 150k incoming payments (so OFFSET 100000 is meaningful), then EXPLAINs
-- every reconciliation check, the statement query (OFFSET vs keyset cursor) and each fraud rule.
\timing off
\pset pager off

DO $$
DECLARE uid BIGINT; wid BIGINT; t0 BIGINT; payers BIGINT[];
BEGIN
    IF EXISTS (SELECT 1 FROM users WHERE email = 'whale@perf.test') THEN RETURN; END IF;
    PERFORM set_config('app.actor', 'perf', true);
    INSERT INTO users (name, email, phone, kyc_status) VALUES ('Whale', 'whale@perf.test', 'whale', 'VERIFIED') RETURNING id INTO uid;
    INSERT INTO accounts (user_id, kind, name) VALUES (uid, 'USER_WALLET', 'Main') RETURNING id INTO wid;
    SELECT max(id) INTO t0 FROM transfers;
    -- 1,000 well-funded wallets pay 150 x Rs 1 each: nobody gets near zero
    SELECT array_agg(id) INTO payers FROM (SELECT id FROM accounts WHERE kind = 'USER_WALLET' AND id <> wid
                                            AND balance > 1000000 ORDER BY id LIMIT 1000) p;
    INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, note, created_at)
    SELECT 'PEER', 'POSTED', 100, payers[1 + g % array_length(payers, 1)],
           wid, 'perf', now() - (g || ' seconds')::interval
      FROM generate_series(1, 150000) g;
    INSERT INTO ledger_entries (transfer_id, account_id, direction, amount, created_at)
    SELECT id, from_account_id, 'DEBIT', amount, created_at FROM transfers WHERE id > t0
    UNION ALL SELECT id, to_account_id, 'CREDIT', amount, created_at FROM transfers WHERE id > t0;
    UPDATE accounts a SET balance = a.balance + d.net
      FROM (SELECT account_id, SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END) net
              FROM ledger_entries WHERE transfer_id > t0 GROUP BY account_id) d WHERE a.id = d.account_id;
END $$;
ANALYZE;

SELECT count(*) AS ledger_entries FROM ledger_entries;
SELECT a.id AS whale_wallet FROM accounts a JOIN users u ON u.id = a.user_id WHERE u.email = 'whale@perf.test' \gset

\echo '=== Check 1: everything balances'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0), COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0) FROM ledger_entries;

\echo '=== Check 2: every transfer balances'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT transfer_id FROM ledger_entries GROUP BY transfer_id
HAVING SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END) <> 0;

\echo '=== Checks 3+4: stored balance = computed, no overdraft'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT a.id FROM accounts a
LEFT JOIN (SELECT account_id, SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END) AS net FROM ledger_entries GROUP BY account_id) e
  ON e.account_id = a.id
WHERE a.balance <> COALESCE(e.net, 0) OR (a.kind = 'USER_WALLET' AND COALESCE(e.net, 0) < 0);

\echo '=== Check 5a: posted transfers without entries'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT t.id FROM transfers t WHERE t.status IN ('POSTED', 'REVERSED')
AND NOT EXISTS (SELECT 1 FROM ledger_entries e WHERE e.transfer_id = t.id);

\echo '=== Check 5b: entries without a transfer'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT e.id FROM ledger_entries e LEFT JOIN transfers t ON t.id = e.transfer_id WHERE t.id IS NULL;

\echo '=== Statement page with OFFSET 100000'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT e.id, e.transfer_id, t.type, e.direction, e.amount, e.created_at, t.note
FROM ledger_entries e JOIN transfers t ON t.id = e.transfer_id
WHERE e.account_id = :whale_wallet ORDER BY e.created_at DESC, e.id DESC LIMIT 50 OFFSET 100000;

\echo '=== Same page with a keyset cursor on (created_at, id)'
SELECT created_at AS cur_ts, id AS cur_id FROM ledger_entries WHERE account_id = :whale_wallet
ORDER BY created_at DESC, id DESC LIMIT 1 OFFSET 99999 \gset
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT e.id, e.transfer_id, t.type, e.direction, e.amount, e.created_at, t.note
FROM ledger_entries e JOIN transfers t ON t.id = e.transfer_id
WHERE e.account_id = :whale_wallet AND (e.created_at, e.id) < (:'cur_ts'::timestamptz, :cur_id)
ORDER BY e.created_at DESC, e.id DESC LIMIT 50;

\echo '=== Fraud rule VELOCITY (index transfers_from_created_idx)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT count(*) FROM transfers WHERE from_account_id = 10 AND type = 'PEER' AND status <> 'CANCELLED'
AND created_at > now() - make_interval(mins => 10);

\echo '=== Fraud rule AMOUNT_SPIKE (index transfers_from_created_idx)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT avg(amount) FROM transfers WHERE from_account_id = 10 AND type = 'PEER'
AND status IN ('POSTED', 'REVERSED') AND created_at > now() - make_interval(days => 30);

\echo '=== Fraud rule NEW_PAYEE_LARGE (index transfers_from_to_idx)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)
SELECT EXISTS (SELECT 1 FROM transfers WHERE from_account_id = 10 AND to_account_id = 11
AND type = 'PEER' AND status IN ('POSTED', 'REVERSED'));

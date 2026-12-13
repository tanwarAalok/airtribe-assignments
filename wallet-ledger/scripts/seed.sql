-- Bulk demo data, written straight to the tables (fast) but obeying every ledger rule:
-- each transfer gets a balanced debit+credit, balances are derived from the entries, wallets never go negative.
--   psql -f seed.sql -c "SELECT seed_demo_data(1000, 2000, 100000)"
-- Every wallet gets one Rs 1,00,000 top-up; the remaining transfers are random Rs 1-10 peer payments,
-- far too small to overdraw anyone.
CREATE OR REPLACE FUNCTION seed_demo_data(p_users INT, p_wallets INT, p_transfers INT) RETURNS TEXT
LANGUAGE plpgsql AS $$
DECLARE
    tag     TEXT := to_char(clock_timestamp(), 'YYYYMMDDHH24MISSUS');
    cash_in BIGINT;
    uids    BIGINT[];
    wids    BIGINT[];
    t0      BIGINT;
BEGIN
    IF p_users < 1 OR p_wallets < 2 OR p_transfers < p_wallets THEN
        RAISE EXCEPTION 'need users >= 1, wallets >= 2, transfers >= wallets';
    END IF;
    PERFORM set_config('app.actor', 'seed', true);
    SELECT id INTO cash_in FROM accounts WHERE kind = 'SYSTEM_CASH_IN';
    SELECT COALESCE(max(id), 0) INTO t0 FROM transfers;

    WITH ins AS (
        INSERT INTO users (name, email, phone, kyc_status)
        SELECT 'Seed User ' || g, 'seed-' || tag || '-' || g || '@example.test', tag || '-' || g, 'VERIFIED'
          FROM generate_series(1, p_users) g
        RETURNING id)
    SELECT array_agg(id ORDER BY id) INTO uids FROM ins;

    WITH ins AS (
        INSERT INTO accounts (user_id, kind, name)
        SELECT uids[1 + (g - 1) % p_users], 'USER_WALLET', CASE WHEN g <= p_users THEN 'Main' ELSE 'Savings' END
          FROM generate_series(1, p_wallets) g
        RETURNING id)
    SELECT array_agg(id ORDER BY id) INTO wids FROM ins;

    INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, note, created_at)
    SELECT 'TOPUP', 'POSTED', 10000000, cash_in, w, 'seed top-up', now() - interval '90 days'
      FROM unnest(wids) w;

    INSERT INTO transfers (type, status, amount, from_account_id, to_account_id, note, created_at)
    SELECT 'PEER', 'POSTED', 100 + floor(random() * 900)::BIGINT,
           wids[a], wids[CASE WHEN b >= a THEN b + 1 ELSE b END],
           'seed payment', now() - random() * interval '60 days'
      FROM (SELECT 1 + floor(random() * p_wallets)::INT AS a,
                   1 + floor(random() * (p_wallets - 1))::INT AS b
              FROM generate_series(1, p_transfers - p_wallets)) s;

    INSERT INTO ledger_entries (transfer_id, account_id, direction, amount, created_at)
    SELECT id, from_account_id, 'DEBIT', amount, created_at FROM transfers WHERE id > t0
    UNION ALL
    SELECT id, to_account_id, 'CREDIT', amount, created_at FROM transfers WHERE id > t0;

    UPDATE accounts a SET balance = a.balance + d.net
      FROM (SELECT account_id, SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END) AS net
              FROM ledger_entries WHERE transfer_id > t0 GROUP BY account_id) d
     WHERE a.id = d.account_id;

    RETURN format('seeded %s users, %s wallets, %s transfers', p_users, p_wallets, p_transfers);
END $$;

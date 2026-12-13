# Isolation levels: the two-session lab

Run against Postgres 16 in the `db` container, with two separate `psql` sessions, **A** and **B**, interleaved.
The transcript below is the real output. To reproduce it, run [`scripts/isolation_lab.py`](../scripts/isolation_lab.py)
after `docker compose up` and the smoke-test users/wallets (wallet 4 = Asha, wallet 5 = Rahul):

```bash
python scripts/isolation_lab.py .
```

Statements in B with no `BEGIN` run in autocommit, so they commit immediately.

## 1. Read Committed (the default)

```
A=> BEGIN;
A=> SELECT id, balance FROM accounts WHERE id = 4;
       id | balance
      ----+---------
        4 |   97500
B=> UPDATE accounts SET balance = balance + 100 WHERE id = 4;  -- autocommit
A=> SELECT id, balance FROM accounts WHERE id = 4;
       id | balance
      ----+---------
        4 |   97600
A=> COMMIT;
```

**Yes, A sees a different value.** Under Read Committed each *statement* takes a fresh snapshot, so the
second SELECT sees B's committed update even though A never left its transaction (a *non-repeatable read*).
This is why the transfer code must not "read balance, check, write" under plain RC without a lock: the balance it
checked can be stale by the time it writes (see `NaiveTransferTest`: 100 of 100 transfers "succeeded" from ₹500).

## 2. Repeatable Read

```
A=> BEGIN ISOLATION LEVEL REPEATABLE READ;
A=> SELECT id, balance FROM accounts WHERE id = 4;
       id | balance
      ----+---------
        4 |   97600
B=> UPDATE accounts SET balance = balance + 100 WHERE id = 4;  -- autocommit
A=> SELECT id, balance FROM accounts WHERE id = 4;
       id | balance
      ----+---------
        4 |   97600
A=> UPDATE accounts SET balance = balance - 1 WHERE id = 4;
      ERROR:  could not serialize access due to concurrent update
A=> ROLLBACK;
```

**A keeps seeing 97600.** The snapshot is taken at A's first statement and kept for the whole transaction.
When A then tries to *write* the row that B changed after A's snapshot, Postgres refuses with a serialization
failure instead of silently overwriting B's update (no lost update). The client has to retry the whole transaction.

## 3. Serializable

Each session reads the combined balance of wallets 4 and 5, then debits a *different* wallet based on what it read.
No row is written by both, so Repeatable Read would let both commit (*write skew*).

```
A=> BEGIN ISOLATION LEVEL SERIALIZABLE;
B=> BEGIN ISOLATION LEVEL SERIALIZABLE;
A=> SELECT sum(balance) FROM accounts WHERE id IN (4, 5);
        sum
      --------
       100200
B=> SELECT sum(balance) FROM accounts WHERE id IN (4, 5);
        sum
      --------
       100200
A=> UPDATE accounts SET balance = balance - 100 WHERE id = 4;
B=> UPDATE accounts SET balance = balance - 100 WHERE id = 5;
A=> COMMIT;
B=> COMMIT;
      ERROR:  could not serialize access due to read/write dependencies among transactions
      DETAIL:  Reason code: Canceled on identification as a pivot, during commit attempt.
      HINT:  The transaction might succeed if retried.
```

**One of them is aborted at commit.** Serializable Snapshot Isolation tracks what each transaction *read* (SIREAD
locks), sees the read→write dependency cycle A ⇄ B, and cancels one transaction. No serial order of A and B would
give the same result, so one has to go. The error is SQLSTATE `40001`, and the app must retry it.

## 4. Repeatable Read with a join

```
A=> BEGIN ISOLATION LEVEL REPEATABLE READ;
A=> SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;
       id | balance |    name
      ----+---------+------------
        4 |   97600 | Asha Verma
B=> UPDATE accounts SET balance = balance + 100 WHERE id = 4;  -- autocommit
B=> UPDATE users SET name = 'Asha V. (renamed)' WHERE id = 1;  -- autocommit
A=> SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;
       id | balance |    name
      ----+---------+------------
        4 |   97600 | Asha Verma
A=> COMMIT;
A=> SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = 4;
       id | balance |       name
      ----+---------+-------------------
        4 |   97700 | Asha V. (renamed)
```

**Yes, the guarantee still holds across the join.** In Postgres the Repeatable Read snapshot belongs to the
whole *transaction*, not to a table or a statement. Every table A touches, joined or not, is read as of the same
instant. Only after COMMIT does a new transaction see both of B's changes. This is exactly why the nightly
reconciliation runs all its checks in one `REPEATABLE READ` transaction: check 1 (global sums) and check 3 (per-account
balances) see the same ledger even while transfers keep committing.

(The lab's net +200 paise on wallet 4 and the rename were put back afterwards, and the next reconciliation run was `OK`.)

## What the transfer path uses, and why

See the README, section "Which isolation level does a transfer run at?".

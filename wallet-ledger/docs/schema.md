# Schema design

The migration that builds all of this from an empty database is
[`V1__schema.sql`](../src/main/resources/db/migration/V1__schema.sql) (Flyway runs it on startup).

## 1. Nouns → tables

Every noun in the requirements, and whether it needed its own table:

| Noun | Table? | Why |
|---|---|---|
| user | **`users`** | Has its own attributes (name, email, phone, KYC status). |
| KYC status | no, column | A single value per user from a fixed set → `users.kyc_status` + `CHECK`. |
| wallet | **`accounts`** | Has a balance, an owner, a currency, and is what ledger entries point at. |
| system account (cash-in, cash-out, fee revenue) | **`accounts`** (same table) | Same shape as a wallet (an id that entries hit, a balance); differs only in `kind` and having no owner. See README Q2. |
| currency | no, column | INR only. `accounts.currency CHAR(3) CHECK (currency = 'INR')`: a table for one row is ceremony. |
| transfer | **`transfers`** | The business event: type, status, amount, time, from/to, note. |
| transfer type | no, column | Fixed set → `CHECK (type IN (...))`. |
| transfer status | no, column | Current value on `transfers.status`; its history is a separate noun (below). |
| ledger entry (debit/credit) | **`ledger_entries`** | Many per transfer; the actual money movement. |
| debit / credit | no, column | `ledger_entries.direction`. |
| reversal | no, self-reference | A reversal *is* a transfer (`type = 'REVERSAL'`) that points at the original via `transfers.reverses_transfer_id`. |
| balance | no, column | `accounts.balance`, a stored cache of the entries (README Q1). |
| statement | no | A query over `ledger_entries` for one account, newest first. |
| idempotency key | **`idempotency_keys`** | Stores user, key, request hash, status, and the saved response. |
| nightly job / run | **`reconciliation_runs`** | One row per run: start, end, status, counts. |
| mismatch | **`reconciliation_issues`** | One row per problem: check, id, expected, actual. |
| job lock | **`job_locks`** | A row per job to `SELECT … FOR UPDATE NOWAIT` on. |
| fraud rule | **`risk_rules`** | Thresholds must be data, not code. |
| flag (rule fired on a transfer) | **`risk_flags`** | Many per transfer; also stores the LLM label + explanation. |
| admin review / decision | no | It's a status change (`HELD` → `POSTED`/`CANCELLED`), captured by the audit log. |
| audit log of status changes | **`transfer_status_history`** | Who, when, from → to, for every status change. |
| question (statement Q&A) | no | Answered on the fly and never stored. Storing questions would be a new requirement. |

## 2. Attributes

Every table has a system-generated `BIGINT GENERATED ALWAYS AS IDENTITY` primary key. Table names are plural snake_case; column names are singular. All money is whole **paise** in `BIGINT`. Times are `TIMESTAMPTZ`.

## 3. Relationships and cardinality

| Pair | From the left | From the right | Cardinality | FK placement |
|---|---|---|---|---|
| users – accounts | a user has 0..many wallets | a wallet has exactly 1 owner; a system account has 0 | 1:M (optional on the account side) | `accounts.user_id` (nullable; `CHECK` ties null-ness to `kind`) |
| transfers – ledger_entries | a transfer has 2..many entries | an entry belongs to exactly 1 transfer | 1:M | `ledger_entries.transfer_id` |
| accounts – ledger_entries | an account has 0..many entries | an entry hits exactly 1 account | 1:M | `ledger_entries.account_id` |
| accounts – transfers (from / to) | an account is the source/destination of many transfers | a transfer has exactly 1 source and 1 destination | two 1:M | `transfers.from_account_id`, `transfers.to_account_id` |
| transfers – transfers (reversal) | a transfer is reversed by at most 1 reversal | a reversal reverses exactly 1 transfer | 1:1 (optional) | `transfers.reverses_transfer_id` `UNIQUE` |
| transfers – transfer_status_history | a transfer has 1..many status changes | a change belongs to 1 transfer | 1:M | `transfer_status_history.transfer_id` |
| transfers – risk_flags | a transfer has 0..many flags | a flag is on 1 transfer | 1:M | `risk_flags.transfer_id` |
| risk_rules – risk_flags | a rule fires 0..many times | a flag comes from 1 rule | 1:M | `risk_flags.rule_id` |
| transfers ↔ risk_rules | a transfer can trip many rules, a rule can fire on many transfers | | **M:N** | resolved by `risk_flags` as the mapping table (it also carries the flag's own data) |
| users – idempotency_keys | a user has many keys | a key belongs to 0..1 user (`NULL` for `POST /users` and admin calls) | 1:M | `idempotency_keys.user_id`, `UNIQUE NULLS NOT DISTINCT (user_id, key)` |
| reconciliation_runs – reconciliation_issues | a run has 0..many issues | an issue belongs to 1 run | 1:M | `reconciliation_issues.run_id` |

`transfers.from_account_id / to_account_id` duplicate what the entries say. I kept them on purpose: the fraud rules and the Q&A ask "who paid whom", and answering that from entries means a self-join on every transfer. The entries stay the source of truth for money, and reconciliation checks those, not these columns.

## 4. ER diagram

```mermaid
erDiagram
    users ||--o{ accounts : "owns (wallets only)"
    users ||--o{ idempotency_keys : "sends"
    accounts ||--o{ ledger_entries : "is hit by"
    accounts ||--o{ transfers : "from_account_id"
    accounts ||--o{ transfers : "to_account_id"
    transfers ||--|{ ledger_entries : "is written as (2+ lines)"
    transfers |o--o| transfers : "reverses_transfer_id"
    transfers ||--|{ transfer_status_history : "audit log"
    transfers ||--o{ risk_flags : "flagged by"
    risk_rules ||--o{ risk_flags : "fires as"
    reconciliation_runs ||--o{ reconciliation_issues : "finds"

    users { bigint id PK
        text name
        text email UK
        text phone UK
        text kyc_status }
    accounts { bigint id PK
        bigint user_id FK "null for system accounts"
        text kind "USER_WALLET | SYSTEM_*"
        char currency "INR"
        bigint balance "CHECK >= 0 for wallets" }
    transfers { bigint id PK
        text type
        text status
        bigint amount "CHECK > 0"
        bigint from_account_id FK
        bigint to_account_id FK
        bigint reverses_transfer_id FK, UK
        text note
        timestamptz created_at }
    ledger_entries { bigint id PK
        bigint transfer_id FK
        bigint account_id FK
        text direction "DEBIT | CREDIT"
        bigint amount "CHECK > 0"
        timestamptz created_at }
    transfer_status_history { bigint id PK
        bigint transfer_id FK
        text from_status
        text to_status
        text changed_by
        timestamptz changed_at }
    idempotency_keys { bigint id PK
        bigint user_id FK
        uuid key
        char request_hash "SHA-256"
        text status
        int response_code
        text response_body }
    risk_rules { bigint id PK
        text code UK
        text action "HOLD | FLAG"
        int max_count
        int window_minutes
        numeric multiplier
        int lookback_days
        bigint min_amount }
    risk_flags { bigint id PK
        bigint transfer_id FK
        bigint rule_id FK
        text detail
        text label "LLM"
        text explanation "LLM" }
    reconciliation_runs { bigint id PK
        timestamptz started_at
        timestamptz finished_at
        text status
        int problem_count }
    reconciliation_issues { bigint id PK
        bigint run_id FK
        text check_name
        bigint entity_id
        bigint expected
        bigint actual
        bigint caused_by_transfer_id }
    job_locks { bigint id PK
        text job_name UK }
```

## 5. What the database enforces (not just the app)

| Rule | How |
|---|---|
| Entry amounts are positive; direction is separate | `ledger_entries.amount CHECK (amount > 0)`, `direction CHECK IN ('DEBIT','CREDIT')`. I chose positive amounts over signed ones: a sign that means "debit" is easy to flip by accident, a column named `direction` isn't, and `amount > 0` also rules out zero-value lines. |
| Every transfer balances | Deferred constraint trigger `ledger_entries_balanced`: at **COMMIT**, sum(credits) − sum(debits) per transfer must be 0. |
| User wallet never negative | `accounts_wallet_not_negative CHECK (kind <> 'USER_WALLET' OR balance >= 0)`. System accounts may go negative. |
| Ledger is append-only | `BEFORE UPDATE OR DELETE` and `BEFORE TRUNCATE` triggers raise `restrict_violation`. |
| Wallet ⇔ has owner | `CHECK ((kind = 'USER_WALLET') = (user_id IS NOT NULL))`; one row per system kind (partial unique index). |
| Reverse at most once | `transfers.reverses_transfer_id UNIQUE`. |
| Idempotency key unique per user | `UNIQUE NULLS NOT DISTINCT (user_id, key)` (Postgres 15+). |
| Every status change audited | `AFTER INSERT OR UPDATE OF status` trigger on `transfers` writes `transfer_status_history`, taking "who" from `SET LOCAL app.actor`. |
| Money columns are integers | `BIGINT` everywhere. There's no FLOAT/DOUBLE/NUMERIC money column. |

## 6. Indexes (and what they cost)

| Index | Serves |
|---|---|
| `ledger_entries (account_id, created_at DESC, id DESC)` | statement pages (both OFFSET and cursor), and per-account balance recompute |
| `ledger_entries (transfer_id)` | `GET /transfers/{id}`, per-transfer balance trigger, reconciliation check 2 |
| `transfers (from_account_id, created_at)` | VELOCITY and AMOUNT_SPIKE rules, Q&A "sent" |
| `transfers (to_account_id, created_at)` | Q&A "received" |
| `transfers (from_account_id, to_account_id)` | NEW_PAYEE_LARGE rule |
| `transfers (created_at) WHERE status = 'HELD'` | risk queue (partial: tiny) |
| `accounts (user_id)` | a user's wallets (Q&A scoping) |

Each transfer writes 1 transfer row + 2 entries, so it maintains 4 transfer indexes + 2 entry indexes + 2 PKs, plus the audit row. That's why there's **no** index on `ledger_entries.created_at` alone, `direction`, or `transfers.status` (full): no hot query needs them, and the nightly job can afford a sequential scan (see README → Performance).

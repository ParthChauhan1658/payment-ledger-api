# payment-ledger-api

An idempotent double-entry payment ledger API, built with Java 17, Spring Boot 3, PostgreSQL and Redis.
A charge moves money between two accounts by writing a balanced pair of journal entries; retrying it
with the same `Idempotency-Key` never moves the money twice, even when 50 copies arrive at once. Every
successful charge also produces a webhook event, and when a webhook URL is configured that event is
signed and delivered at least once, with exponential backoff and a dead-letter state (without a URL,
events are recorded but not sent). It is a portfolio project inspired by Stripe's public engineering
writing (see [below](#how-this-maps-to-stripes-engineering-writing)), not production software and not a
payment processor: no cards, no fraud scoring, no currency conversion. See
[Scope and known gaps](#scope-and-known-gaps) for what it deliberately leaves out.

```mermaid
flowchart LR
    C["Client"] -->|"POST /v1/charges<br/>Idempotency-Key"| PC["PaymentController<br/>validate, hash body"]
    PC --> IS["IdempotencyService"]
    IS <-->|"SET NX with 10 s TTL<br/>Lua compare-and-delete"| R[("Redis<br/>idempotency lock")]
    IS --> LS["LedgerService"]
    LS -->|"one transaction: charge,<br/>two journal entries, outbox event"| PG[("PostgreSQL<br/>source of truth")]
    WD["WebhookDispatcher<br/>scheduled, asynchronous"] -->|"claim due events"| PG
    WD -->|"signed POST, retries,<br/>then dead letter"| EXT["Receiver URL"]
```

A request interceptor resolves the API version before the controller runs. The request path is
synchronous: Redis only decides whether a duplicate is already in flight, and
PostgreSQL decides everything that matters. Webhooks are not sent by the request; the dispatcher reads
them back out of PostgreSQL.

## Concurrency testing

The most important test in the project is
[`ConcurrentChargeTest`](src/test/java/com/paymentledger/ConcurrentChargeTest.java): **50 threads, released
together, send the same charge with the same idempotency key** to a real server backed by real PostgreSQL
and Redis, and the test asserts that exactly one transaction exists, with exactly one debit and one
credit, and that the balances moved once.

It runs in two modes, because a test that only ever runs with the Redis lock on cannot tell you whether
the database protection works. With the lock on, almost every request is turned away by Redis and the
database barely has to defend anything.

- **Lock on.** Every response must be `201` or `409 request_in_progress`, every `201` must be identical,
  and a client that got a `409` can retry afterwards and receive the same charge.
- **Lock off.** The lock is bypassed and only the unique constraint is left. To make sure the database
  really faces 50 simultaneous inserts, the test first holds the key with an uncommitted row until all 50
  inserts are blocked behind it, then rolls it back, releasing them into the race at once. All 50 must
  get the same `201`.

### Results

Each mode was run 30 times against the final code (webhook outbox included), on JDK 25 on a laptop.
Every run ended with exactly one transaction, one debit and one credit for the key under test.

| Mode | Responses | Runs | Transactions created |
|---|---|---|---|
| Lock on | 1 × `201`, 49 × `409` | 30 of 30 | 1 |
| Lock off | 50 × `201`, all identical | 30 of 30 | 1 |

An earlier batch of 30 runs, made before webhooks were added, once produced 2 × `201` and 48 × `409`
in lock-on mode. Both `201`s were the same charge (the test requires identical bodies), so nothing was
charged twice. It means a second request got through the lock after the first had finished, or Redis
timed out for it and it ran unlocked; I did not determine which, and it did not recur in the 30 runs
above.

Both tests together take about 5 s on a laptop and about 10 s on a GitHub Actions runner.

### What breaks when each layer is removed

A test that cannot fail proves nothing, so the defences were removed one at a time, cumulatively, in a
throwaway database, and each test mode was run 3 times at each step. The transaction counts are the number of
rows actually found in the database afterwards, not what the test's assertion message says.

| Step | Removed | Lock-on run | Lock-off run |
|---|---|---|---|
| 0 | nothing | pass, 1 transaction (3 of 3) | pass, 1 transaction (3 of 3) |
| 1 | `ON CONFLICT DO NOTHING` | pass, 1 transaction (3 of 3) | **fail**: 1 × `201`, 49 × `500`; still 1 transaction (3 of 3) |
| 2 | and the unique constraint | pass, 1 transaction (3 of 3) | **fail**: 49, 34 and 14 transactions |
| 3 | and the Redis lock | **fail**: 49, 48 and 34 transactions (1–2 requests got `500`) | **fail**: 49, 49 and 50 transactions |

What each row shows:

- **Step 1.** The unique constraint alone still prevents a double charge: the database holds one
  transaction. But 49 clients are answered with `500`, because each losing insert fails with Spring's
  `DuplicateKeyException` (PostgreSQL: `duplicate key value violates unique constraint
  "transactions_idempotency_key_key"`) and nothing catches it. In a run whose server log I read, all 49
  `500`s carried that exception. `ON CONFLICT DO NOTHING` is what turns a lost race into a clean replay
  of the winner's response.
- **Step 2.** Without the constraint there is nothing left to stop duplicates. The lock-off run creates
  up to 49 charges for one key. The lock-on run still passes, which is the point of running both: the lock
  was hiding the missing constraint.
- **Step 3.** With the lock gone too, the lock-on run fails the same way. In step 3 the lock-off column
  is the same experiment as in step 2, because that run bypasses the lock anyway.
- In steps 2 and 3 the lock-off test fails earlier than the transaction count, at "only 0 of 50 inserts
  are waiting": with no unique constraint, the held row blocks nothing. The counts above were read from
  the database after the run, not from the test's assertion message.
- Every duplicate transaction in steps 2 and 3 is individually balanced (the database holds exactly twice
  as many journal entries as transactions), so the debit-equals-credit trigger cannot catch it. That
  invariant protects the books; only idempotency protects the customer.

## Design decisions

### Balance is derived, never stored

An account's balance is always `SUM(CREDIT) - SUM(DEBIT)` over its journal entries; there is no balance
column to keep in step with them. A stored balance is a second copy of the truth that can drift: a bug,
a partial failure or a manual fix updates one and not the other, and then nothing says which is right.
It also makes every charge update a shared row for hot accounts, serializing writers. A derived balance
cannot disagree with the entries because it is the entries, and charges to the same account only ever
append rows. The price is that a read costs a sum over the account's history, which is indexed by
account and could later be softened with periodic snapshots without changing the model. The journal is
meant to be append-only, but that is an application-level convention, not something the database
enforces: the application never updates or deletes an entry, and the intent is that a mistake would be
corrected with a new, opposite entry rather than a rewrite, so history stays auditable. (There is no
reversal or refund endpoint yet.) The balance trigger below only checks that debits equal credits; it
does not stop someone with write access from deleting both legs of a transaction, which leaves the
books balanced. Actually enforcing append-only would take database grants that give the application's
role `INSERT` and `SELECT` on the journal and nothing else, and this repository does not manage database
roles. Two database-level checks do back up the application: `CHECK (amount > 0)`, and a deferred
constraint trigger that rejects, at commit, any transaction whose debits and credits differ, whether
the imbalance comes from an insert, an update or a delete. Each has a test that attacks it with raw SQL.

### Two layers of idempotency: a Redis lock and a database constraint

The unique constraint on `transactions.idempotency_key` is the guarantee. Whichever insert commits first
owns the key; every other request finds the row and replays its stored response, or gets `422` if the
body differs. The row itself is the cache, so there is no expiry to lose a result to. Redis is only an
optimization in front of it: a `SET NX` with a 10-second TTL turns a duplicate that arrives while the
first is still running into an immediate `409` instead of 49 more inserts racing to a conflict.
That separation is why the lock fails open. If Redis is down, evicted or slow, charges still happen
exactly once, just with more contention on the database, and a test with Redis unreachable proves it.
Treating a lock as the source of correctness would make every Redis hiccup a double-charge risk, since a
lock can expire mid-request, be lost in a failover, or be evicted. Requests are compared by a hash of
the canonical JSON body (keys sorted, whitespace removed), so a client that re-serializes its payload
with reordered keys is still recognized as the same request.

### Releasing the lock with an atomic compare-and-delete

Each lock holds a random token, and release runs a small Lua script that deletes the key only if it
still holds that token. Redis runs a script as one uninterrupted step, so the check and the delete
cannot be pulled apart. The tempting alternative is to `GET` the key, compare in application code, and
`DEL` it if it matches. That is wrong because of the gap between the two calls: request A `GET`s the key
and sees its own token; before A's `DEL` arrives, A's TTL expires and request B acquires the lock; A's
`DEL` then deletes B's lock, and a third request can enter while B is still working. An unconditional
`DEL` is worse, since it needs no coincidence at all: any holder whose TTL has expired deletes whoever
holds the lock now. The TTL exists so a crashed holder cannot block a key forever, which is what makes
"the lock I am releasing may no longer be mine" a case that has to be handled. A test checks that a
release does not delete a lock another holder now owns, which covers the token comparison. The
atomicity itself comes from how Redis executes scripts and is not tested directly, because the window
it closes is too narrow to hit reliably.

### Webhook events use a transactional outbox

The `webhook_events` row is inserted in the same database transaction as the charge, and the method that
writes it refuses to run outside one. Either both commit or neither does, so there is never a charge
without its event, and never an event for a charge that rolled back. The alternatives each fail in one
direction: sending the HTTP request before commit announces money movement that may not happen, and
sending it after commit loses the event if the process dies in between. A separate scheduled dispatcher
then delivers from the table. It claims one due event at a time with `FOR UPDATE SKIP LOCKED` and a lease,
so several dispatchers can run side by side without normally picking the same event, and it holds no
database transaction open during the HTTP call. (Concurrent dispatchers are tested as four threads in
one JVM, not as separate instances.) Delivery is at least once, not exactly once: a crash after the receiver answers but
before the dispatcher records it, or a lease that runs out mid-request, means a resend. Every attempt carries the same event id so the receiver
can discard repeats. A retry waits `2^attempts` seconds plus 0 to 500 ms of jitter, and the fifth failure
moves the event to `DEAD_LETTER`, listed by `GET /v1/webhook-events?status=dead_letter`.

### Webhook signatures follow Stripe's scheme

Each delivery carries `Webhook-Signature: t=<unix timestamp>,v1=<hex HMAC-SHA256>`, computed over
`<timestamp>.<raw body>` with a shared secret, the same construction as Stripe's `Stripe-Signature`
header. A signature over the body lets the receiver reject forged or altered events. Including the
timestamp in what is signed, and having the receiver reject old ones, stops a captured delivery from
being replayed later. The signature is computed over the exact bytes sent, and each retry is signed
afresh, so a delayed retry does not look stale. A fixed test vector computed with `openssl` pins the
format independently of the Java code, and a receiver-side verifier that shares no code with the signer
checks real deliveries, a tampered body and a wrong secret. The service refuses to start with a webhook
URL but no secret, so nothing is ever sent unsigned. Details for receivers are [below](#webhook-signatures).

### A fixed list of released API versions

The `Stripe-Version` header is resolved as header, then the client's registered default, then the
account default. Only versions listed in `ledger.api.versions` are accepted, and anything else, including
a well-formed date nobody released, is refused with `400 invalid_version`. Accepting any valid date looks
friendlier but is a trap: a client that pins a date that never existed has to be silently mapped to some
version it did not choose. Today every version behaves identically, so that cost is theoretical here;
it becomes real once a second response shape exists and an unknown date has to be resolved by guessing.
Refusing makes the mistake visible at the first request, and makes "what versions exist" a reviewed
list rather than an accident of the calendar. Startup also fails if the account default or a client default is not on
the list. [`ApiContractTest`](src/test/java/com/paymentledger/version/ApiContractTest.java) locks in the
change policy: adding an optional field is not breaking, while removing, renaming or retyping one is.

## How this maps to Stripe's engineering writing

This project is a learning exercise built from public sources. It is not affiliated with Stripe and does
not reflect how Stripe's systems are implemented internally.

| Stripe's writing | Topic | Where it shows up here |
|---|---|---|
| [Designing robust and predictable APIs with idempotency](https://stripe.com/blog/idempotency) | Making retries safe with client-supplied idempotency keys | `Idempotency-Key`, the stored row replayed as the response, `422` when a key is reused with different parameters, the unique constraint plus Redis lock, the [concurrency test](#concurrency-testing) |
| [Ledger: Stripe's system for tracking and validating money movement](https://stripe.com/blog/ledger-stripe-system-for-tracking-and-validating-money-movement) | A double-entry ledger as the way to track and validate money movement | Balanced debit and credit entries per transaction, derived balances, the append-only journal, the database-level balance check |
| [APIs as infrastructure: future-proofing Stripe with versioning](https://stripe.com/blog/api-versioning) | Date-based API versions, pinned per account and overridable per request | `Stripe-Version` resolution, the released-versions list, the backward-compatibility rules in `ApiContractTest` |
| [Stripe's webhook signature documentation](https://docs.stripe.com/webhooks#verify-manually) | Verifying that a webhook came from the sender and is recent | `Webhook-Signature: t=...,v1=...`, HMAC-SHA256 over the timestamp, a dot and the raw body, the receiver's timestamp tolerance |

## Scope and known gaps

This is a portfolio project, deliberately scoped to the ledger, idempotency and webhook-delivery
problems. It is not production software, and the gaps below are scoping choices rather than oversights:
each is something you would add before real money flowed through it.

### Deliberately out of scope

- **No authentication or authorization.** Every endpoint is open. In particular
  `GET /v1/webhook-events` returns event payloads, including charge metadata, to anyone who can reach
  the server. `Client-Id` only selects a default API version and proves nothing about the caller.
- **No account-creation endpoint.** Accounts exist only because SQL creates them; the demo uses
  `scripts/seed-demo.sql`.
- **Committed dev-only credentials.** `ledger` / `ledger` appears in `docker-compose.yml` and
  `application.yml`. That is fine for local containers; a deployment would inject real secrets.
- **No rate limiting.**
- **Single-node Redis lock with a fixed 10-second TTL.** It is not a distributed lock in the Redlock
  sense. A request that outlives the TTL, or a Redis failover, can let a duplicate through; the database
  constraint is what covers that, and is why the lock is only an optimization.
- **Webhook list capped at 100.** `GET /v1/webhook-events` returns the newest 100 matching events, with
  no pagination or cursor.
- **No refunds or reversals, no overdraft check.** Balances may go negative. Append-only is a convention
  the database does not enforce (see the design decisions).
- **No database roles, metrics or tracing.**
- **API versions are all identical.** There is only one response shape so far.

### Webhook delivery limitations

- **One webhook URL.** Events go to the single URL in configuration. There is no per-merchant
  registration.
- **Serial delivery.** Events are sent one at a time, so a slow receiver delays everything behind it
  (each attempt is bounded by a timeout, 5 s by default).
- **No replay endpoint.** The spec lists dead letters but nothing to retry them. To replay one, set its
  `status` to `PENDING`, `attempts` to `0` and `next_retry_at` to `NULL` in SQL.
- **Out-of-order delivery on retry.** A failed event is retried after later events have already been
  delivered. Receivers should use the event id and `created_at`, not arrival order.
- **One signing secret.** There is no overlap period for rotating it.

## Running locally

You need JDK 17 or newer and Docker. The project targets Java 17, and CI builds and tests it on Temurin 17; the full suite also passes on JDK 25. PostgreSQL and Redis run in containers on ports 5433 and 6380 (not the
defaults, to avoid clashing with local installs; set `LEDGER_DB_PORT` and `LEDGER_REDIS_PORT` to change
them).

```bash
docker compose up -d --wait     # PostgreSQL 17 (ledger and ledger_test databases) and Redis 7
./mvnw verify                   # build and run every test, including the concurrency test
./mvnw spring-boot:run          # start the API on http://localhost:8080
```

The commands below are for bash (Git Bash, macOS, Linux); PowerShell equivalents follow them.

Try it with the demo accounts:

```bash
docker compose exec -T postgres psql -U ledger -d ledger < scripts/seed-demo.sql

curl -i -X POST localhost:8080/v1/charges \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-charge-1' \
  -d '{"amount": 500, "currency": "inr",
       "source_account": "acc_11111111-1111-1111-1111-111111111111",
       "destination_account": "acc_22222222-2222-2222-2222-222222222222",
       "metadata": {"order_id": "ord_789"}}'

curl localhost:8080/v1/accounts/acc_22222222-2222-2222-2222-222222222222/balance
curl 'localhost:8080/v1/webhook-events?status=dead_letter'
```

Send the first request twice and the second returns the same charge without moving money again. Reuse
the key with a different amount and it returns `422`.

To receive webhooks, set both variables before starting the API:

```bash
export LEDGER_WEBHOOK_URL=http://localhost:9000/hooks
export LEDGER_WEBHOOK_SECRET=$(openssl rand -hex 32)
```

On Windows PowerShell, the differences are:

```powershell
.\mvnw verify                                   # and .\mvnw spring-boot:run
Get-Content scripts\seed-demo.sql | docker compose exec -T postgres psql -U ledger -d ledger
curl.exe localhost:8080/v1/accounts/acc_22222222-2222-2222-2222-222222222222/balance   # curl.exe, not curl
$env:LEDGER_WEBHOOK_URL = 'http://localhost:9000/hooks'
$env:LEDGER_WEBHOOK_SECRET = 'any-long-random-string'
```

For the `POST /v1/charges` example, put the JSON in a file and pass it with `curl.exe ... -d '@charge.json'`,
because PowerShell's quoting breaks inline JSON.

CI (`.github/workflows/ci.yml`) runs `./mvnw verify` on every push against PostgreSQL and Redis service
containers configured like `docker-compose.yml`.

## Reference

### API versioning

A request's version is a date (`YYYY-MM-DD`), taken from the first of:

1. the `Stripe-Version` header;
2. the default registered for the client named in the `Client-Id` header (`ledger.api.clients`);
3. the account default (`ledger.api.default-version`).

Only versions listed in `ledger.api.versions` are accepted; any other header value is refused with
`400 invalid_version`. The account and client defaults must be on that list, or the application will not
start. Every `/v1` response names the version applied in its own `Stripe-Version` header. `Client-Id`
only selects a default; it is not authentication.

### Webhook signatures

Every webhook delivery is signed, so a receiver can check that it came from this service and was not
altered on the way. The design mirrors
[Stripe's webhook signature verification](https://docs.stripe.com/webhooks#verify-manually): the header
layout, the signed string and the timestamp check follow Stripe's `Stripe-Signature` scheme.

```
Webhook-Signature: t=<unix_timestamp>,v1=<hex_hmac>
```

`v1` is HMAC-SHA256, keyed with the shared secret, over `<t>.<raw request body>`.

To verify a delivery, a receiver:

1. Reads `t` and `v1` from the header.
2. Computes HMAC-SHA256 over `t`, a `.`, and the body bytes **exactly as received**. Parsing and
   re-serializing the JSON first changes the bytes and breaks the match.
3. Compares the result with `v1` using a constant-time comparison.
4. Rejects the delivery if `t` is more than a few minutes old (5 is a sensible limit), which limits
   replay of a captured request.

Each retry is signed afresh with its own `t`. Delivery is at least once, so receivers should also
ignore an event id (`Webhook-Event-Id`, or `id` in the body) that they have already processed.

A working receiver-side check is in
[`ReceiverVerification.java`](src/test/java/com/paymentledger/webhook/ReceiverVerification.java).

Unlike Stripe, this service supports a single secret at a time and so sends a single `v1` value;
there is no overlap period for rotating it.

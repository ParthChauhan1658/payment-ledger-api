# payment-ledger-api

A payment ledger API I built around three things: idempotency, double-entry bookkeeping and reliable
webhook delivery. It's Java 17, Spring Boot 3, PostgreSQL and Redis. A charge writes a matched pair of
journal entries, one debit and one credit. Send the same charge twice with the same `Idempotency-Key` and
the money moves once, even if 50 copies arrive at the same moment. Every successful charge also creates a
webhook event. If you've configured a webhook URL, that event is signed and delivered at least once, with
exponential backoff and a dead-letter state. Without a URL the events are recorded and never sent.

It's inspired by Stripe's public engineering writing (more on that
[below](#how-this-maps-to-stripes-engineering-writing)), but it's not production software and it's not a
payment processor. No cards, no fraud scoring, no currency conversion. What it leaves out is listed under
[Scope and known gaps](#scope-and-known-gaps).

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

A request interceptor resolves the API version before the controller runs. The request path itself is
synchronous. Redis only answers "is a duplicate already running?" and PostgreSQL decides everything that
matters. The request never sends a webhook; the dispatcher picks events up from PostgreSQL afterwards.

## Concurrency testing

If I had to point at one thing in this repo, it's
[`ConcurrentChargeTest`](src/test/java/com/paymentledger/ConcurrentChargeTest.java). It starts 50 threads,
releases them together, and has each send the same charge with the same idempotency key to a real server
backed by real PostgreSQL and Redis. Then it checks that exactly one transaction exists, with exactly one
debit and one credit, and that the balances moved once.

It runs twice. A test that only ever runs with the Redis lock on can't tell you whether the database
protection works, because with the lock on, Redis turns away nearly every duplicate and the database barely
has to defend anything.

With the lock on, every response has to be `201` or `409 request_in_progress`, every `201` has to be
identical, and a client that got a `409` has to be able to retry afterwards and receive the same charge.

With the lock off, only the unique constraint is left. To be sure the database really faces 50
simultaneous inserts, the test first holds the key with an uncommitted row until all 50 inserts are blocked
behind it, then rolls that back so they're all released into the race at once. All 50 must get the same
`201`.

### Results

I ran each mode 30 times against the final code (webhook outbox included), on JDK 25 on a laptop. Every
run ended with exactly one transaction, one debit and one credit for the key under test.

| Mode | Responses | Runs | Transactions created |
|---|---|---|---|
| Lock on | 1 × `201`, 49 × `409` | 30 of 30 | 1 |
| Lock off | 50 × `201`, all identical | 30 of 30 | 1 |

An earlier batch of 30 runs, from before I added webhooks, once gave 2 × `201` and 48 × `409` in lock-on
mode. Both `201`s were the same charge (the test insists on identical bodies), so nothing was charged
twice. Either a second request got through the lock after the first had finished, or Redis timed out for it
and it ran unlocked. I never worked out which, and it didn't happen again in the 30 runs above.

Both tests together take about 5 s on a laptop and about 10 s on a GitHub Actions runner.

### What breaks when each layer is removed

A test that can't fail proves nothing, so I took the defences out one at a time, each step on top of the
last, in a throwaway database, and ran each mode 3 times at every step. The transaction counts come from
counting rows in the database afterwards, not from the test's assertion message.

| Step | Removed | Lock-on run | Lock-off run |
|---|---|---|---|
| 0 | nothing | pass, 1 transaction (3 of 3) | pass, 1 transaction (3 of 3) |
| 1 | `ON CONFLICT DO NOTHING` | pass, 1 transaction (3 of 3) | **fail**: 1 × `201`, 49 × `500`; still 1 transaction (3 of 3) |
| 2 | and the unique constraint | pass, 1 transaction (3 of 3) | **fail**: 49, 34 and 14 transactions |
| 3 | and the Redis lock | **fail**: 49, 48 and 34 transactions (1–2 requests got `500`) | **fail**: 49, 49 and 50 transactions |

Step 1 is the interesting one. The unique constraint alone still stops the double charge, and the database
ends up with one transaction. But 49 clients get a `500`, because each losing insert fails with Spring's
`DuplicateKeyException` (PostgreSQL: `duplicate key value violates unique constraint
"transactions_idempotency_key_key"`) and nothing catches it. I read the server log of one run and all 49
`500`s carried that exception. `ON CONFLICT DO NOTHING` is what turns a lost race into a clean replay of the
winner's response.

At step 2 there's nothing left to stop duplicates. The lock-off run creates up to 49 charges for one key.
The lock-on run still passes, which is the whole reason for running both: the lock was hiding the missing
constraint. At step 3 the lock is gone too and the lock-on run fails the same way. The lock-off column is
the same experiment in steps 2 and 3, since that run bypasses the lock anyway.

One quirk in steps 2 and 3: the lock-off test fails earlier than the transaction count, at "only 0 of 50
inserts are waiting". With no unique constraint, the row I hold open blocks nothing. So the counts in the
table came from the database after the run, not from the assertion message.

Every duplicate transaction in steps 2 and 3 is individually balanced (the database holds exactly twice as
many journal entries as transactions), so the debit-equals-credit trigger can't catch it. That invariant
protects the books. Only idempotency protects the customer.

## Design decisions

### Balance is derived, never stored

I never store a balance. An account's balance is `SUM(CREDIT) - SUM(DEBIT)` over its journal entries,
worked out when you ask. A stored balance is a second copy of the truth, and copies drift. A bug, a
half-finished failure or someone fixing a row by hand updates one and not the other, and then nothing tells
you which is right. It would also mean every charge updates a shared row, which serializes writers on a busy
account. A derived balance can't disagree with the entries because it is the entries, and charges to the
same account only ever append rows. The price is that a read sums the account's history. That's indexed by
account, and if it got slow I'd add periodic snapshots without changing the model.

The journal is meant to be append-only, but that's a convention in the application, not something the
database enforces. The app never updates or deletes an entry. If a charge were wrong, the idea is that you'd
correct it with a new, opposite entry rather than rewriting history, so you can always audit what happened.
(There's no reversal or refund endpoint yet.) The balance trigger doesn't help here. It only checks that
debits equal credits, so someone with write access could delete both legs of a transaction and the books
would still balance. Really enforcing append-only would take database grants that give the application's
role `INSERT` and `SELECT` on the journal and nothing else, and this repo doesn't manage database roles.

What the database does enforce is two things. `CHECK (amount > 0)`, and a deferred constraint trigger that,
at commit, rejects any transaction whose debits and credits differ, whether the imbalance comes from an
insert, an update or a delete. Both have tests that attack them with raw SQL.

### Two layers of idempotency: a Redis lock and a database constraint

The unique constraint on `transactions.idempotency_key` is the guarantee. Whichever insert commits first
owns the key, and every other request finds that row and replays its stored response, or gets `422` if the
body is different. The row is the cache, so there's no expiry to lose a result to. Redis is just an
optimization in front of it: a `SET NX` with a 10-second TTL turns a duplicate that arrives while the first
is still running into an immediate `409`, instead of 49 more inserts racing to a conflict.

Keeping them separate is why the lock fails open. If Redis is down, evicted or slow, charges still happen
exactly once, with more contention on the database, and there's a test with Redis unreachable that shows it.
If I'd treated the lock as the source of correctness, every Redis hiccup would be a double-charge risk,
because a lock can expire mid-request, get lost in a failover or be evicted.

Requests are compared by a hash of the canonical JSON body (keys sorted, whitespace removed), so a client
that re-serializes its payload with the keys in a different order is still recognized as the same request.

### Releasing the lock with an atomic compare-and-delete

Each lock holds a random token, and releasing it runs a small Lua script that deletes the key only if it
still holds that token. Redis runs a script as one uninterrupted step, so the check and the delete can't be
pulled apart.

The obvious alternative is to `GET` the key, compare in application code, and `DEL` if it matches, and
that's wrong because of the gap between the two calls. Request A `GET`s the key and sees its own token.
Before A's `DEL` arrives, A's TTL expires and request B acquires the lock. A's `DEL` then deletes B's lock,
and a third request can walk in while B is still working. An unconditional `DEL` is worse, since it doesn't
even need that coincidence: any holder whose TTL has expired deletes whoever holds the lock now.

The TTL exists so a crashed holder can't block a key forever, and that's exactly what makes "the lock I'm
releasing may no longer be mine" a case you have to handle. One test checks that a release doesn't delete a
lock another holder now owns, which covers the token comparison. The atomicity itself comes from how Redis
executes scripts and I don't test it directly, because the window it closes is too narrow to hit reliably.

### Webhook events use a transactional outbox

The `webhook_events` row is inserted in the same database transaction as the charge, and the method that
writes it refuses to run outside one. Either both commit or neither does, so there's never a charge without
its event, and never an event for a charge that rolled back. Both alternatives fail in one direction or the
other. Sending the HTTP request before commit announces money movement that might not happen. Sending it
after commit loses the event if the process dies in between.

A separate scheduled dispatcher then delivers from the table. It claims one due event at a time with
`FOR UPDATE SKIP LOCKED` and a lease, so several dispatchers can run side by side without normally picking
the same event, and it holds no database transaction open during the HTTP call. I test concurrent
dispatchers as four threads in one JVM, not as separate instances.

Delivery is at least once, not exactly once. A crash after the receiver answers but before the dispatcher
records it, or a lease that runs out mid-request, means a resend. Every attempt carries the same event id
so the receiver can discard repeats. A retry waits `2^attempts` seconds plus 0 to 500 ms of jitter, and the
fifth failure moves the event to `DEAD_LETTER`, which you can list with
`GET /v1/webhook-events?status=dead_letter`.

### Webhook signatures follow Stripe's scheme

Each delivery carries `Webhook-Signature: t=<unix timestamp>,v1=<hex HMAC-SHA256>`, computed over
`<timestamp>.<raw body>` with a shared secret. It's the same construction as Stripe's `Stripe-Signature`
header. The signature lets the receiver reject forged or altered events. Putting the timestamp inside the
signed string, and having the receiver reject old ones, stops someone replaying a captured delivery later.

The signature is computed over the exact bytes sent, and each retry is signed again with a fresh timestamp,
so a delayed retry doesn't look stale. A fixed test vector computed with `openssl` pins the format
independently of the Java code, and a receiver-side verifier that shares no code with the signer checks real
deliveries, a tampered body and a wrong secret. The service refuses to start if there's a webhook URL but
no secret, so nothing is ever sent unsigned. Receiver details are [below](#webhook-signatures).

### A fixed list of released API versions

The `Stripe-Version` header is resolved as header first, then the client's registered default, then the
account default. Only versions listed in `ledger.api.versions` are accepted. Anything else, including a
well-formed date nobody released, gets `400 invalid_version`.

Accepting any valid date looks friendlier, but it's a trap. A client that pins a date that never existed
would have to be quietly mapped to some version it didn't choose. Right now every version behaves
identically, so that cost is theoretical. It gets real the moment a second response shape exists and an
unknown date has to be resolved by guessing. Refusing makes the mistake show up on the first request, and
makes "what versions exist" a reviewed list instead of an accident of the calendar. Startup also fails if
the account default or a client default isn't on the list.

[`ApiContractTest`](src/test/java/com/paymentledger/version/ApiContractTest.java) locks in the change
policy: adding an optional field isn't breaking, and removing, renaming or retyping one is.

## How this maps to Stripe's engineering writing

I built this from public sources as a learning exercise. It isn't affiliated with Stripe and says nothing
about how Stripe's systems work internally.

| Stripe's writing | Topic | Where it shows up here |
|---|---|---|
| [Designing robust and predictable APIs with idempotency](https://stripe.com/blog/idempotency) | Making retries safe with client-supplied idempotency keys | `Idempotency-Key`, the stored row replayed as the response, `422` when a key is reused with different parameters, the unique constraint plus Redis lock, the [concurrency test](#concurrency-testing) |
| [Ledger: Stripe's system for tracking and validating money movement](https://stripe.com/blog/ledger-stripe-system-for-tracking-and-validating-money-movement) | A double-entry ledger as the way to track and validate money movement | Balanced debit and credit entries per transaction, derived balances, the append-only journal, the database-level balance check |
| [APIs as infrastructure: future-proofing Stripe with versioning](https://stripe.com/blog/api-versioning) | Date-based API versions, pinned per account and overridable per request | `Stripe-Version` resolution, the released-versions list, the backward-compatibility rules in `ApiContractTest` |
| [Stripe's webhook signature documentation](https://docs.stripe.com/webhooks#verify-manually) | Verifying that a webhook came from the sender and is recent | `Webhook-Signature: t=...,v1=...`, HMAC-SHA256 over the timestamp, a dot and the raw body, the receiver's timestamp tolerance |

## Scope and known gaps

This is a portfolio project, and I scoped it deliberately to the ledger, idempotency and webhook-delivery
problems. It's not production software. The gaps below are choices, not oversights, and each one is
something you'd add before real money flowed through it.

What's out of scope:

- No authentication or authorization. Every endpoint is open. In particular, `GET /v1/webhook-events`
  returns event payloads, including charge metadata, to anyone who can reach the server. `Client-Id` only
  picks a default API version and proves nothing about the caller.
- No account-creation endpoint. Accounts exist because SQL creates them; the demo uses
  `scripts/seed-demo.sql`.
- Dev-only credentials are committed. `ledger` / `ledger` appears in `docker-compose.yml` and
  `application.yml`. Fine for local containers; a real deployment would inject secrets.
- No rate limiting.
- The Redis lock is single-node with a fixed 10-second TTL, and it isn't a distributed lock in the Redlock
  sense. A request that outlives the TTL, or a Redis failover, can let a duplicate through. The database
  constraint covers that, which is why the lock is only an optimization.
- `GET /v1/webhook-events` returns the newest 100 matching events, with no pagination or cursor.
- No refunds or reversals, and no overdraft check, so balances can go negative. Append-only is a
  convention the database doesn't enforce (see the design decisions).
- No database roles, metrics or tracing.
- All API versions behave identically, because there's only one response shape so far.

The webhook side has its own limits. There's one webhook URL, taken from configuration, with no per-merchant
registration. Delivery is serial, so a slow receiver delays everything behind it (each attempt is bounded
by a timeout, 5 s by default). A failed event is retried after later events have already gone out, so
delivery can be out of order, and receivers should go by the event id and `created_at`, not arrival order.
There's one signing secret and no overlap period for rotating it. And there's no replay endpoint: the spec
lists dead letters but nothing to retry them. To replay one, set its `status` to `PENDING`, `attempts` to
`0` and `next_retry_at` to `NULL` in SQL.

## Running locally

You need JDK 17 or newer and Docker. The project targets Java 17, CI builds and tests it on Temurin 17, and
the full suite also passes on JDK 25. PostgreSQL and Redis run in containers on ports 5433 and 6380 rather
than the defaults, so they don't clash with local installs. Set `LEDGER_DB_PORT` and `LEDGER_REDIS_PORT` to
change them.

```bash
docker compose up -d --wait     # PostgreSQL 17 (ledger and ledger_test databases) and Redis 7
./mvnw verify                   # build and run every test, including the concurrency test
./mvnw spring-boot:run          # start the API on http://localhost:8080
```

The commands below are for bash (Git Bash, macOS, Linux). PowerShell versions follow them.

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

Send the first request twice and the second returns the same charge without moving money again. Reuse the
key with a different amount and you get `422`.

To receive webhooks, set both variables before starting the API:

```bash
export LEDGER_WEBHOOK_URL=http://localhost:9000/hooks
export LEDGER_WEBHOOK_SECRET=$(openssl rand -hex 32)
```

On Windows PowerShell the differences are:

```powershell
.\mvnw verify                                   # and .\mvnw spring-boot:run
Get-Content scripts\seed-demo.sql | docker compose exec -T postgres psql -U ledger -d ledger
curl.exe localhost:8080/v1/accounts/acc_22222222-2222-2222-2222-222222222222/balance   # curl.exe, not curl
$env:LEDGER_WEBHOOK_URL = 'http://localhost:9000/hooks'
$env:LEDGER_WEBHOOK_SECRET = 'any-long-random-string'
```

For the `POST /v1/charges` example, put the JSON in a file and pass it with `curl.exe ... -d '@charge.json'`,
because PowerShell's quoting breaks inline JSON.

CI (`.github/workflows/ci.yml`) runs `./mvnw verify` on every push, against PostgreSQL and Redis service
containers set up like `docker-compose.yml`.

## Reference

### API versioning

A request's version is a date (`YYYY-MM-DD`), taken from the first of these that applies:

1. the `Stripe-Version` header;
2. the default registered for the client named in the `Client-Id` header (`ledger.api.clients`);
3. the account default (`ledger.api.default-version`).

Only versions listed in `ledger.api.versions` are accepted, and any other header value is refused with
`400 invalid_version`. The account and client defaults must be on that list or the application won't
start. Every `/v1` response names the version it applied in its own `Stripe-Version` header. `Client-Id`
only selects a default. It isn't authentication.

### Webhook signatures

Every webhook delivery is signed, so a receiver can check that it came from this service and wasn't altered
on the way. The design mirrors
[Stripe's webhook signature verification](https://docs.stripe.com/webhooks#verify-manually): the header
layout, the signed string and the timestamp check all follow Stripe's `Stripe-Signature` scheme.

```
Webhook-Signature: t=<unix_timestamp>,v1=<hex_hmac>
```

`v1` is HMAC-SHA256, keyed with the shared secret, over `<t>.<raw request body>`.

To verify a delivery, a receiver:

1. Reads `t` and `v1` from the header.
2. Computes HMAC-SHA256 over `t`, a `.`, and the body bytes exactly as received. If you parse and
   re-serialize the JSON first, the bytes change and the match breaks.
3. Compares the result with `v1` using a constant-time comparison.
4. Rejects the delivery if `t` is more than a few minutes old (5 is a sensible limit), which limits replay
   of a captured request.

Each retry is signed again with its own `t`. Delivery is at least once, so receivers should also ignore an
event id (`Webhook-Event-Id`, or `id` in the body) that they've already processed.

A working receiver-side check is in
[`ReceiverVerification.java`](src/test/java/com/paymentledger/webhook/ReceiverVerification.java).

Unlike Stripe, this service supports one secret at a time and so sends a single `v1` value. There's no
overlap period for rotating it.

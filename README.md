# payment-ledger-api

An idempotent double-entry payment ledger API (Java 17, Spring Boot 3, PostgreSQL, Redis).

## API versioning

A request's version is a date (`YYYY-MM-DD`), taken from the first of:

1. the `Stripe-Version` header;
2. the default registered for the client named in the `Client-Id` header (`ledger.api.clients`);
3. the account default (`ledger.api.default-version`).

Only released versions, listed in `ledger.api.versions`, are accepted: any other value in the header
(an unreleased date, a malformed one) is refused with `400 invalid_version`, as Stripe does. The
account and client defaults must be released versions, or the application will not start. Every `/v1`
response names the version applied in its own `Stripe-Version` header. `Client-Id` only selects a default; it is not authentication.

There is one response shape so far, so every version currently behaves the same. The policy for when
that changes is enforced by
[`ApiContractTest`](src/test/java/com/paymentledger/version/ApiContractTest.java): adding an optional
field is not breaking; removing, renaming or retyping a field is.

## Webhook signatures

Every webhook delivery is signed, so a receiver can check that it came from this service and was not
altered on the way. The design mirrors
[Stripe's webhook signature verification](https://docs.stripe.com/webhooks#verify-manually): the
header layout, the signed string and the timestamp check follow Stripe's `Stripe-Signature` scheme.

```
Webhook-Signature: t=<unix_timestamp>,v1=<hex_hmac>
```

`v1` is HMAC-SHA256, keyed with the shared secret, over `<t>.<raw request body>`.

Set both variables to turn delivery on. A URL without a secret stops the application at startup.

```
LEDGER_WEBHOOK_URL=https://example.com/hooks
LEDGER_WEBHOOK_SECRET=<a long random string, for example from: openssl rand -hex 32>
```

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

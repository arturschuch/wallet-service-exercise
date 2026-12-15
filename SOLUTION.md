# Solution notes

The decisions behind the code, for whoever reviews it. How to run and test it is in the [README](README.md), and
the endpoints are documented in Swagger (`/swagger-ui.html`), so neither is repeated here.

## Scope

- **Wallets**: create one, read it with its balance, and list its transactions.
- **Deposits**: add money to a wallet with a credit card. The exercise calls that a "top-up"; I named it a deposit,
  in the API and in the code, because it reads better as a REST resource next to purchases and refunds.
- **Purchases and refunds**: spend money from a wallet, and give it back in full. They are where the concurrency
  questions are.

## The decisions

| Decision | Why |
|---|---|
| The database is the only thing the instances share | The service has to run with several instances. Nothing that keeps a wallet right is in memory (no lock, no cache), so any instance can serve any request. |
| The balance is stored, next to a ledger | Reading a balance is one primary-key lookup. `wallet_transaction` has one row per movement and explains it: both are written in the same database transaction, so the balance always equals completed deposits plus refunds minus purchases. |
| The balance changes with one `UPDATE` | `set balance = balance + ?` never reads, changes in Java and writes back, so two instances cannot overwrite each other. Optimistic locking would need a retry loop, and `select for update` holds the row lock longer. |
| Spending checks and updates in the same statement | `set balance = balance - ? where balance >= ?`. Two purchases cannot both spend the same money. No row updated means not enough funds, and the transaction rolls back. |
| Deposits and purchases take an `Idempotency-Key` | A client that times out cannot know what happened, so it must be able to retry. `(wallet_id, idempotency_key)` is unique: two simultaneous requests race on the insert and one wins; the other is answered with the outcome of the first, or with `409` while the first is still running. The insert is `on conflict do nothing`, so a repeated request is an ordinary result and not an error in the logs. |
| A purchase is refunded in full, once | A unique constraint on the refunded purchase. The purchase id is the key, so a refund needs none: asking again returns the first refund. |
| The card is charged outside any database transaction | It is a remote call. It runs between two short transactions, with timeouts, so a slow payments platform cannot hold connections or row locks. |
| The wallet owns a `PaymentGateway` interface | The exercise names Stripe, PayPal and Redsys. Stripe is one implementation; another platform is a new one, not a change to the wallet. |
| PostgreSQL instead of the H2 that was given | What keeps a wallet right is done by the database: row locks, conditional updates, unique constraints, `on conflict`. I wanted that tested on the engine production would use, not on another one that behaves almost the same. It also lets separate processes share the data, which an in-memory H2 cannot. |

## How a deposit works

1. **Record it.** Insert a `PENDING` transaction. If the key was already used on that wallet nothing is inserted,
   and the request is answered from the existing row: the same deposit if it completed, the answer the first
   request got if it failed, `409` if it is still being processed or the key was used for something else.
   "Something else" is another operation or another amount. The card is not compared, because it is never stored.
2. **Charge the card**, through the `PaymentGateway`.
3. **Credit the wallet.** In one database transaction, move the transaction from `PENDING` to `COMPLETED` and add
   the amount to the balance. The move is `... where status = 'PENDING'` and the credit only runs if it changed a
   row, so a deposit is credited at most once.

The simulator confirms a charge with HTTP 200, a payment id and the amount. The amount must match the request.
A unique index on the payment id applies across wallets. If two deposits receive the same id, the second one
goes to review. Refunding that id could undo the first customer's payment.

| What happened | Status in the history | HTTP |
|---|---|---|
| The simulator confirmed the charge and the wallet was credited | `COMPLETED` | `201` |
| The amount was too small | `FAILED` | `422` |
| The call was refused before dispatch, the platform was unreachable or it explicitly rejected the request | `FAILED` | `503` |
| A timeout, an unexpected response, a mismatched amount or a duplicate payment id | `RECONCILIATION` | `502` |
| The charge succeeded but the wallet could not be credited, and the refund is still unconfirmed | `REFUND_PENDING` | `500` |
| The platform confirmed the full refund | `REFUNDED` | `500` for the unsuccessful deposit |

**Retries.** Keep the same key after a timeout. A new key means a separate deposit and can charge the card
again while the first call is in flight. Once a deposit reaches `RECONCILIATION` or `REFUND_PENDING`, a new
key for that wallet and amount gets `409` before the card is charged. This also delays a legitimate second
deposit of the same amount. Deposits of other amounts and balance reads can continue.

**An interrupted request.** Every minute each instance flags deposits pending for over two minutes for
reconciliation. If a valid charge arrives after that, the wallet records the payment id and `REFUND_PENDING`
before requesting a refund. A late refusal can clear the hold. A refund needs HTTP 200 and a receipt with
a refund id, the original payment id and the full amount. An empty `202` keeps the refund pending.
If both credit and recording the refund fail, the payment id is in the application log for investigation.

**Reconciliation.** The simulator offers neither payment lookup nor idempotent charges. Unresolved payments
need manual review against provider records. With a real provider I would use the deposit id as the provider
idempotency key and correlate the result through a webhook or lookup before settling the deposit or refund.
The service never retries an uncertain charge automatically.

**Availability.** Each instance allows up to 32 simultaneous Stripe calls, configured by
`stripe.simulator.max-concurrent-calls`. There is no waiting queue. A circuit breaker pauses new charges for
30 seconds when at least half the last 20 calls fail, with a minimum of 10 calls. Amount refusals are excluded.
Two probes test recovery. Refunds share the same concurrency limit and can run while the charge circuit is
open. Micrometer records `wallet.deposits` gauges by status for pending deposits, reconciliation and pending refunds.

**Upgrade.** Flyway V2 converts existing unconfirmed and refund outcomes to the corresponding statuses.
Reconcile any repeated non-null payment ids before upgrading. The unique index stops the migration if it
finds duplicates, preserving the ledger for review.

## Purchases, refunds and history

- A purchase that fails for lack of funds leaves nothing in the ledger, so its key can be used again once there
  is money. Nothing happened that needs remembering. A deposit that the card refused is different, and is kept
  as `FAILED`.
- A purchase key identifies an amount and a reference: the same key with another of either is a `409`, not a
  replay of the first purchase.
- Only a purchase of that wallet can be refunded; anything else is a `404`. The money goes back to the wallet.
  Sending the money of a deposit back to the card is a different operation, and is not done.
- The history reads the ledger newest first through an index on `(wallet_id, created_at)`, in pages of 20 (100 at
  most). It returns `has_next` and no total, so it never counts the whole history. Failed and pending deposits
  are listed too, with their status.

## Packages

A core with two adapters, under `com.playtomic.tests.wallet`:

| Package | Contents | Depends on |
|---|---|---|
| `core` | Entities, repositories, ledger, the three services, the job that flags abandoned deposits and the `PaymentGateway` interface | neither of the other two |
| `api` | Controller, request and response records, error handling, Swagger | `core` |
| `stripe` | `StripePaymentGateway`, on top of the `StripeService` that was given. It translates Stripe's errors into the three the wallet understands: rejected, not available, or outcome unknown | `core` |

The exercise came with `api` and `service`, with the Stripe client inside `service`, next to the business logic.
I also wanted the compiler to protect the balance: the repositories and the ledger are package-private inside
`core`, and so is everything in `api` and `stripe`. From outside, the only way to change a balance is through
`WalletService`, `DepositService` and `PurchaseService`. I did not split `core` into more layers: it would be more
packages than this needs, and those classes would have to become public.

## Changes to the code that was given

- `StripeService.refund` called the charges URL. The refunds URL is now read as a `String`, because `{payment_id}`
  is not a valid `URI`.
- The error handler only handled `422`: any other error was read as a successful response with no payment. Now
  explicit refusals are distinguished from unexpected responses and timeouts.
- The timeouts of the Stripe client are settings, so a test can make one happen.
- `Payment` had no way to read its id, and a response with a null or blank id was accepted as a payment.
- Removed `spring-boot-starter-data-rest`, which nothing here uses. It publishes public repositories as a REST
  API. The repositories here are package-private, so a balance is only reachable through the services.
- The `*IT` class was never run by `mvn test` or `mvn verify`. Added the failsafe plugin.
- Replaced H2 with PostgreSQL and added `docker-compose.yml`.
- Added Flyway (Hibernate only validates the schema), bean validation, springdoc and actuator, of which only
  `/actuator/health` is exposed: readiness includes the database, liveness does not. For the tests only: WireMock
  and Testcontainers.
- The card number is not stored or logged.

## Tests

Run the suite with `mvn verify`.

| Type | Class | What it covers |
|---|---|---|
| Unit | `DepositServiceTest`, `PurchaseServiceTest`, `StripePaymentGatewayTest` | The decisions of each flow and the translation of Stripe's errors, with mocks |
| HTTP client | `StripeServiceTest` | `StripeService` against WireMock: request sent, response read, errors. My answer to "how would you test this?" |
| Persistence | `WalletLedgerTest` | The ledger on PostgreSQL with the real schema, each call in its own transaction as in the application: no overspending, a purchase that can not be paid rolls back, credit once, refund once, abandoned deposits |
| Web layer | `WalletControllerTest` | JSON contract, validation and status codes of every endpoint, with the services mocked |
| End to end | `WalletApplicationIT` | Two instances of the application on one PostgreSQL, with WireMock as the payments platform |

The end-to-end tests send HTTP requests to instances sharing one PostgreSQL database. Some tests use
row locks or temporary constraints to interrupt a write after the payment platform receives the charge.
The availability tests start isolated instances so they can open a circuit or exhaust capacity independently.

- **The life of a wallet**: created empty, deposits, purchases until the money runs out, refunds, and the history.
- **Failures**: a rejected charge, a refused request, an unknown outcome, a charge without a payment id, a broken
  connection, a charge that arrives after its deposit was given up, repeated and misused keys, not enough funds,
  refunding twice or refunding what is not a purchase.
- **Interrupted payments** cover client timeouts during credit, a rolled-back credit, an unavailable settlement
  store and lost or incorrect refund responses. The tests check the payment id, replay behavior and call counts.
- **Availability** covers balance reads during a slow charge, capacity recovery and routing to a healthy instance.
- **Concurrency**: 30 deposits of one wallet, 10 deposits with the same key, 20 purchases with money for 10,
  10 refunds of one purchase, and all three operations at once. Afterwards the balance is compared with what the
  ledger adds up to.

## Not done, to discuss

- **Who owns a wallet.** The API has no authentication and no owner on the wallet. Anybody who knows a wallet id
  can read it, deposit into it and spend from it. The ids are random UUIDs, so they cannot be guessed, but that is
  not access control. I left it out because it would grow the scope a lot: users, tokens, an owner on every
  wallet. With it, each endpoint would compare the owner of the wallet with the authenticated caller, and a
  purchase would only be accepted from the service that sells the booking.
- **Checking unconfirmed charges with the payments platform and retrying the refunds that are owed**, designed
  above.
- **Partial refunds.** They need a refunded amount per purchase, updated with the same kind of conditional
  statement (`... and refunded + ? <= amount`), instead of the unique constraint.
- **Refunding a deposit to the card.** `PaymentGateway` already has `refund` for it.
- **A wallet with a lot of traffic.** All writes to one wallet queue on its row. That is fine for a player's
  wallet. For thousands of movements a minute I would stop updating a balance row and compute it from the ledger,
  with periodic snapshots.
- **History with a cursor.** Page numbers shift when transactions arrive between two requests; a cursor on
  `(created_at, id)` does not.
- More than one currency and distributed tracing.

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

A deposit always ends: `COMPLETED`, or `FAILED` with a reason. Nothing stays `PENDING` for longer than a request
takes, or about three minutes if its instance died.

| What happens | How the deposit ends | To the client |
|---|---|---|
| The platform rejects the charge (`422`) | Nothing was charged. `FAILED` with the platform's reason, `amount_too_small`. | `422` |
| The platform is not available: it cannot be reached (connection refused, unknown host), or it answers any other `4xx` (credentials, rate limit) | Nothing was charged, and it is not about this payment. `FAILED`, `payments_platform_unavailable`. | `503` |
| The platform times out, answers `5xx`, or answers OK without a payment id | The card may have been charged, and there is no payment id to credit or to refund. `FAILED`, `charge_unconfirmed`. It is not retried, because the simulator takes no idempotency key and a retry could charge twice. | `502` |
| The charge succeeded but the credit failed | `FAILED` with `credit_failed_refund_pending` first, and only then refunded, so a deposit can never be both credited and refunded. When the platform confirms the refund the reason becomes `credit_failed_refunded`. If the refund fails, the row keeps the payment id and keeps saying that the money is owed. If the database is still down, the refund cannot be recorded and is not sent: the payment id is in the log and the deposit ends as `charge_unconfirmed`. | `500` |
| The instance dies between recording the deposit and ending it | Nobody is left to end it. Every instance runs a job, every minute, that fails the deposits pending for more than two minutes as `charge_unconfirmed`. It is one `UPDATE`, so it does not matter how many instances run it. | None: the request died. The same key later gets `502`. |

In every case the client can try again with a new key. Once the first request has ended, repeating its key gets
the same answer again.

**Why an unconfirmed charge fails the deposit instead of leaving it pending.** Pending would block the key for
ever, and nothing in this service could ever resolve it. Failed is a final answer: the wallet is never credited
with money that was not proved, the client knows it has to try again, and the reason marks exactly the deposits
that somebody has to check. The cost is the same either way: a client that tries again can be charged twice if the
first charge did go through, until that deposit is checked and refunded.

**A request that is slower than the job.** Completing and failing are both conditional on the deposit being
pending, so only one of them happens. If the job fails a deposit while its request is still waiting for the
platform, the request finds that it can not complete it, does not credit the wallet, and refunds its own charge.
The end-to-end test does exactly this. The two minutes are measured with the clocks of the instances, so they have
to stay well above the 12 seconds a request can take plus any difference between those clocks.

### Not built: checking with the payments platform

Two reasons mean that the customer's money may be with the platform and not in the wallet:
`charge_unconfirmed` (maybe charged, no payment id) and `credit_failed_refund_pending` (charged, refund not
confirmed). The ledger marks them, and they are the only deposits that need attention. Closing them needs:

1. **Tag the charge.** Send our transaction id to the platform as its idempotency key. The real Stripe accepts
   one, and it also makes the charge itself safe to retry.
2. **Ask the platform** for the charge of each `charge_unconfirmed` deposit, and refund it if it exists. It is
   refunded and not credited, because the client was already told that the deposit failed and may have made
   another one. The simulator cannot be asked what happened to a charge, which is why this is not built: a job
   that cannot find out would be fake.
3. **Retry the refunds that are owed.** A job selects the `credit_failed_refund_pending` deposits with
   `for update skip locked`, so two instances never take the same one, and asks for the refund again.
4. **Alert** on either reason that stays for too long.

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
| `core` | Entities, repositories, ledger, the three services, the job that fails abandoned deposits and the `PaymentGateway` interface | neither of the other two |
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
  any other `4xx` means that Stripe did not take the request (nothing was charged) and a `5xx` is an unknown
  outcome.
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

`mvn verify` runs 129 tests.

| Type | Class | What it covers |
|---|---|---|
| Unit | `DepositServiceTest`, `PurchaseServiceTest`, `StripePaymentGatewayTest` | The decisions of each flow and the translation of Stripe's errors, with mocks |
| HTTP client | `StripeServiceTest` | `StripeService` against WireMock: request sent, response read, errors. My answer to "how would you test this?" |
| Persistence | `WalletLedgerTest` | The ledger on PostgreSQL with the real schema, each call in its own transaction as in the application: no overspending, a purchase that can not be paid rolls back, credit once, refund once, abandoned deposits |
| Web layer | `WalletControllerTest` | JSON contract, validation and status codes of every endpoint, with the services mocked |
| End to end | `WalletApplicationIT` | Two instances of the application on one PostgreSQL, with WireMock as the payments platform |

The end-to-end test uses the application only through HTTP and sends each request to one instance and the next to
the other, so nothing in its 29 scenarios can depend on what one instance keeps in memory:

- **The life of a wallet**: created empty, deposits, purchases until the money runs out, refunds, and the history.
- **Failures**: a rejected charge, a refused request, an unknown outcome, a charge without a payment id, a broken
  connection, a charge that arrives after its deposit was given up, repeated and misused keys, not enough funds,
  refunding twice or refunding what is not a purchase.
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
- **A slow payments platform.** A charge holds a request thread for up to 12 seconds (2 to connect, 10 to read).
  With enough of them the instance stops answering anything, including balance reads. I would limit how many
  charges run at once and refuse the rest before charging, and add a circuit breaker.
- **Partial refunds.** They need a refunded amount per purchase, updated with the same kind of conditional
  statement (`... and refunded + ? <= amount`), instead of the unique constraint.
- **Refunding a deposit to the card.** `PaymentGateway` already has `refund` for it.
- **A wallet with a lot of traffic.** All writes to one wallet queue on its row. That is fine for a player's
  wallet. For thousands of movements a minute I would stop updating a balance row and compute it from the ledger,
  with periodic snapshots.
- **History with a cursor.** Page numbers shift when transactions arrive between two requests; a cursor on
  `(created_at, id)` does not.
- More than one currency, metrics and tracing.

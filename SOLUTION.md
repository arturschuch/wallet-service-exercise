# Solution notes

## Two purchases, one balance

Suppose a player has €30. Two €20 purchases arrive at the same time, one on each instance.
A lock in one JVM still lets the other JVM read €30. I put the check in the statement that spends the money.

```sql
UPDATE wallet
SET balance = balance - :amount
WHERE id = :wallet_id AND balance >= :amount;
```

PostgreSQL serializes the updates on that row. Once the first purchase commits, the second checks the
remaining €10 and updates zero rows. The service rolls back the second purchase and returns `422`.
Its idempotency key is free to use again after a top-up.

I replaced in-memory H2 with PostgreSQL so separate JVMs share the same rows, locks and constraints.
The [ledger](src/main/java/com/playtomic/tests/wallet/core/WalletLedger.java) records each movement and
updates the balance in one database transaction. Reading a wallet takes one primary-key lookup.
I can also check the balance against its history.

```text
balance = completed deposits + completed refunds − completed purchases
```

## What PostgreSQL enforces

| Rule | How it holds across instances |
|---|---|
| A balance cannot go below zero | The conditional debit above handles insufficient funds. A `CHECK` constraint protects the stored balance. |
| A key identifies one deposit or purchase per wallet | A unique constraint on `(wallet_id, idempotency_key)` lets one insert win. A retry reads that row. |
| A payment can fund only one deposit | A unique index on `payment_id` applies across wallets. A duplicate goes to reconciliation because refunding it could undo the original charge. |
| A purchase can be refunded in full once | The purchase ID is unique in `refunded_transaction_id`. Repeating the request returns the existing refund. |

The [schema](src/main/resources/db/migration/V1__create_wallet_tables.sql) also requires positive amounts.
When upgrading an existing database, reconcile duplicate payment IDs first. The
[V2 migration](src/main/resources/db/migration/V2__protect_deposit_outcomes.sql) stops if it finds any.

## What happens during a top-up

I call a top-up a **deposit** in the ledger and API (`POST /wallets/{walletId}/deposits`). That keeps the
resource names consistent with purchases and refunds.

1. Insert a `PENDING` deposit and commit. If the key already exists, replay its outcome. An operation still
   in progress, a different operation or a changed amount returns `409`.
2. Charge the card through the [payment gateway](src/main/java/com/playtomic/tests/wallet/core/PaymentGateway.java).
   The call runs outside the database transaction so a slow response holds no database connection or row lock.
3. Check the payment ID and amount. In one transaction, move the deposit from `PENDING` to `COMPLETED`
   and add the amount to the balance. Only the request that changes the status can credit the wallet.

The simulator rejects charges below €10. The [Stripe client](src/main/java/com/playtomic/tests/wallet/stripe/StripeService.java)
also checks the receipt before treating a charge or refund as confirmed.

| Outcome | Deposit status in history | HTTP |
|---|---|---|
| Charge confirmed and wallet credited | `COMPLETED` | `201` |
| Amount below the simulator minimum | `FAILED` | `422` |
| Call refused before dispatch, provider unreachable or request explicitly rejected | `FAILED` | `503` |
| Timeout, unexpected response, mismatched amount or duplicate payment ID | `RECONCILIATION` | `502` |
| Credit rolled back and the card refund is unconfirmed | `REFUND_PENDING` | `500` |
| Card refund confirmed after the credit rolled back | `REFUNDED` | `500` |

### If the response is lost

Retry with the **same key**. If the first €25 charge timed out, its key returns `502` without contacting
Stripe again. A new key represents a separate instruction to charge €25. Two deposits can legitimately
have the same amount, so the service cannot infer a retry from the amount. Clients must keep the original
key until they know the outcome. A `503` means no charge was made and a new attempt needs a new key.

Every minute each instance flags deposits pending for over two minutes for reconciliation. If a valid
charge arrives late, the service records the payment ID and `REFUND_PENDING` before requesting a refund.
It requires HTTP 200, a refund ID, the original payment ID and the full amount to mark it `REFUNDED`.

The hardest case I tested was taking PostgreSQL offline after the simulator charged the card.
Both the credit and the refund reservation failed. The payment ID survived only in the application log.
After recovery the deposit went to reconciliation, with the original balance intact.

The simulator has no payment lookup or provider-side idempotency, so these cases need manual review.
With a real provider I would send the deposit ID as the provider idempotency key and match the result
through a webhook or lookup before settling the deposit or retrying a refund.

## Keeping balance reads available

Each instance allows 32 simultaneous Stripe calls by default. This protects request threads when Stripe
is slow. It has no role in enforcing wallet balances or uniqueness. When all slots are busy, a call waits
up to 500 ms in arrival order, outside any database transaction. A charge still waiting at the deadline
gets `503` before dispatch. The failed key replays that result. A refund that cannot start stays `REFUND_PENDING`.

Tune `stripe.simulator.max-concurrent-calls` and `stripe.simulator.slot-wait-timeout` against provider capacity,
the number of instances and measured latency. Set the wait to `PT0S` for immediate rejection. Network timeouts
are two seconds for connection and ten seconds for reading a response.

The charge circuit opens for 30 seconds when at least half the last 20 calls fail, with a minimum of 10 calls.
Amount refusals are excluded. Refunds share the concurrency limit and can still run while the circuit is open.

Readiness checks PostgreSQL. Liveness checks the application. The `wallet.deposits` gauges count pending
deposits, reconciliation cases and outstanding refunds in the shared database. Each instance sees the same rows,
so summing the values across replicas would double-count them. Only health is exposed over HTTP by default.
[Inspect the gauges locally](README.md#inspect-deposit-metrics-locally).

## Changes to the supplied code

- `StripeService.refund` posted to the charges URL. It now expands `{payment_id}` in the refund URL and
  checks the returned payment ID and amount before confirming the refund.
- The supplied error handler only handled `422`. The client now distinguishes explicit refusals from
  uncertain outcomes and validates a successful response before crediting the wallet.
- I removed `spring-boot-starter-data-rest`. The API goes through the wallet services, so exposing repository
  operations as additional endpoints would bypass the checks around money movements.
- I added Maven Failsafe so `mvn verify` runs the integration tests. Flyway manages the PostgreSQL schema
  and Hibernate validates it.

## How I tested it

Run [the full suite](README.md#run-the-tests) with `mvn verify`. Unit tests cover the service decisions,
MockMvc checks the HTTP contract, WireMock exercises the Stripe client and Testcontainers runs PostgreSQL.

The [end-to-end tests](src/test/java/com/playtomic/tests/wallet/WalletApplicationIT.java) send HTTP requests
to separate Spring application instances sharing one database. They race purchases, deposits and refunds,
then compare the balance with the ledger. Row locks and temporary constraints let the tests interrupt a
credit after Stripe receives the charge and verify how many times the provider was called.

## Who owns a wallet?

The exercise has no user model or authentication. Anyone with a wallet ID can read its history or spend
its balance. A random UUID makes guessing difficult, but possession of an ID proves nothing about ownership.

For a live service I would store the owner on the wallet, derive the caller from an authenticated identity
and check access on every operation. Only an authorized booking service should initiate purchases and refunds.
The exercise accepts a card number and keeps it out of the ledger. I would use provider tokens in production.

## Not done, to discuss

- **Busy wallets.** Writes to one wallet serialize on its balance row. I would measure lock waits before
  changing that design. Snapshots can speed up ledger reads, but spending still needs an atomic funds check.
- **History pagination.** New movements can shift page numbers while a client is reading. A cursor on
  `(created_at, id)` would give a stable position for the next page.
- **Refunding a completed deposit back to the card.** Today the gateway only compensates a failed credit.
  For a customer withdrawal I would reserve available funds first, refund the original payment and keep
  that reservation until the provider confirms success or failure.
- **Partial purchase refunds.** The current unique constraint allows one full refund. Partial refunds need
  a running refunded amount and a conditional update that caps the total at the purchase amount.
- **Other currencies.** Wallets currently use EUR. Each movement would need a currency and an explicit
  conversion policy before accepting a payment in a different one.

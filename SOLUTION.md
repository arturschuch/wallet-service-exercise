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

Retry with the **same key**. A new key can trigger a second charge while the first is in flight.
Once a deposit reaches `RECONCILIATION` or `REFUND_PENDING`, a new key for the same wallet and amount
gets `409`. That also delays a legitimate second deposit of that amount.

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

Each instance limits Stripe calls to 32 by default, with a two-second connect timeout and a ten-second
read timeout. When all slots are busy, a new charge gets `503` immediately. The charge circuit opens for
30 seconds when at least half the last 20 calls fail, with a minimum of 10 calls. Amount refusals are
excluded. Refunds share the concurrency limit and can still run while the circuit is open.

Readiness checks PostgreSQL. Liveness checks the application. The `wallet.deposits` gauges count pending
deposits, reconciliation cases and outstanding refunds.

## How I tested it

Run [the full suite](README.md#run-the-tests) with `mvn verify`. Unit tests cover the service decisions,
MockMvc checks the HTTP contract, WireMock exercises the Stripe client and Testcontainers runs PostgreSQL.

The [end-to-end tests](src/test/java/com/playtomic/tests/wallet/WalletApplicationIT.java) send HTTP requests
to separate Spring application instances sharing one database. They race purchases, deposits and refunds,
then compare the balance with the ledger. Row locks and temporary constraints let the tests interrupt a
credit after Stripe receives the charge and verify how many times the provider was called.

## Scope

Wallets use EUR and purchases support full refunds. Partial refunds would need a running refunded amount
with a conditional update to cap it at the purchase amount. For a live service I would also check wallet
ownership on every request and accept card tokens. This exercise accepts a card number as requested and
keeps it out of the ledger.

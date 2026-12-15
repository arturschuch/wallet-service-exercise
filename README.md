# Wallet service

My solution to the [Playtomic backend exercise](#the-exercise-as-it-was-given). The two required operations are
reading a wallet and topping it up by card. The API calls a top-up a **deposit** (`POST /wallets/{walletId}/deposits`).
I also implemented purchases, full refunds and transaction history to test what happens when several requests
compete for the same balance.

```mermaid
flowchart LR
    client[Client] --> a["Wallet API · JVM 1"]
    client --> b["Wallet API · JVM 2"]
    a --> db[(PostgreSQL)]
    b --> db
    a --> stripe[Stripe simulator]
    b --> stripe
```

A retry can land on either instance. Both write to the same PostgreSQL database, so I enforce the balance
and uniqueness rules there. [Solution notes](SOLUTION.md) walk through two concurrent purchases and what
happens when a card charge times out.

## Run locally

You'll need Java 17, Maven and Docker with Compose. Start PostgreSQL and the Stripe simulator, then run the API.

```sh
docker compose up -d
mvn spring-boot:run
```

Open [Swagger UI](http://localhost:8090/swagger-ui.html) to try all six endpoints.

## Try a deposit twice

Run this in another terminal with `curl` and `jq`. It creates an empty wallet and sends the same €25 deposit twice.

```sh
api=http://localhost:8090
wallet_id=$(curl -fsS -X POST "$api/wallets" | jq -er '.id')

for attempt in 1 2
do
  curl -fsS "$api/wallets/$wallet_id/deposits" \
    -H 'Content-Type: application/json' \
    -H 'Idempotency-Key: demo-deposit' \
    -d '{"credit_card":"4242 4242 4242 4242","amount":25}' | jq '{id, status}'
done

curl -fsS "$api/wallets/$wallet_id" | jq '{balance, currency}'
```

Both responses should show the same transaction ID and `COMPLETED`. The final balance should be **€25**.
Use the same key when retrying a request whose response you lost. A new key starts a separate deposit
and can charge the card again, even for the same amount.

To try this across JVMs, start a second instance in another terminal. Then change `api` to
`http://localhost:8091` and rerun just the deposit loop and balance check with the same `wallet_id`.

```sh
mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8091
```

## Inspect deposit metrics locally

Only health is exposed by default. To include metrics for a local run, start the API with these arguments
in place of the usual start command. The management port listens only on loopback.

```sh
mvn spring-boot:run -Dspring-boot.run.arguments="--management.server.port=9090 --management.server.address=127.0.0.1 --management.endpoints.web.exposure.include=health,metrics"
```

In another terminal, query an individual status. The other available tags are `PENDING` and `REFUND_PENDING`.

```sh
curl -fsS 'http://127.0.0.1:9090/actuator/metrics/wallet.deposits?tag=status:RECONCILIATION'
```

## Run the tests

```sh
mvn verify
```

Docker must be running. Testcontainers starts PostgreSQL and WireMock stands in for Stripe, so you can run
the suite with the Compose services stopped. [GitHub Actions](.github/workflows/verify.yml) runs the same
command on pull requests.

## The exercise, as it was given

> The statement mentions an H2 database and starting the simulator by hand. I replaced both with the
> `docker-compose.yml` above; [SOLUTION.md](SOLUTION.md) says why.

In Playtomic, we have a service to manage our wallets. Our players can top-up their wallets using a credit card and spend that money on our platform (bookings, racket rentals, ...)

That service has the following operations:
- You can query your balance.
- You can top-up your wallet. In this case, we charge the amount using a third-party payments platform (stripe, paypal, redsys).
- You can spend your balance on purchases in Playtomic. 
- You can return these purchases, and your money is refunded.
- You can check your history of transactions.

This exercise consists of building a proof of concept of that wallet service.
You have to code endpoints for these operations:
1. Get a wallet using its identifier.
1. Top-up money in that wallet using a credit card number. It has to charge that amount internally using a third-party platform.

You don't have to write the following operations, but we will discuss possible solutions during the interview:
1. How to spend money from the wallet.
1. How to refund that money.

The basic structure of a wallet is its identifier and its current balance. If you think you need extra fields, add them. We will discuss it in the interview. 

So you can focus on these problems, you have here a maven project with a Spring Boot application. It already contains
the basic dependencies and an H2 database. There are development and test profiles.

You can also find an implementation of the service that would call to the real payments platform (StripeService).
This implementation is calling to a simulator that you can run locally with Docker (code in `stripe-simulator`). Take into account
that this simulator will return 422 http error codes under certain conditions.
```
docker build -t stripe-simulator stripe-simulator
docker run -d --name stripe-simulator -p 11111:11111 stripe-simulator
```

Consider that this service must work in a microservices environment in high availability. You should care about concurrency too.

You can spend as much time as you need but we think that 4 hours is enough to show [the requirements of this job.](OFFER.md)
You don't have to document your code, but you can write down anything you want to explain or anything you have skipped.
You don't need to write tests for everything, but we would like to see different types of tests.

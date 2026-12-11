# Wallet service

My solution to the Playtomic backend technical test. This repository has two documents:

- **What was requested**: the statement of the exercise, kept exactly as it was given, at the end of this file.
- **What I decided and why**: [SOLUTION.md](SOLUTION.md). It explains the decisions I took, how the service stays
  correct with several instances, what I changed in the code that was given, and what I left out.

## Run it

```
docker compose up -d
mvn spring-boot:run
```

`docker compose up -d` starts what the service needs around it: a PostgreSQL and the Stripe simulator.

The endpoints are documented with Swagger, where they can also be tried: http://localhost:8090/swagger-ui.html

To see two instances share the same wallets, start a second one on another port:

```
mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8091
```

## Test it

```
mvn verify
```

The tests that touch the database start their own PostgreSQL with Testcontainers, so Docker has to be running, but
not the compose stack.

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

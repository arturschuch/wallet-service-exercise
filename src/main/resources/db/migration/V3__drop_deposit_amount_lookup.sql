-- A deposit is identified by wallet and idempotency key, regardless of other deposits of the same amount.
drop index wallet_transaction_unresolved;

create table wallet (
    id         uuid                     primary key,
    balance    numeric(19, 2)           not null,
    currency   varchar(3)               not null,
    created_at timestamp with time zone not null,
    constraint wallet_balance_not_negative check (balance >= 0)
);

-- Ledger of everything that moves money in or out of a wallet: deposits, purchases and refunds.
create table wallet_transaction (
    id              uuid                     primary key,
    wallet_id       uuid                     not null references wallet (id),
    type            varchar(20)              not null,
    status          varchar(20)              not null,
    amount          numeric(19, 2)           not null,
    idempotency_key varchar(255),
    reference       varchar(255),
    refunded_transaction_id uuid             references wallet_transaction (id),
    payment_id      varchar(255),
    failure_reason  varchar(255),
    created_at      timestamp with time zone not null,
    updated_at      timestamp with time zone not null,
    constraint wallet_transaction_amount_positive check (amount > 0),
    -- A client key identifies one deposit or purchase of a wallet.
    constraint wallet_transaction_idempotency_key unique (wallet_id, idempotency_key),
    -- A purchase can be refunded once.
    constraint wallet_transaction_one_refund unique (refunded_transaction_id)
);

create index wallet_transaction_history on wallet_transaction (wallet_id, created_at);
-- Only deposits are ever pending, and only for the seconds their charge takes: this index stays tiny
-- and lets the job that fails the abandoned ones find them without reading the whole ledger.
create index wallet_transaction_pending on wallet_transaction (created_at) where status = 'PENDING';

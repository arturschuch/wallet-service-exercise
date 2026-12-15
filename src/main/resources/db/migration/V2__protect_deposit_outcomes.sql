-- One provider. A charge belongs to at most one deposit, including a charge awaiting refund.
-- Stop on historical duplicates so they can be reconciled before the upgrade.
create unique index wallet_transaction_payment on wallet_transaction (payment_id)
    where payment_id is not null;

update wallet_transaction
set status = case failure_reason
    when 'charge_unconfirmed' then 'RECONCILIATION'
    when 'credit_failed_refund_pending' then 'REFUND_PENDING'
    when 'credit_failed_refunded' then 'REFUNDED'
end
where type = 'DEPOSIT' and status = 'FAILED'
  and failure_reason in ('charge_unconfirmed', 'credit_failed_refund_pending', 'credit_failed_refunded');

create index wallet_transaction_unresolved on wallet_transaction (wallet_id, amount)
    where status in ('RECONCILIATION', 'REFUND_PENDING');

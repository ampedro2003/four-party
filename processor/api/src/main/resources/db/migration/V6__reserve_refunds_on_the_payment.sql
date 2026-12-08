-- Refunds reserve their amount on the payment (money review of PR6): one conditional UPDATE per
-- refund, so concurrent refunds can't together exceed the capture. A failed refund releases it.
ALTER TABLE payments ADD COLUMN refunded_amount_minor bigint NOT NULL DEFAULT 0;

UPDATE payments p SET refunded_amount_minor = r.total
FROM (SELECT payment_id, sum(amount_minor) AS total FROM refunds WHERE status <> 'FAILED' GROUP BY payment_id) r
WHERE p.id = r.payment_id;

ALTER TABLE payments ADD CONSTRAINT payments_refunds_within_capture CHECK (
    refunded_amount_minor >= 0 AND refunded_amount_minor <= coalesce(captured_amount_minor, 0));

-- A refund in a batch the network refused for its content is held for a human, like a payment.
ALTER TABLE refunds ADD COLUMN clearing_rejection text;
ALTER TABLE refunds ADD CONSTRAINT refunds_clearing_rejection CHECK (
    clearing_rejection IS NULL OR clearing_status = 'REJECTED');

-- A refund whose sale the network rejected never goes to it: it fails, unsent (contract review of PR6).
ALTER TABLE refunds DROP CONSTRAINT refunds_failed_when;
ALTER TABLE refunds ADD CONSTRAINT refunds_failed_when CHECK (
    status <> 'FAILED' OR clearing_status = 'REJECTED'
    OR (clearing_status IS NULL AND failure_reason = 'SALE_NOT_CLEARED'));

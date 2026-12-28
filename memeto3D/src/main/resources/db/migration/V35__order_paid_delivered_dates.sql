-- V35: record when an order was paid and when the customer received it.
-- paid_at is filled from the payment transactions. delivered_at stays empty for old orders: that date was never stored.
ALTER TABLE public.print_orders ADD COLUMN IF NOT EXISTS paid_at TIMESTAMPTZ;
ALTER TABLE public.print_orders ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMPTZ;

UPDATE public.print_orders o
SET paid_at = t.paid_at
FROM (
    SELECT order_id, MIN(paid_at) AS paid_at
    FROM public.payment_transactions
    WHERE status IN ('PAID', 'SUCCESS')
    GROUP BY order_id
) t
WHERE t.order_id = o.id
  AND o.paid_at IS NULL;

-- Order codes were "ORD-<yyyyMMdd>-<4 random digits>": only 10,000 values per day, so collisions on the unique
-- index idx_print_orders_order_code caused 500s at checkout (birthday problem, ~50% at ~120 orders/day).
-- A sequence guarantees a unique numeric suffix.
CREATE SEQUENCE IF NOT EXISTS public.order_code_seq START WITH 1 INCREMENT BY 1;

-- V32 marked every product as needing the customer's own 3D model, which left nothing that could be added to the cart.
-- A product is now sold as is unless staff turn the flag on. This clears the flag on ALL existing products: the
-- portrait and other personalized ones must be marked again afterwards.
ALTER TABLE products ALTER COLUMN requires_personal_model SET DEFAULT FALSE;
UPDATE products SET requires_personal_model = FALSE;

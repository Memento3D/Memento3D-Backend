-- V33 also cleared the flag on existing products, which are likeness-based keepsakes: buying one straight from the cart
-- leaves the workshop with a paid order and no model to print. Put the flag back. V33's column default stays FALSE, so
-- products created from now on are sold as is unless staff turn the flag on; staff can clear it for any product here too.
UPDATE products SET requires_personal_model = TRUE;

-- A personalized keepsake (portrait statue, couple figure, avatar keychain...) is printed from the customer's own 3D
-- model. Such a product must not be bought straight from the catalog cart, where no model is attached and the
-- workshop cannot know whose likeness to print: it is ordered through the custom print flow from a finished model.
-- Every product in the current catalog is a likeness-based keepsake, so the flag defaults to true; staff clear it for
-- a product that is sold as is.
ALTER TABLE products ADD COLUMN IF NOT EXISTS requires_personal_model BOOLEAN NOT NULL DEFAULT TRUE;

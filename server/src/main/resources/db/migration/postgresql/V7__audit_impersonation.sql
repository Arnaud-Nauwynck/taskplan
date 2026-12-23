-- The authenticated principal of a write made with Taskplan-As (bead taskplan-j1f.9); actor is the impersonated one.
ALTER TABLE audit ADD COLUMN impersonated_by text;

-- The fields a MODIFIED event changed, with their value before the write: a watch with a field selector needs them to see
-- an object enter or leave its selection (bead taskplan-sru.11). Null for events written before this migration.
ALTER TABLE event ADD COLUMN previous_fields jsonb;

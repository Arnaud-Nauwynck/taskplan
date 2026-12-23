-- Query indexes of the PostgreSQL storage backend (bead taskplan-rxz.15). The expression indexes of a type's indexedFields
-- are not here: the store creates them when the type is declared.

-- ltree labels accept '-', which plan segments may contain, from PostgreSQL 16 on.
DO $$
BEGIN
    IF current_setting('server_version_num')::int < 160000 THEN
        RAISE EXCEPTION 'taskplan needs PostgreSQL 16 or later';
    END IF;
END $$;

-- a trusted extension: the owner of the database may create it
CREATE EXTENSION IF NOT EXISTS ltree;

-- label selectors: labels @> '{"key":"value"}'
CREATE INDEX resource_labels_idx ON resource USING gin (labels jsonb_path_ops);

-- a plan with its sub-plans: text2ltree(plan) <@ 'a.b'
CREATE INDEX resource_plan_tree_idx ON resource USING gist (text2ltree(plan));

-- the default list order
CREATE INDEX resource_created_idx ON resource (type, created_time, plan COLLATE "C", id COLLATE "C");

-- The tokens of every string of the body, written by the store. q= narrows on them and then checks the type's textFields.
ALTER TABLE resource ADD COLUMN words text[] NOT NULL DEFAULT '{}';

-- rows written before this migration (the database's idea of a letter is close enough to the store's)
UPDATE resource r
SET words = coalesce(
        (SELECT array_agg(DISTINCT token)
         FROM jsonb_path_query(r.body, 'strict $.** ? (@.type() == "string")') AS s(value),
              regexp_split_to_table(lower(s.value #>> '{}'), '[^[:alnum:]]+') AS token
         WHERE token <> '' AND length(token) <= 500),
        '{}');

CREATE INDEX resource_words_idx ON resource USING gin (words);

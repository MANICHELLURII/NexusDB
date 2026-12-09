ALTER TABLE store_identity ADD COLUMN payload_mode varchar(8)
    CHECK (payload_mode IN ('LOCAL', 'REMOTE'));

CREATE TABLE storage_nodes (
    id varchar(63) PRIMARY KEY CHECK (id ~ '^[a-z0-9][a-z0-9-]{0,62}$'),
    address varchar(512) NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('ACTIVE', 'DRAINING', 'UNAVAILABLE'))
);

CREATE TABLE storage_topologies (
    generation bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    virtual_nodes integer NOT NULL CHECK (virtual_nodes BETWEEN 1 AND 4096),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE storage_topology_members (
    generation bigint NOT NULL REFERENCES storage_topologies(generation),
    node_id varchar(63) NOT NULL REFERENCES storage_nodes(id),
    address varchar(512) NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('ACTIVE', 'DRAINING', 'UNAVAILABLE')),
    PRIMARY KEY (generation, node_id)
);
CREATE INDEX topology_members_node ON storage_topology_members(node_id);

CREATE TABLE chunk_locations (
    hash varchar(64) PRIMARY KEY REFERENCES chunks(hash),
    node_id varchar(63) NOT NULL REFERENCES storage_nodes(id),
    topology_generation bigint NOT NULL REFERENCES storage_topologies(generation)
);
CREATE INDEX chunk_locations_node ON chunk_locations(node_id);

CREATE TABLE chunk_migrations (
    id uuid PRIMARY KEY,
    hash varchar(64) NOT NULL REFERENCES chunk_locations(hash),
    source_node varchar(63) NOT NULL REFERENCES storage_nodes(id),
    target_node varchar(63) NOT NULL REFERENCES storage_nodes(id),
    topology_generation bigint NOT NULL REFERENCES storage_topologies(generation),
    state varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'DONE', 'SUPERSEDED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    CHECK (source_node <> target_node),
    UNIQUE (hash, source_node, target_node, topology_generation)
);
CREATE INDEX chunk_migrations_jobs ON chunk_migrations(state, created_at, id);
CREATE INDEX chunk_migrations_source ON chunk_migrations(source_node);
CREATE INDEX chunk_migrations_target ON chunk_migrations(target_node);
CREATE INDEX chunk_migrations_topology ON chunk_migrations(topology_generation);

CREATE FUNCTION check_remote_chunk_placement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT payload_mode FROM store_identity WHERE singleton) = 'REMOTE'
       AND NOT EXISTS (SELECT 1 FROM chunk_locations WHERE hash = NEW.chunk_hash) THEN
        RAISE EXCEPTION 'Remote chunk placement is required before manifest publication'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER require_remote_chunk_placement
    BEFORE INSERT ON manifest_chunks
    FOR EACH ROW EXECUTE FUNCTION check_remote_chunk_placement();

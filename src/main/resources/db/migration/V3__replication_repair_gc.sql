ALTER TABLE store_identity ADD COLUMN replication_factor integer CHECK (replication_factor BETWEEN 1 AND 8);
ALTER TABLE store_identity ADD COLUMN write_quorum integer CHECK (write_quorum BETWEEN 1 AND replication_factor);
ALTER TABLE store_identity ADD COLUMN maintenance boolean NOT NULL DEFAULT false;

CREATE TABLE chunk_replicas (
    hash varchar(64) NOT NULL REFERENCES chunks(hash),
    node_id varchar(63) NOT NULL REFERENCES storage_nodes(id),
    state varchar(12) NOT NULL DEFAULT 'READY' CHECK (state IN ('READY','MISSING','CORRUPT','UNREACHABLE')),
    revision bigint NOT NULL DEFAULT 1,
    observed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (hash,node_id)
);
CREATE INDEX chunk_replicas_node ON chunk_replicas(node_id);
INSERT INTO chunk_replicas(hash,node_id) SELECT hash,node_id FROM chunk_locations;

CREATE TABLE replica_repairs (
    id uuid PRIMARY KEY,
    hash varchar(64) NOT NULL REFERENCES chunks(hash),
    target varchar(63) NOT NULL REFERENCES storage_nodes(id),
    generation bigint NOT NULL REFERENCES storage_topologies(generation),
    state varchar(12) NOT NULL CHECK (state IN ('QUEUED','RUNNING','DONE','FAILED','SUPERSEDED')),
    attempts integer NOT NULL DEFAULT 0,
    available_at timestamptz NOT NULL DEFAULT now(),
    lease uuid,
    lease_until timestamptz,
    last_error varchar(40),
    UNIQUE (hash,target,generation)
);
CREATE INDEX repair_queue ON replica_repairs(state,available_at);
CREATE INDEX repair_target ON replica_repairs(target);

CREATE TABLE gc_candidates (
    node_id varchar(63) NOT NULL,
    kind varchar(8) NOT NULL CHECK (kind IN ('CHUNK','STAGE')),
    item varchar(96) NOT NULL,
    file_stamp bigint NOT NULL,
    first_seen timestamptz NOT NULL DEFAULT now(),
    last_seen timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    attempts integer NOT NULL DEFAULT 0,
    reclaimed bigint NOT NULL DEFAULT 0,
    last_error varchar(40),
    PRIMARY KEY (node_id,kind,item)
);

CREATE INDEX gc_pending_candidates ON gc_candidates(first_seen) WHERE completed_at IS NULL;
CREATE TABLE gc_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    node_id varchar(63) NOT NULL,
    kind varchar(8) NOT NULL,
    item varchar(96) NOT NULL,
    outcome varchar(16) NOT NULL,
    reclaimed bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION guard_replicated_version() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    store record;
BEGIN
    -- This lock orders version publication against beginning maintenance.
    SELECT payload_mode,write_quorum,maintenance INTO store FROM store_identity WHERE singleton FOR SHARE;
    IF store.payload_mode = 'REMOTE' THEN
        IF store.maintenance THEN
            RAISE EXCEPTION 'Distributed store is in maintenance' USING ERRCODE = 'NX503';
        END IF;
        IF EXISTS (
           SELECT 1 FROM manifest_chunks m WHERE m.manifest_id = NEW.manifest_id
           AND (SELECT count(*) FROM chunk_replicas r JOIN storage_nodes n ON r.node_id = n.id
                WHERE r.hash = m.chunk_hash AND r.state='READY' AND n.state <> 'UNAVAILABLE') < store.write_quorum
        ) THEN
            RAISE EXCEPTION 'Insufficient verified replica acknowledgements' USING ERRCODE = 'NX503';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER require_replicated_version BEFORE INSERT ON versions
    FOR EACH ROW EXECUTE FUNCTION guard_replicated_version();

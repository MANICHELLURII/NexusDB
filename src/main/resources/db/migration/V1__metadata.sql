CREATE TABLE store_identity (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid()
);
INSERT INTO store_identity DEFAULT VALUES;

CREATE TABLE accounts (
    id uuid PRIMARY KEY,
    username varchar(64) NOT NULL UNIQUE CHECK (username ~ '^[a-z0-9][a-z0-9_-]{2,63}$'),
    password_hash varchar(60) NOT NULL,
    role varchar(8) NOT NULL CHECK (role IN ('USER', 'ADMIN'))
);

CREATE TABLE objects (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES accounts(id),
    name varchar(64) NOT NULL CHECK (name ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
    head_version_id uuid,
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0),
    created_at timestamptz NOT NULL,
    UNIQUE (owner_id, name),
    CHECK ((head_version_id IS NULL) = (generation = 0))
);
CREATE INDEX objects_owner_order ON objects(owner_id, created_at DESC, id DESC);
CREATE INDEX objects_order ON objects(created_at DESC, id DESC);

CREATE TABLE chunks (
    hash varchar(64) PRIMARY KEY CHECK (hash ~ '^[0-9a-f]{64}$'),
    size integer NOT NULL CHECK (size BETWEEN 1 AND 16777216)
);
CREATE TABLE manifests (
    id uuid PRIMARY KEY,
    filename varchar(255) NOT NULL,
    size bigint NOT NULL CHECK (size BETWEEN 0 AND 1099511627776),
    created_at timestamptz NOT NULL,
    file_hash varchar(64) NOT NULL CHECK (file_hash ~ '^[0-9a-f]{64}$')
);
CREATE TABLE manifest_chunks (
    manifest_id uuid NOT NULL REFERENCES manifests(id),
    position integer NOT NULL CHECK (position BETWEEN 0 AND 65535),
    chunk_hash varchar(64) NOT NULL REFERENCES chunks(hash),
    PRIMARY KEY (manifest_id, position)
);
CREATE INDEX manifest_chunks_hash ON manifest_chunks(chunk_hash);

CREATE TABLE versions (
    id uuid PRIMARY KEY,
    object_id uuid NOT NULL REFERENCES objects(id),
    generation bigint NOT NULL CHECK (generation > 0),
    manifest_id uuid NOT NULL REFERENCES manifests(id),
    parent_id uuid,
    created_at timestamptz NOT NULL,
    message varchar(4096),
    UNIQUE (object_id, id),
    UNIQUE (object_id, generation),
    CHECK ((parent_id IS NULL) = (generation = 1)),
    CHECK (parent_id IS DISTINCT FROM id),
    FOREIGN KEY (object_id, parent_id) REFERENCES versions(object_id, id)
);
CREATE INDEX versions_parent ON versions(object_id, parent_id);
CREATE INDEX versions_manifest ON versions(manifest_id);
ALTER TABLE objects ADD CONSTRAINT objects_head_fk FOREIGN KEY (id, head_version_id)
    REFERENCES versions(object_id, id) DEFERRABLE INITIALLY DEFERRED;

package com.nexusdb.server;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "objects")
class StoredObject {
    @Id UUID id;
    @Column(name = "owner_id", nullable = false) UUID ownerId;
    @Column(nullable = false, length = 64) String name;
    @Column(name = "head_version_id") UUID headVersionId;
    @Column(nullable = false) long generation;
    @Column(name = "created_at", nullable = false) Instant createdAt;

    protected StoredObject() {}
}

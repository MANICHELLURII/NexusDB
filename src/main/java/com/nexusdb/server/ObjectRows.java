package com.nexusdb.server;

import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

interface ObjectRows extends JpaRepository<StoredObject, UUID> {
    Slice<StoredObject> findAllBy(Pageable pageable);
    Slice<StoredObject> findAllByOwnerId(UUID ownerId, Pageable pageable);
    Slice<StoredObject> findAllByNameContaining(String name, Pageable pageable);
    Slice<StoredObject> findAllByOwnerIdAndNameContaining(UUID ownerId, String name, Pageable pageable);
}

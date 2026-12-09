package com.nexusdb.server;

import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

interface ObjectRows extends JpaRepository<StoredObject, UUID> {
    Slice<StoredObject> findAllBy(Pageable pageable);
    Slice<StoredObject> findAllByOwnerId(UUID ownerId, Pageable pageable);
}

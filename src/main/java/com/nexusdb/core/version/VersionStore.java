package com.nexusdb.core.version;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

public interface VersionStore {
    Optional<VersionRecord> head(String objectName) throws IOException;

    VersionRecord load(UUID versionId) throws IOException;

    // The parent is the expected current head, or empty for initial creation.
    void compareAndAppend(VersionRecord version) throws IOException;
}

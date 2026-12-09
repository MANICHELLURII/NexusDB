package com.nexusdb.core.manifest;

import java.io.IOException;
import java.util.UUID;

public interface ManifestStore {
    void save(FileManifest manifest) throws IOException;

    FileManifest load(UUID id) throws IOException;
}

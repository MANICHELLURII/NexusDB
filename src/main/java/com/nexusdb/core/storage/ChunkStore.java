package com.nexusdb.core.storage;

import com.nexusdb.core.manifest.ChunkRef;
import java.io.IOException;
import java.io.InputStream;

public interface ChunkStore {
    ChunkRef put(byte[] data) throws IOException;

    InputStream open(String hash) throws IOException;
}

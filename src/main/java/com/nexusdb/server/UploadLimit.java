package com.nexusdb.server;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.HttpStatus;

final class UploadLimit extends FilterInputStream {
    private long remaining;

    UploadLimit(InputStream source, long limit) {
        super(source);
        remaining = limit;
    }

    @Override
    public int read() throws IOException {
        int value = in.read();
        if (value != -1 && remaining == 0) {
            throw tooLarge();
        }
        if (value != -1) {
            remaining--;
        }
        return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return 0;
        }
        if (remaining == 0) {
            return read(); // Returns EOF or raises 413 without returning an excess byte.
        }
        int count = in.read(bytes, offset, (int) Math.min(length, remaining));
        if (count > 0) {
            remaining -= count;
        }
        return count;
    }

    static ApiFailure tooLarge() {
        return new ApiFailure(HttpStatus.PAYLOAD_TOO_LARGE, "Upload exceeds the configured byte limit");
    }
}

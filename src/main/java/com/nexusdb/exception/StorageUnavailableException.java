package com.nexusdb.exception;

import java.io.IOException;

public final class StorageUnavailableException extends IOException {
    public StorageUnavailableException(String detail) {
        super(detail);
    }

    public StorageUnavailableException(String detail, Throwable cause) {
        super(detail, cause);
    }
}

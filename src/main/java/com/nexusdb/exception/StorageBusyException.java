package com.nexusdb.exception;

public final class StorageBusyException extends StorageUnavailableException {
    public StorageBusyException(String detail) {
        super(detail);
    }
}

package com.nexusdb.exception;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

public final class VersionConflictException extends IOException {
    private final Optional<UUID> expected;
    private final Optional<UUID> actual;

    public VersionConflictException(String objectName, Optional<UUID> expected, Optional<UUID> actual) {
        super("Reference conflict for " + objectName + ": expected " + display(expected) + ", found " + display(actual));
        this.expected = expected;
        this.actual = actual;
    }

    public Optional<UUID> expected() {
        return expected;
    }

    public Optional<UUID> actual() {
        return actual;
    }

    private static String display(Optional<UUID> id) {
        return id.map(UUID::toString).orElse("(no version)");
    }
}

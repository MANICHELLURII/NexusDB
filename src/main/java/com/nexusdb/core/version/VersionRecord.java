package com.nexusdb.core.version;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

public record VersionRecord(UUID id, String objectName, UUID manifestId, Optional<UUID> parentId,
                            Instant createdAt, Optional<String> message) {
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    public static final int MAX_MESSAGE_LENGTH = 4096;

    public VersionRecord {
        Objects.requireNonNull(id);
        requireName(objectName);
        Objects.requireNonNull(manifestId);
        Objects.requireNonNull(parentId);
        Objects.requireNonNull(createdAt);
        requireMessage(message);
        if (parentId.filter(id::equals).isPresent()) {
            throw new IllegalArgumentException("A version cannot be its own parent");
        }
    }

    public static String requireName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Object names require 1–64 lowercase ASCII letters, digits, '_' or '-'"
                    + " and must start with a letter or digit");
        }
        return name;
    }

    public static UUID parseId(String text) {
        UUID id = UUID.fromString(text);
        if (!id.toString().equals(text)) {
            throw new IllegalArgumentException("Expected a canonical lowercase version UUID: " + text);
        }
        return id;
    }

    public static void requireMessage(Optional<String> message) {
        if (message.filter(value -> value.length() > MAX_MESSAGE_LENGTH).isPresent()) {
            throw new IllegalArgumentException("Commit message exceeds " + MAX_MESSAGE_LENGTH + " UTF-16 units");
        }
    }
}

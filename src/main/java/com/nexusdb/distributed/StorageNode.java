package com.nexusdb.distributed;

import java.net.URI;
import java.util.Objects;
import java.util.regex.Pattern;

public record StorageNode(String id, URI address, State state) {
    public enum State { ACTIVE, DRAINING, UNAVAILABLE }

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

    public StorageNode {
        requireId(id);
        Objects.requireNonNull(address);
        Objects.requireNonNull(state);
        if (!("http".equals(address.getScheme()) || "https".equals(address.getScheme()))
                || address.getHost() == null || address.getPort() < 1 || address.getPort() > 65535
                || address.getRawUserInfo() != null || address.getRawQuery() != null
                || address.getRawFragment() != null || !address.getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Storage node address must be an HTTP(S) origin with an explicit port");
        }
    }

    public static String requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid storage node identifier");
        }
        return id;
    }
}

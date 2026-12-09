package com.nexusdb.server;

import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

record Actor(UUID id, boolean admin) {
    static Actor from(Jwt jwt) {
        return new Actor(UUID.fromString(jwt.getSubject()), "ADMIN".equals(jwt.getClaimAsString("role")));
    }
}

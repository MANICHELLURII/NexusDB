package com.nexusdb.server;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    private final Accounts accounts;
    private final JdbcClient jdbc;
    private final BCryptPasswordEncoder passwords;
    private final JwtEncoder tokens;
    private final ServerSettings settings;
    private final String dummyHash;

    AuthController(Accounts accounts, JdbcClient jdbc, BCryptPasswordEncoder passwords,
                   JwtEncoder tokens, ServerSettings settings) {
        this.accounts = accounts;
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.tokens = tokens;
        this.settings = settings;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    record Credentials(@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_-]{2,63}") String username,
                       @NotBlank @Size(min = 12, max = 72) String password) {}
    record Registered(UUID id, String username) {}
    record AccessToken(String accessToken, String tokenType, long expiresIn) {}

    @PostMapping("/register")
    ResponseEntity<Registered> register(@Valid @RequestBody Credentials request) {
        checkPasswordLength(request.password());
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO accounts(id, username, password_hash, role) VALUES (:id, :name, :hash, 'USER')
                ON CONFLICT (username) DO NOTHING
                """).param("id", id).param("name", request.username())
                .param("hash", passwords.encode(request.password())).update();
        if (inserted == 0) {
            throw new ApiFailure(HttpStatus.CONFLICT, "Username is unavailable");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(new Registered(id, request.username()));
    }

    @PostMapping("/login")
    AccessToken login(@Valid @RequestBody Credentials request) {
        checkPasswordLength(request.password());
        Account user = accounts.findByUsername(request.username()).orElse(null);
        boolean matches = passwords.matches(request.password(), user == null ? dummyHash : user.passwordHash);
        if (!matches || user == null) {
            throw new ApiFailure(HttpStatus.UNAUTHORIZED, "Invalid username or password");
        }
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(SecurityConfiguration.ISSUER).subject(user.id.toString())
                .audience(java.util.List.of(SecurityConfiguration.AUDIENCE)).issuedAt(now).expiresAt(now.plus(settings.tokenTtl())).claim("role", user.role).build();
        String token = tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new AccessToken(token, "Bearer", settings.tokenTtl().toSeconds());
    }

    private static void checkPasswordLength(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiFailure(HttpStatus.BAD_REQUEST, "Password exceeds 72 UTF-8 bytes");
        }
    }
}

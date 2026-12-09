package com.nexusdb.server;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

@Entity
@Table(name = "accounts")
class Account {
    @Id UUID id;
    @Column(nullable = false, length = 64) String username;
    @Column(name = "password_hash", nullable = false, length = 60) String passwordHash;
    @Column(nullable = false, length = 8) String role;

    protected Account() {}
}

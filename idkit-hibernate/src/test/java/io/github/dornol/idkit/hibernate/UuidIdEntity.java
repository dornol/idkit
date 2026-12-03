package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

import java.util.UUID;

@Entity
public class UuidIdEntity {
    @Id
    @IdKitGenerated("uuid")
    private UUID id;

    public UUID getId() { return id; }
}

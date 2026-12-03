package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class StringIdEntity {
    @Id
    @IdKitGenerated("ulid")
    @Column(length = 26)
    private String id;

    public String getId() { return id; }
}

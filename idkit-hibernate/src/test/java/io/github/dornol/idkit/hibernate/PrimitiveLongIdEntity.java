package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class PrimitiveLongIdEntity {
    @Id
    @IdKitGenerated
    private long id;

    public long getId() { return id; }
}

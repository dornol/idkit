package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class LongIdEntity {
    @Id
    @IdKitGenerated
    private Long id;
    private String name;

    protected LongIdEntity() {
    }

    public LongIdEntity(String name) {
        this.name = name;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
}

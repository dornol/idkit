package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class NamedOrderEntity {
    @Id
    @IdKitGenerated("orders")
    private Long id;

    public Long getId() { return id; }
}

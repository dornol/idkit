package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class MissingNameEntity {
    @Id
    @IdKitGenerated("nope")
    private Long id;
}

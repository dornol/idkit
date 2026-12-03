package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Access;
import jakarta.persistence.AccessType;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** Annotations on the getter: Hibernate passes a {@link java.lang.reflect.Method} member. */
@Entity
@Access(AccessType.PROPERTY)
public class PropertyAccessEntity {
    private Long id;

    @Id
    @IdKitGenerated
    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
}

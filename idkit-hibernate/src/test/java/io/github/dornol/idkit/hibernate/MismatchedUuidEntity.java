package io.github.dornol.idkit.hibernate;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

import java.util.UUID;

/** UUID identifier on the default generator; a Snowflake default must be rejected at startup. */
@Entity
public class MismatchedUuidEntity {
    @Id
    @IdKitGenerated
    private UUID id;
}

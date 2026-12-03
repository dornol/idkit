package io.github.dornol.sample;

import io.github.dornol.idkit.hibernate.IdKitGenerated;
import io.github.dornol.idkit.jackson.JsonStringId;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** Entity whose id comes from the leased idkit generator and is sent to clients as a string. */
@Entity
public class SampleOrder {
    @Id
    @IdKitGenerated
    @JsonStringId
    private Long id;
    private String item;

    protected SampleOrder() {
    }

    public SampleOrder(String item) {
        this.item = item;
    }

    public Long getId() { return id; }
    public String getItem() { return item; }
}

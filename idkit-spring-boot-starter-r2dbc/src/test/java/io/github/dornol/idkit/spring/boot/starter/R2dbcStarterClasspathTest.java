package io.github.dornol.idkit.spring.boot.starter;

import io.github.dornol.idkit.r2dbc.R2dbcWorkerIdLeaseStore;
import io.github.dornol.idkit.spring.boot.R2dbcIdKitAutoConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class R2dbcStarterClasspathTest {
    @Test
    void starterExportsR2dbcAndAutoConfigurationClasses() {
        assertNotNull(R2dbcWorkerIdLeaseStore.class);
        assertNotNull(R2dbcIdKitAutoConfiguration.class);
    }
}

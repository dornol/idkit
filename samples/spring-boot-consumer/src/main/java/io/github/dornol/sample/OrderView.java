package io.github.dornol.sample;

import io.github.dornol.idkit.jackson.JsonStringId;

/** API view of an order; the id is sent to clients as a string. */
record OrderView(@JsonStringId Long id, String item) {
}

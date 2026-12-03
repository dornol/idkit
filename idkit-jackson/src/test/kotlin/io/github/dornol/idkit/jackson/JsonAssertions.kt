package io.github.dornol.idkit.jackson

import org.junit.jupiter.api.Assertions.assertEquals
import tools.jackson.databind.json.JsonMapper

private val plain = JsonMapper()

/**
 * Compares JSON as trees: property order is ignored (Jackson 3 sorts alphabetically by default),
 * but value types are not — `"1"` (string) and `1` (number) are different nodes.
 */
internal fun assertJson(expected: String, actual: String) {
    assertEquals(plain.readTree(expected), plain.readTree(actual), "expected $expected but was $actual")
}

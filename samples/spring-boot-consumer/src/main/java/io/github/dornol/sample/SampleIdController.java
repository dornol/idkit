package io.github.dornol.sample;

import io.github.dornol.idkit.encoding.EncodedId;
import io.github.dornol.idkit.encoding.LongIdEncoding;
import io.github.dornol.idkit.typeid.TypeIdComponents;
import io.github.dornol.idkit.typeid.TypeIdType;
import io.github.dornol.idkit.validation.ValidTypeId;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints that bind idkit ids from request text, used by the smoke checks. */
@RestController
class SampleIdController {
    /** A typed TypeID: Java callers wrap ids in a record. */
    record UserId(String value) {}

    static final TypeIdType<UserId> USER_IDS = new TypeIdType<>("user", UserId::new);

    @GetMapping("/orders/{id}")
    String order(@PathVariable("id") @EncodedId long id) {
        return Long.toString(id);
    }

    @GetMapping("/invoices")
    String invoice(@RequestParam("id") @EncodedId(LongIdEncoding.CROCKFORD_BASE32) Long id) {
        return Long.toString(id);
    }

    @GetMapping("/users/{id}")
    String user(@PathVariable("id") TypeIdComponents id) {
        return id.getPrefix() + ":" + id.getUuid();
    }

    @GetMapping("/members/{id}")
    String member(@PathVariable("id") @ValidTypeId(prefixes = "user") String id) {
        return USER_IDS.parse(id).value();
    }
}

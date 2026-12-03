package io.github.dornol.idkit.jackson;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Java callers: annotation on a private field of a conventional bean, and Java-style module setup. */
class JavaBeanJsonStringIdTest {

    public static class OrderDto {
        @JsonStringId
        private long id;
        @JsonStringId
        private List<Long> relatedIds;
        private long quantity;

        public long getId() { return id; }
        public void setId(long id) { this.id = id; }
        public List<Long> getRelatedIds() { return relatedIds; }
        public void setRelatedIds(List<Long> relatedIds) { this.relatedIds = relatedIds; }
        public long getQuantity() { return quantity; }
        public void setQuantity(long quantity) { this.quantity = quantity; }
    }

    @Test
    void privateFieldAnnotationAppliesToTheBeanProperty() {
        ObjectMapper mapper = JsonMapper.builder().addModule(new IdKitJacksonModule()).build();
        OrderDto dto = new OrderDto();
        dto.setId(1846082910928265216L);
        dto.setRelatedIds(List.of(1846082910928265217L));
        dto.setQuantity(2);

        String json = mapper.writeValueAsString(dto);
        // Jackson 3 sorts properties alphabetically by default.
        assertEquals("{\"id\":\"1846082910928265216\",\"quantity\":2,\"relatedIds\":[\"1846082910928265217\"]}", json);

        OrderDto back = mapper.readValue(json, OrderDto.class);
        assertEquals(1846082910928265216L, back.getId());
        assertEquals(List.of(1846082910928265217L), back.getRelatedIds());
        assertEquals(2, back.getQuantity());
    }

    @Test
    void allLongsModuleIsAvailableThroughTheJavaConstructor() {
        ObjectMapper mapper = JsonMapper.builder().addModule(new IdKitJacksonModule(true)).build();
        assertEquals("\"5\"", mapper.writeValueAsString(5L));
    }
}

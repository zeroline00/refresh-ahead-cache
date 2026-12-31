package io.github.zeroline00.refreshahead.serializer;

import java.lang.reflect.Type;

import tools.jackson.databind.json.JsonMapper;

/**
 * Elements of the data structures are stored as plain JSON. The type is known from the call or the method
 * signature, so none is written into Redis. Needs Jackson 3 on the classpath.
 */
public class JsonElementSerializer {

    private final JsonMapper mapper;

    public JsonElementSerializer(JsonMapper mapper) {
        this.mapper = mapper;
    }

    public byte[] write(Object value) {
        return mapper.writeValueAsBytes(value);
    }

    @SuppressWarnings("unchecked")
    public <T> T read(Object stored, Type type) {
        return stored == null ? null : (T) mapper.readValue((byte[]) stored, mapper.constructType(type));
    }
}

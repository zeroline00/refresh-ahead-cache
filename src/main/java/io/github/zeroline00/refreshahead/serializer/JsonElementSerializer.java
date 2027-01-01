package io.github.zeroline00.refreshahead.serializer;

import java.lang.reflect.Type;

import tools.jackson.databind.json.JsonMapper;

/**
 * Stores the elements of data structure caches as plain JSON.
 *
 * <p>The type is known from the call or the method signature, so none is written into
 * Redis. Needs Jackson 3 on the classpath; a {@code JsonMapper} bean is used if there is
 * exactly one.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class JsonElementSerializer {

    private final JsonMapper mapper;

    /**
     * Creates the serializer.
     *
     * @param mapper the Jackson mapper to use
     */
    public JsonElementSerializer(JsonMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * Serializes an element.
     *
     * @param value the element
     * @return its JSON bytes
     */
    public byte[] write(Object value) {
        return mapper.writeValueAsBytes(value);
    }

    /**
     * Deserializes an element.
     *
     * @param stored the JSON bytes as read from Redis, or {@code null}
     * @param type the target type
     * @param <T> the target type
     * @return the element, or {@code null} if nothing was stored
     */
    @SuppressWarnings("unchecked")
    public <T> T read(Object stored, Type type) {
        return stored == null ? null : (T) mapper.readValue((byte[]) stored, mapper.constructType(type));
    }
}

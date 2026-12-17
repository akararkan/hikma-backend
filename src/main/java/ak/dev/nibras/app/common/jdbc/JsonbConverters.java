package ak.dev.nibras.app.common.jdbc;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.data.convert.WritingConverter;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Converters between Java value types and PostgreSQL {@code jsonb} columns.
 * Register one pair per type that is stored as a JSON document; the property
 * keeps its real type on the aggregate.
 */
public final class JsonbConverters {

    /** Same defaults Hibernate's JSON format mapper used, so stored documents keep their shape. */
    static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private JsonbConverters() { }

    public static List<Object> forTypes(Class<?>... types) {
        List<Object> converters = new ArrayList<>();
        for (Class<?> type : types) {
            converters.add(new ToJsonb(type));
            converters.add(new FromJsonb(type));
        }
        return converters;
    }

    public static PGobject toJsonb(Object value) {
        try {
            PGobject json = new PGobject();
            json.setType("jsonb");
            json.setValue(MAPPER.writeValueAsString(value));
            return json;
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot write " + value.getClass().getSimpleName() + " as jsonb", e);
        }
    }

    public static <T> T fromJsonb(PGobject json, Class<T> type) {
        if (json == null || json.getValue() == null) return null;
        try {
            return MAPPER.readValue(json.getValue(), type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot read jsonb as " + type.getSimpleName(), e);
        }
    }

    @WritingConverter
    static final class ToJsonb implements GenericConverter {
        private final Class<?> type;

        ToJsonb(Class<?> type) {
            this.type = type;
        }

        @Override
        public Set<ConvertiblePair> getConvertibleTypes() {
            return Set.of(new ConvertiblePair(type, PGobject.class));
        }

        @Override
        public Object convert(Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
            return source == null ? null : toJsonb(source);
        }
    }

    @ReadingConverter
    static final class FromJsonb implements GenericConverter {
        private final Class<?> type;

        FromJsonb(Class<?> type) {
            this.type = type;
        }

        @Override
        public Set<ConvertiblePair> getConvertibleTypes() {
            return Set.of(new ConvertiblePair(PGobject.class, type));
        }

        @Override
        public Object convert(Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
            return fromJsonb((PGobject) source, type);
        }
    }
}

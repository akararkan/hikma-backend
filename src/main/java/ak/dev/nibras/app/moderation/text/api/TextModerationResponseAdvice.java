package ak.dev.nibras.app.moderation.text.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.Map;

/**
 * Adds the v2 fields ({@code held}, {@code decisionId}, {@code messageKey}, {@code limited}, {@code hint}) to the JSON answer of a write that text
 * moderation v2 decided (see {@link TextResponseExtras}). Only a JSON object is touched, only when extras were remembered for this very request,
 * and existing fields are never overwritten; every other answer passes through unchanged.
 */
@RestControllerAdvice
public class TextModerationResponseAdvice implements ResponseBodyAdvice<Object> {

    private final ObjectMapper mapper;

    public TextModerationResponseAdvice(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        // Jackson 2 (MappingJackson2HttpMessageConverter) and Jackson 3 (JacksonJsonHttpMessageConverter) alike; never the XML, Smile or CBOR ones
        String n = converterType.getSimpleName();
        return n.contains("Jackson") && !n.contains("Xml") && !n.contains("Smile") && !n.contains("Cbor") && !n.contains("Yaml");
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType, ServerHttpRequest request, ServerHttpResponse response) {
        Map<String, Object> extras = TextResponseExtras.take();
        if (extras == null || body == null || body instanceof CharSequence || body instanceof byte[]) return body;
        try {
            JsonNode tree = mapper.valueToTree(body);
            if (!(tree instanceof ObjectNode obj)) return body;
            extras.forEach((k, v) -> {
                if (!obj.has(k)) obj.set(k, mapper.valueToTree(v));
            });
            // a plain map, not a tree of this library: whichever Jackson writes the answer can write it
            return mapper.convertValue(obj, new com.fasterxml.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, Object>>() {
            });
        } catch (RuntimeException e) {
            return body;                                                                // never cost the client its answer
        }
    }
}

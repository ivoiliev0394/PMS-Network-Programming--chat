package labnet.protocol;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import labnet.Frame;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.Set;

/**
 * JSON for protocol v2 bodies. Every body is a JSON object with a textual {@code type}. Time values are
 * ISO-8601 strings. Default typing is never enabled, so the input cannot choose which Java class is created.
 */
public final class JsonCodec {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Prevents construction of this shared JSON codec. */
    private JsonCodec() {}

    /** A new object with its {@code type} field set. */
    public static ObjectNode object(String type) {
        return MAPPER.createObjectNode().put("type", type);
    }

    /** Converts value to a JSON tree with the shared mapper. */
    public static JsonNode tree(Object value) {
        return MAPPER.valueToTree(value);
    }

    /** Serializes value as JSON bytes for transmission. */
    public static byte[] encode(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException impossible) {   // only our own records and trees are encoded
            throw new UncheckedIOException(impossible);
        }
    }

    /** Strict UTF-8, one JSON object, a textual {@code type}; anything else is an IOException. */
    public static JsonNode parse(byte[] body) throws IOException {
        JsonNode node = MAPPER.readTree(Frame.text(body));
        if (node == null || !node.isObject() || !node.path("type").isTextual())
            throw new IOException("Expected a JSON object with a type");
        return node;
    }

    /** Maps node to an instance of the requested Java type. */
    public static <T> T read(JsonNode node, Class<T> type) throws IOException {
        return MAPPER.treeToValue(node, type);
    }

    /** Lab 1: a request is validated completely, so unknown fields are refused instead of ignored. */
    public static boolean onlyFields(JsonNode node, Set<String> allowed) {
        for (Iterator<String> names = node.fieldNames(); names.hasNext(); )
            if (!allowed.contains(names.next())) return false;
        return true;
    }
}

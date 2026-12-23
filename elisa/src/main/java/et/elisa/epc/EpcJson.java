package et.elisa.epc;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;

/**
 * JSON reading/writing for the EPC console. Objects become maps, arrays lists,
 * integral numbers longs (Jackson defaults), so the renderer can walk an
 * arbitrary API answer without a hand-written parser.
 */
public final class EpcJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private EpcJson() {
    }

    /** Parse any JSON value; {@code null} when the text is not valid JSON. */
    public static Object parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** Parse a JSON object; empty map when the text is not a JSON object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /** Pretty form used by the console for nested configuration values. */
    public static String pretty(Object value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    /** List of maps under a field, for API answers shaped {@code {items:[...]}}. */
    public static List<Map<String, Object>> objects(Object listValue) {
        if (!(listValue instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Map.class::isInstance)
                .map(x -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) x;
                    return m;
                })
                .toList();
    }
}

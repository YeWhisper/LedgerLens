package cn.ledgerlens.intelligence;

import cn.ledgerlens.intelligence.context.MemoryStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 读取助手内置技能和配置，处理工具参数的序列化及幂等键计算。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class Data {
    public static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private Data() {
    }

    public static JsonNode yaml(String file) {
        try (var in = new ClassPathResource("intelligence/" + file).getInputStream()) {
            return new YAMLMapper().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read bundled asset " + file, e);
        }
    }

    public static String document(String name) {
        if (!name.matches("[a-z][a-z0-9-]{0,63}")) {
            throw bad("INVALID_SKILL_RESOURCE");
        }
        try (var in = new ClassPathResource("intelligence/" + name + "/SKILL.md").getInputStream()) {
            return new String(in.readNBytes(16000), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SKILL_RESOURCE_MISSING", e);
        }
    }

    public static List<String> strings(JsonNode x) {
        if (!x.isArray()) {
            return List.of();
        }
        var list = new ArrayList<String>();
        for (var v : x) {
            if (v.isTextual() && !v.asText().isBlank()) {
                list.add(v.asText());
            }
        }
        return List.copyOf(list);
    }

    public static Map<String, JsonNode> fields(JsonNode n) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        n.properties().forEach(e -> map.put(e.getKey(), e.getValue()));
        return map;
    }

    public static String cut(String value, int len) {
        return value.length() <= len ? value : value.substring(0, len);
    }

    public static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // 从 JSON 对象得到稳定顺序，避免同一组嵌套参数仅因字段顺序变化而触发第二次业务调用。
    public static String operationKey(UUID turn, String name, JsonNode skill, JsonNode tool, Map<String, Object> args) {
        var values = JSON.convertValue(Arrays.asList(turn, name, skill, tool, args), Object.class);
        try {
            return MemoryStore.digest(
                JSON.writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(values));
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid tool arguments", e);
        }
    }

    public static JsonNode parse(String s) {
        try {
            return JSON.readTree(s);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_JSON", e);
        }
    }

    public static ResponseStatusException bad(String code) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, code);
    }

    public static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "SKILL_PERMISSION_DENIED");
    }

    public static ResponseStatusException unavailable(String reason) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason);
    }
}

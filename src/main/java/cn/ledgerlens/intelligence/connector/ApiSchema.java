package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.intelligence.Data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Locale;

/**
 * 将运营配置中的 OpenAPI 操作解析为工具可调用的路径和参数。
 * OpenAPI operationId 在配置时确定。servers 及安全头由部署侧可信连接指定。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class ApiSchema {
    private ApiSchema() {
    }

    public static JsonNode resolve(JsonNode def) {
        if (!def.has("openapiDocument")) {
            return def;
        }
        JsonNode paths = def.path("openapiDocument").path("paths");
        for (var e : Data.fields(paths).entrySet()) {
            for (String verb : List.of("get", "post")) {
                JsonNode op = e.getValue().path(verb);
                if (!op.isObject() || !def.path("operation").asText().equals(op.path("operationId").asText())) {
                    continue;
                }
                if (e.getKey().contains("{")) {
                    throw Data.bad("FIXED_API_PATH_REQUIRED");
                }
                ObjectNode bound = def.deepCopy();
                bound.put("path", e.getKey());
                bound.put("method", verb.toUpperCase(Locale.ROOT));
                if (verb.equals("get")) {
                    var schema = Data.JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
                    var properties = schema.putObject("properties");
                    var required = schema.putArray("required");
                    for (var source : List.of(e.getValue().path("parameters"), op.path("parameters"))) {
                        for (var p : source) {
                            if (!"query".equals(p.path("in").asText())) {
                                throw Data.bad("ONLY_QUERY_PARAMETERS_SUPPORTED");
                            }
                            properties.set(p.path("name").asText(), p.path("schema"));
                            if (p.path("required").asBoolean()) {
                                required.add(p.path("name").asText());
                            }
                        }
                    }
                    bound.set("inputSchema", schema);
                } else {
                    var schema = op.at("/requestBody/content/application~1json/schema");
                    if (!schema.isObject()) {
                        throw Data.bad("JSON_BODY_SCHEMA_REQUIRED");
                    }
                    if (schema.has("$ref")) {
                        String ref = schema.get("$ref").asText();
                        if (!ref.startsWith("#/components/schemas/")) {
                            throw Data.bad("LOCAL_BODY_SCHEMA_REQUIRED");
                        }
                        schema = def.path("openapiDocument").at(ref.substring(1));
                        if (!schema.isObject()) {
                            throw Data.bad("OPENAPI_SCHEMA_MISSING");
                        }
                    }
                    bound.set("inputSchema", schema);
                }
                return bound;
            }
        }
        throw Data.bad("OPENAPI_OPERATION_MISSING");
    }
}

package cn.ledgerlens.gateway.execution;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import reactor.core.publisher.Mono;

/**
 * 前端只能声明渲染控件。模型生成的数据经过大小、类型及候选项校验，浏览器不执行模型脚本。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
final class RenderTool implements AgentTool {
    private final PlatformInput.Widget widget;
    private final Consumer<Map<String, ?>> emit;

    RenderTool(PlatformInput.Widget widget, Consumer<Map<String, ?>> emit) {
        this.widget = widget;
        this.emit = emit;
    }

    public String getName() {
        return "widget_" + widget.id();
    }

    public String getDescription() {
        return "更新用户已声明的" + widget.kind() + "控件 " + widget.label() + "。每行包含标签和数值。";
    }

    public Map<String, Object> getParameters() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("caption", Map.of("type", "string", "maxLength", 200));
        if (!widget.choices().isEmpty()) {
            fields.put("selected", Map.of("type", "string", "enum", widget.choices()));
        }
        fields.put("rows", Map.of("type", "array", "maxItems", 80, "items", Map.of("type", "object", "properties",
            Map.of("label", Map.of("type", "string"), "value", Map.of("type", "number")), "required",
            List.of("label", "value"), "additionalProperties", false)));
        return Map.of("type", "object", "properties", fields, "additionalProperties", false);
    }

    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromSupplier(() -> {
            var in = param.getInput();
            if (in == null || !Set.of("caption", "rows", "selected").containsAll(in.keySet())) {
                return ToolResultBlock.error("控件字段无效");
            }
            Object rawCaption = in.getOrDefault("caption", widget.label());
            if (!(rawCaption instanceof String caption) || caption.length() > 200) {
                return ToolResultBlock.error("标题需为不超过 200 字的文本");
            }
            var value = new LinkedHashMap<String, Object>();
            value.put("id", widget.id());
            value.put("kind", widget.kind());
            value.put("caption", caption);
            value.put("choices", widget.choices());
            if (in.containsKey("selected")) {
                if (!widget.choices().contains(in.get("selected"))) {
                    return ToolResultBlock.error("选择项不存在");
                }
                value.put("selected", in.get("selected"));
            }
            Object rows = in.getOrDefault("rows", List.of());
            if (!(rows instanceof List<?> data) || data.size() > 80) {
                return ToolResultBlock.error("行数无效");
            }
            for (Object o : data) {
                if (!(o instanceof Map<?, ?> row) || row.size() != 2 || !(row.get(
                    "label") instanceof String label) || label.length() > 80 || !(row.get(
                    "value") instanceof Number n) || !Double.isFinite(n.doubleValue())) {
                    return ToolResultBlock.error("数据行无效");
                }
            }
            value.put("rows", rows);
            emit.accept(value);
            return ToolResultBlock.text("控件已更新：" + widget.id());
        });
    }
}

package cn.ledgerlens.ops.preview;

import cn.ledgerlens.flow.FlowEngine;
import cn.ledgerlens.ops.AssetProbe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.stereotype.Component;

import static cn.ledgerlens.flow.FlowTypes.*;

/**
 * 使用预演执行器运行工作流草稿，核对编排结果后再发布。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
class WorkflowProbe implements AssetProbe {
    private final ObjectMapper mapper;
    private final FlowEngine engine;

    WorkflowProbe(ObjectMapper m, FlowEngine e) {
        mapper = m;
        engine = e;
    }

    public String type() {
        return "WORKFLOW";
    }

    public JsonNode preview(String tenant, String subject, String key, JsonNode draft, JsonNode input) {
        Plan plan = mapper.convertValue(draft, Plan.class);
        var context = new Context(UUID.randomUUID(), tenant, subject, input.path("question").asText("预览工作流"));
        List<Map<String, Object>> trace = Collections.synchronizedList(new ArrayList<>());
        var result = engine.preview(plan, call -> {
            trace.add(Map.of("step", call.step(), "agent", call.node().agent(), "inputs", call.upstream().keySet()));
            String next = call.candidates().isEmpty() ? null : input.path("select").asText(call.candidates().get(0));
            return new Reply("试跑节点 " + call.node().id(), next, false);
        }, context);
        return mapper.valueToTree(Map.of("mode", "isolated-node-fixture", "steps", trace, "result", result));
    }
}

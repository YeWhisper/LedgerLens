package cn.ledgerlens.research.execution.strategy;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;

/**
 * 标准复核包的本地分派策略。固定声明两项检查，由 HarnessAgent 按顺序执行真实的快照工具。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
final class ReviewPacketModel implements Model {
    @Override
    public String getModelName() {
        return "review-packet";
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        List<ContentBlock> checks = List.of(toolCall("portfolio_overview"), toolCall("concentration_check"));
        ChatResponse dispatch = ChatResponse.builder().id(UUID.randomUUID().toString()).content(checks).build();
        return Flux.just(dispatch);
    }

    private static ToolUseBlock toolCall(String name) {
        return ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(name).input(Map.of()).build();
    }
}

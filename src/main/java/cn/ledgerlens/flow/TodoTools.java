package cn.ledgerlens.flow;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.List;
import java.util.UUID;

import static cn.ledgerlens.flow.FlowTypes.Call;

/**
 * 为智能体提供创建、推进和查询当前流程待办的工具。
 * 工具拥有当前租约与调用者身份。模型只能填写标题或步骤编号。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class TodoTools {
    private final FlowStore store;
    private final Call call;
    private final UUID token;

    TodoTools(FlowStore s, Call c, UUID t) {
        store = s;
        call = c;
        token = t;
    }

    @Tool(name = "plan_todo_steps", description = "依序保存拟定的顶层任务；自动激活第一项")
    public String plan(@ToolParam(name = "titles", description = "按先后顺序排列的任务标题") List<String> titles) {
        return change("init", 0, titles);
    }

    @Tool(name = "append_todo_step", description = "追加顶层任务")
    public String append(@ToolParam(name = "title", description = "新增任务标题") String title) {
        return change("append", 0, List.of(title));
    }

    @Tool(name = "list_todo_steps", description = "查看全部持久化步骤和状态")
    public String list() {
        return store.write(store.todos(call.context().runId()));
    }

    @Tool(name = "current_todo_step", description = "读取当前需要处理的步骤")
    public String current() {
        return store.write(
            store.todos(call.context().runId()).stream().filter(x -> "IN_PROGRESS".equals(x.get("status"))).toList());
    }

    @Tool(name = "finish_todo_step", description = "确认当前步骤已完成并激活下一项")
    public String finish(@ToolParam(name = "ordinal", description = "当前序号，从1开始") int ordinal) {
        return change("finish", ordinal, List.of());
    }

    @Tool(name = "skip_todo_step", description = "将无需执行的当前步骤标记跳过")
    public String skip(@ToolParam(name = "ordinal", description = "当前序号") int ordinal) {
        return change("skip", ordinal, List.of());
    }

    @Tool(name = "fail_todo_step", description = "记录当前步骤执行失败并激活下一项")
    public String fail(@ToolParam(name = "ordinal", description = "当前序号") int ordinal) {
        return change("fail", ordinal, List.of());
    }

    private String change(String action, int n, List<String> titles) {
        return store.write(store.changeTodo(call.context(), token, call.step(), call.node().id(), action, n, titles));
    }
}

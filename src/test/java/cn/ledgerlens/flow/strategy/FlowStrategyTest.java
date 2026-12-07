package cn.ledgerlens.flow.strategy;

import cn.ledgerlens.flow.FlowEngine;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;

import static cn.ledgerlens.flow.FlowTypes.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 在内存中执行样例工作流，核对节点顺序、分支选择和策略输出。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class FlowStrategyTest {
    final FlowEngine engine=new FlowEngine(null,List.of(),List.of());
    final Context context=new Context(UUID.randomUUID(),"demo","researcher","检查组合");
    @AfterEach void stop(){engine.close();}
    Node n(String name,String... deps) {return new Node(name,name,"分析"+name,List.of(deps));}
    Result run(Strategy s,int rounds,Invoker invoker,Node... nodes) {
        return engine.preview(new Plan(s,List.of(nodes),rounds),invoker,context);
    }
    Reply ok(String s){return new Reply(s,null,false);}

    @Test void singleAndSequentialUseTheSameInvokerButAccumulateOrderedEvidence(){
        assertThat(run(Strategy.ONE_AGENT,1,c->ok("单独复核"),n("only")).text()).isEqualTo("单独复核");
        var chain=run(Strategy.SEQUENTIAL,1,c->ok(c.upstream().getOrDefault("data","")+"-"+c.node().id()),n("data"),n("risk"));
        assertThat(chain.outputs()).containsEntry("data","-data").containsEntry("risk","-data-risk");
    }

    @Test void parallelStartsBothAgentsBeforeEitherCompletes(){
        var barrier=new CyclicBarrier(2);
        var result=run(Strategy.PARALLEL,1,c->{
            assertThat(c.upstream()).isEmpty();
            try {barrier.await(3,TimeUnit.SECONDS);}catch(Exception e){throw new AssertionError(e);}
            return ok(c.node().id());
        },n("first"),n("second"));
        assertThat(result.text()).isEqualTo("first\nsecond");
    }

    @Test void onlyLoopTailControlsTermination(){
        List<String> calls=new ArrayList<>();
        run(Strategy.LOOP,5,c->{calls.add(c.step());return new Reply("round "+c.round(),null,c.node().id().equals("draft")||c.round()==2);},
                n("draft"),n("validate"));
        assertThat(calls).containsExactly("loop-1-draft","loop-1-validate","loop-2-draft","loop-2-validate");
    }

    @Test void messageHubBroadcastsEarlierRoundsAndDebateHidesSameRoundArguments(){
        run(Strategy.MSG_HUB,2,c->{
            if(c.round()==2) assertThat(c.upstream()).containsKeys("message.1.credit","message.1.market");
            return ok(c.step());
        },n("credit"),n("market"));
        var result=run(Strategy.DEBATE,2,c->{
            if(c.node().id().equals("judge")) assertThat(c.upstream()).containsKeys("argument.1.bull","argument.2.bear");
            else if(c.round()==1) assertThat(c.upstream()).isEmpty();
            else assertThat(c.upstream()).containsKeys("argument.1.bull","argument.1.bear").doesNotContainKey("argument.2.bear");
            return ok(c.node().id());
        },n("bull"),n("bear"),n("judge"));
        assertThat(result.text()).isEqualTo("judge");
    }

    @Test void graphEvaluatesOnlyDeclaredEdgesAndRejectsCycles(){
        var plan=run(Strategy.GRAPH,1,c->{
            if(c.node().id().equals("report")) assertThat(c.upstream()).containsOnlyKeys("risk");
            return ok(c.node().id());
        },n("report","risk"),n("risk","source"),n("independent"),n("source"));
        assertThat(plan.outputs()).containsKeys("report","risk","independent","source");
        assertThatThrownBy(()->new Plan(Strategy.GRAPH,List.of(n("a","b"),n("b","a")),1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new Plan(Strategy.GRAPH,List.of(n("a","unknown")),1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void routingChoosesOneWorkerAndSupervisorCanStopFromEvidence(){
        var route=run(Strategy.ROUTING,1,c->!c.candidates().isEmpty()?new Reply("派给风险","risk",false):ok(c.node().id()),
                n("router"),n("overview"),n("risk"));
        assertThat(route.outputs()).containsOnlyKeys("router","risk");
        var supervisor=run(Strategy.SUPERVISOR,4,c->{
            if(c.candidates().isEmpty())return ok("已核对");
            if(c.upstream().containsKey("risk"))return new Reply("已完成",null,true);
            return new Reply("请核对","risk",false);
        },n("manager"),n("risk"));
        assertThat(supervisor.text()).isEqualTo("已完成");
        assertThatThrownBy(()->run(Strategy.ROUTING,1,c->new Reply("bad","not_authorized",false),n("m"),n("x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void sdkDecisionToolOnlyAcceptsAllowedDestinations(){
        var plan=new Plan(Strategy.ROUTING,List.of(n("router"),n("risk")),1);
        var call=new Call(context,plan.nodes().get(0),"decision-1",1,Map.of(),List.of("risk"),"");
        var tool=FlowDecisionTool.forCall(plan,call).orElseThrow();
        tool.recordDecision(Map.of("text","x","done",false,"next","wrong"));
        assertThatThrownBy(()->tool.reply("模型直接写的 next=risk")).hasMessage("FLOW_DECISION_REQUIRED");
        tool.recordDecision(Map.of("text","按集中度检查","done",false,"next","risk"));
        assertThat(tool.reply("")).isEqualTo(new Reply("按集中度检查","risk",false));
    }
}

package cn.ledgerlens.intelligence;

import cn.ledgerlens.bootstrap.LedgerPersistence;
import cn.ledgerlens.flow.FlowTypes;
import cn.ledgerlens.flow.strategy.FlowDecisionTool;
import cn.ledgerlens.intelligence.approval.HITLStore;
import cn.ledgerlens.intelligence.context.MemoryMapper;
import cn.ledgerlens.state.AgentStateMapper;
import cn.ledgerlens.intelligence.connector.EnterpriseTools;
import cn.ledgerlens.intelligence.connector.TrustedConnections;
import cn.ledgerlens.intelligence.context.KnowledgeSearch;
import cn.ledgerlens.intelligence.context.MemoryStore;
import cn.ledgerlens.intelligence.skill.EntitySummary;
import cn.ledgerlens.intelligence.skill.SkillCatalog;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.state.JdbcStateStoreFactory;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.*;
import java.sql.DriverManager;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static cn.ledgerlens.intelligence.IntelligenceService.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 使用隔离的数据库验证助手对话、记忆、技能授权和证据重放。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class IntelligenceIT {
    static final String SCHEMA="intel_it_"+UUID.randomUUID().toString().replace("-","");
    static final Caller ANALYST=new Caller("bank","analyst",Set.of("research"),"tests");
    static MemoryStore memory;static IntelligenceService service;
    static AssetRegistry registry;
    @BeforeAll static void init() throws Exception {
        String url=env("URL");
        var ds=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+SCHEMA,env("USER"),env("PASSWORD"));
        Flyway.configure().dataSource(ds).schemas(SCHEMA).load().migrate();
        var session=new SqlSessionTemplate(LedgerPersistence.ledgerSqlSessionFactory(ds));
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var settings=new MockEnvironment();settings.setActiveProfiles("demo");
        var models=new IntelligenceModels(mock(Model.class),settings);
        var http=new TrustedConnections(settings);
        memory=new MemoryStore(session.getMapper(MemoryMapper.class),tx,models,http,settings,new StaticListableBeanFactory().getBeanProvider(StringRedisTemplate.class));
        registry=mock(AssetRegistry.class);
        service=new IntelligenceService(registry,memory,new SkillCatalog(registry,new KnowledgeSearch(http,mock(cn.ledgerlens.observability.BizLogger.class)),new EnterpriseTools(http),List.of(new EntitySummary()),mock(HITLStore.class)),models,
                List.of(),new cn.ledgerlens.state.JdbcStateStoreFactory(session.getMapper(AgentStateMapper.class),Data.JSON),mock(cn.ledgerlens.observability.BizLogger.class));
    }
    static String env(String name){return Objects.requireNonNull(System.getenv("IT_DB_"+name),"IT_DB_"+name);}
    @AfterAll static void cleanup() throws Exception{
        try(var c=DriverManager.getConnection(env("URL"),env("USER"),env("PASSWORD"));var s=c.createStatement()){
            s.execute("DROP SCHEMA IF EXISTS "+SCHEMA+" CASCADE");
        }
    }

    @Test void localProductCanUseDeepSeekForResearchAndAssistant() {
        var env = new MockEnvironment().withProperty("DEEPSEEK_API_KEY", "fixture-key");
        env.setActiveProfiles("demo", "deepseek");
        try (var spring = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            spring.setEnvironment(env);
            spring.register(cn.ledgerlens.bootstrap.ModelConfig.class, IntelligenceModels.class);
            spring.refresh();
            var researchModel = spring.getBean(Model.class);
            var assistant = spring.getBean(IntelligenceModels.class);
            assertThat(researchModel.getModelName()).isEqualTo("deepseek-flash");
            assertThat(assistant.offline()).isFalse();
            assertThat(assistant.choose(Data.JSON.createObjectNode(), List.of())).isSameAs(researchModel);
            var published = Data.JSON.createObjectNode().put("modelName", "deepseek-v4-pro");
            assertThat(assistant.choose(published, List.of()).getModelName()).isEqualTo("deepseek-v4-pro");
        }
    }

    @Test void routeThenRecallAndUseOnlyOwnersMemory(){
        var session=UUID.randomUUID();var turn=UUID.randomUUID();
        var events=new ArrayList<Signal>();
        var r=service.converse(ANALYST,session,turn,"assistant","我是稳健型，茅台的股票代码",null,List.of(),events::add);
        assertThat(r.entities()).containsEntry("stock","600519");assertThat(r.route()).isEqualTo("RULE_TREE");
        assertThat(r.skills()).containsExactly("entity_summary");assertThat(r.evidence()).extracting(Evidence::source).contains("java:entity_summary");
        assertThat(events).extracting(Signal::type).contains("TOOL_CALL_START","TOOL_CALL_END","TOOL_CALL_RESULT");
        assertThat(service.converse(ANALYST,session,turn,"assistant","我是稳健型，茅台的股票代码",null)).isEqualTo(r);
        assertThatThrownBy(()->service.converse(ANALYST,session,turn,"assistant","不同查询",null)).hasMessageContaining("TURN_ID_CONFLICT");
        for(int i=0;i<10;i++)memory.enrichNext();
        assertThat(memory.load(ANALYST,UUID.randomUUID(),"股票代码").profile()).containsEntry("risk","稳健型");
        assertThat(memory.load(ANALYST,UUID.randomUUID(),"股票代码").recall()).isNotEmpty();
        var foreign=new Caller("other-bank","analyst",Set.of("research"),"tests");
        assertThat(memory.load(foreign,session,"股票代码").profile()).isEmpty();
        var next=service.converse(ANALYST,session,UUID.randomUUID(),"assistant","它的集中渡规则",null);
        assertThat(next.rewritten()).contains("茅台","集中度");
        assertThat(next.evidence()).extracting(Evidence::source).contains("DEMO-POLICY-1§2");
    }

    @Test void yamlAndMarkdownAndVersionedIntentMapping() {
        var session=UUID.randomUUID();
        var tree=Data.parse("{\"nodes\":[{\"id\":\"check\",\"terms\":[\"准备材料\"],\"skills\":[\"review_guide\",\"report_checklist\"]}]}");
        var out=service.converse(ANALYST,session,UUID.randomUUID(),"assistant","准备材料",tree);
        assertThat(out.skills()).containsExactlyInAnyOrder("review_guide","report_checklist");
        assertThat(out.evidence()).extracting(Evidence::text).anyMatch(s->s.contains("估值日")).anyMatch(s->s.contains("复核指南"));
        when(registry.active("bank","AGENT","restricted","analyst")).thenReturn(Optional.of(Data.parse(
                "{\"permission\":\"REJECT\",\"skills\":[\"report_checklist\"]}")));
        var denied=new Caller("bank","analyst",Set.of(),"test");
        assertThatThrownBy(()->service.converse(denied,session,UUID.randomUUID(),"restricted","披露清单",null)).hasMessageContaining("SKILL_PERMISSION_DENIED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryCanCorrectMissingOrInvalidDecisionBeforeReplay(boolean invalidDestination) {
        var session = UUID.randomUUID();
        var turn = UUID.randomUUID();
        var router = new FlowTypes.Node("router", "assistant", "决定委派目标", List.of());
        var risk = new FlowTypes.Node("risk", "assistant", "核对集中度", List.of());
        var plan = new FlowTypes.Plan(FlowTypes.Strategy.ROUTING, List.of(router, risk), 1);
        var context = new FlowTypes.Context(UUID.randomUUID(), ANALYST.tenant(), ANALYST.user(), "请选择下一节点");
        var call = new FlowTypes.Call(context, router, "decision-1", 1, Map.of(), List.of(risk.id()), "");
        var model = mock(Model.class);
        when(model.getModelName()).thenReturn("router");
        var text = ChatResponse.builder().id("answer")
            .content(List.of(TextBlock.builder().text("交给风险组").build())).build();
        var args = Map.<String, Object>of("text", "交给风险组", "next", "unknown", "done", false);
        var invalid = ToolUseBlock.builder().id("choice").name("flow_decision")
            .input(args).content(Data.json(args)).build();
        var first = invalidDestination ? ChatResponse.builder().id("invalid").content(List.of(invalid)).build() : text;
        when(model.stream(any(), any(), any())).thenReturn(Flux.just(first)).thenReturn(Flux.just(text));
        var stores = mock(JdbcStateStoreFactory.class);
        when(stores.forTenant(ANALYST.tenant())).thenReturn(new InMemoryAgentStateStore());
        var initial = new IntelligenceService(registry, memory, mock(SkillCatalog.class),
            new IntelligenceModels(model, new MockEnvironment()), List.of(), stores, mock(BizLogger.class));

        // 各次尝试使用独立的智能体状态，但共享数据库里的同一业务回合。
        var decision = FlowDecisionTool.forCall(plan, call).orElseThrow();
        assertThatThrownBy(() -> initial.converse(ANALYST, session, turn, router.agent(), context.question(),
            null, List.of(decision), event -> { })).hasMessage("FLOW_DECISION_REQUIRED");
        assertThat(memory.load(ANALYST, session, context.question()).recent()).isEmpty();

        var retry = FlowDecisionTool.forCall(plan, call).orElseThrow();
        var answer = service.converse(ANALYST, session, turn, router.agent(), context.question(), null,
            List.of(retry), event -> { });
        assertThat(retry.reply(null).next()).isEqualTo(risk.id());
        var replay = FlowDecisionTool.forCall(plan, call).orElseThrow();
        var saved = service.converse(ANALYST, session, turn, router.agent(), context.question(), null,
            List.of(replay), event -> fail("回放不应再次调用模型"));
        assertThat(saved).isEqualTo(answer);
        String evidence = saved.evidence().stream().filter(e -> "runtime:flow_decision".equals(e.source()))
            .map(Evidence::text).findFirst().orElseThrow();
        assertThat(replay.reply(evidence)).isEqualTo(retry.reply(null));
    }

    @Test void routingChoiceWidgetSnapshotAndRecordedEvidenceReplay(){
        var session=UUID.randomUUID();
        AgentTool decision=tool("flow_decision",Map.of("text",Map.of("type","string"),"done",Map.of("type","boolean"),
                "next",Map.of("type","string","enum",List.of("agent_b"))));
        UUID turn=UUID.randomUUID();
        var choice=service.converse(ANALYST,session,turn,"assistant","请选择下一个 Agent",null,List.of(decision),sig->{});
        var json=choice.evidence().stream().filter(e->e.skill().equals("flow_decision")).findFirst().orElseThrow();
        assertThat(Data.parse(json.text()).path("next").asText()).isEqualTo("agent_b");
        assertThat(service.converse(ANALYST,session,turn,"assistant","请选择下一个 Agent",null,List.of(decision),s->{}).evidence()).contains(json);
        var widget=tool("widget_chart",Map.of("rows",Map.of("type","array")));
        var limits=tool("snapshot_limits",Map.of());
        var chart=service.converse(ANALYST,session,UUID.randomUUID(),"assistant","展示集中度图表",null,List.of(widget,limits),s->{});
        assertThat(chart.evidence()).extracting(Evidence::skill).contains("widget_chart","snapshot_limits");
    }
    static AgentTool tool(String name,Map<String,Object> properties){
        return new AgentTool(){
            public String getName(){return name;}
            public String getDescription(){return "测试会话的 "+name;}
            public Map<String,Object> getParameters(){return Map.of("type","object","properties",properties);}
            public boolean isReturnDirect(){return true;}
            public Mono<ToolResultBlock> callAsync(ToolCallParam p){return Mono.just(ToolResultBlock.text(Data.json(p.getInput())));}
        };
    }
}

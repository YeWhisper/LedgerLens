package cn.ledgerlens.flow;

import static cn.ledgerlens.flow.FlowTypes.*;
import static org.assertj.core.api.Assertions.*;
import cn.ledgerlens.bootstrap.LedgerPersistence;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mybatis.spring.SqlSessionTemplate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 覆盖流程中断、暂停、租约接管和子流程重放时的数据库状态。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class FlowRecoveryIT {
    static final String SCHEMA="flow_it_"+UUID.randomUUID().toString().replace("-","");
    static JdbcTemplate admin;
    static JdbcTemplate db;
    static FlowMapper mapper;
    FlowStore store;
    FlowEngine engine;
    final Context ctx=new Context(UUID.randomUUID(),"tenant-a","analyst","核对风险");
    final List<Signal> signals=Collections.synchronizedList(new ArrayList<>());
    @BeforeAll static void prepare() throws Exception {
        String url=Objects.requireNonNull(System.getenv("IT_DB_URL"),"设置 IT_DB_URL");
        String user=Objects.requireNonNull(System.getenv("IT_DB_USER"),"设置 IT_DB_USER");
        String password=Objects.requireNonNull(System.getenv("IT_DB_PASSWORD"),"设置 IT_DB_PASSWORD");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        var ds=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+SCHEMA,user,password);
        Flyway.configure().dataSource(ds).schemas(SCHEMA).load().migrate();
        db=new JdbcTemplate(ds);
        mapper=new SqlSessionTemplate(LedgerPersistence.ledgerSqlSessionFactory(ds)).getMapper(FlowMapper.class);
    }
    @AfterAll static void clean(){if(admin!=null) admin.execute("DROP SCHEMA IF EXISTS "+SCHEMA+" CASCADE");}
    @BeforeEach void setup(){
        var tx=new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        store=new FlowStore(mapper,new ObjectMapper(),tx,event->{if(event instanceof Signal s)signals.add(s);});
        engine=new FlowEngine(store,List.of(),List.of());
    }
    @AfterEach void close(){engine.close();}
    Node node(String id){return new Node(id,id,"校验"+id,List.of());}
    Plan seq(){return new Plan(Strategy.SEQUENTIAL,List.of(node("read"),node("report")),1);}
    Reply ok(String s){return new Reply(s,null,false);}

    @Test void retrySkipsCompletedNodesAndKeepsPinnedPlan(){
        var calls=new ArrayList<String>();
        assertThatThrownBy(()->engine.execute(ctx,seq(),c->{
            calls.add(c.node().id()); if(c.node().id().equals("report"))throw new IllegalStateException("CONNECTION_RESET");
            return ok("来自估值源的证据");
        })).hasMessage("CONNECTION_RESET");
        assertThat(store.view(ctx.runId(),ctx.tenant(),ctx.user()).get("status")).isEqualTo("RETRYABLE");
        // 模拟另一个进程传入已经更新的配置。持久化的原计划与成功子调用仍然有效。
        var other=new Plan(Strategy.ONE_AGENT,List.of(node("changed")),1);
        var result=engine.execute(ctx,other,c->{
            calls.add(c.node().id());
            assertThat(c.upstream()).containsEntry("read","来自估值源的证据");
            return ok("复核完成");
        });
        assertThat(result.text()).isEqualTo("复核完成");
        assertThat(calls).containsExactly("read","report","report");
        assertThat(engine.execute(ctx,seq(),c->{throw new AssertionError("must use final result");})).isEqualTo(result);
        assertThatThrownBy(()->store.view(ctx.runId(),"tenant-b",ctx.user())).isInstanceOf(ResponseStatusException.class);
        assertThat(signals).extracting(Signal::phase).contains("FAILED","CHECKPOINT_FINISHED","RUN_FINISHED");
    }

    @Test
    void failedParentRenewalRollsBackFlowHeartbeat() {
        var bound = new Context(ctx.runId(), ctx.tenant(), ctx.user(), ctx.question(), renew -> !renew);
        var lease = store.acquire(bound, seq());
        db.update("UPDATE flow_instance SET lease_until = clock_timestamp() + interval '20 seconds' WHERE id = ?",
            bound.runId());
        String deadline = "SELECT lease_until FROM flow_instance WHERE id = ?";
        var before = db.queryForObject(deadline, java.sql.Timestamp.class, bound.runId());

        assertThat(store.heartbeat(bound, lease.token())).isFalse();
        assertThat(db.queryForObject(deadline, java.sql.Timestamp.class, bound.runId())).isEqualTo(before);
    }

    @Test void expiredLeaseFencesReturningWorker(){
        Plan plan=seq();
        var old=store.acquire(ctx,plan);
        store.startStep(ctx,old.token(),"read",1,List.of(node("read")));
        store.beginNode(ctx,old.token(),"read",node("read"));
        assertThatThrownBy(()->store.acquire(ctx,plan)).isInstanceOf(ResponseStatusException.class);
        db.update("UPDATE flow_instance SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?",ctx.runId());
        var fresh=store.acquire(ctx,plan);
        assertThat(store.heartbeat(ctx,old.token())).isFalse();
        assertThatThrownBy(()->store.endNode(ctx,old.token(),"read",node("read"),ok("旧的数值"))).isInstanceOf(FlowStore.Lost.class);
        store.beginNode(ctx,fresh.token(),"read",node("read"));
        store.endNode(ctx,fresh.token(),"read",node("read"),ok("新的数值"));
        assertThat(store.beginNode(ctx,fresh.token(),"read",node("read"))).isEqualTo(ok("新的数值"));
    }

    @Test void pausedInFlightResultCannotOverwriteResumedPlan() throws Exception {
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var pool=new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.AbortPolicy());
        try {
            var running=pool.submit(()->engine.execute(ctx,seq(),c->{
                if(c.node().id().equals("report")){
                    entered.countDown();
                    try {if(!release.await(12,TimeUnit.SECONDS))throw new AssertionError("pause timeout");}
                    catch(InterruptedException e){throw new AssertionError(e);}
                }
                return ok("initial");
            }));
            assertThat(entered.await(12,TimeUnit.SECONDS)).isTrue();
            store.control(ctx.runId(),ctx.tenant(),ctx.user(),false);
            release.countDown();
            assertThat(running.get(12,TimeUnit.SECONDS).status()).isEqualTo("PAUSED");
            assertThat(engine.execute(ctx,seq(),c->{throw new AssertionError();}).status()).isEqualTo("PAUSED");
            store.control(ctx.runId(),ctx.tenant(),ctx.user(),true);
            var result=engine.execute(ctx,seq(),c->{assertThat(c.node().id()).isEqualTo("report");return ok("新报告");});
            assertThat(result.text()).isEqualTo("新报告");
            assertThat(signals).extracting(Signal::phase).containsSubsequence("PAUSED","RESUMED","RUN_FINISHED");
        }finally{release.countDown();pool.shutdownNow();}
    }

    @Test void invalidRoutingIsNotCachedAndCanBeCorrectedOnRetry(){
        Plan p=new Plan(Strategy.ROUTING,List.of(node("router"),node("risk")),1);
        assertThatThrownBy(()->engine.execute(ctx,p,c->new Reply("wrong","missing",false))).hasMessage("Invalid routing decision");
        assertThat(db.queryForObject("SELECT count(*) FROM flow_checkpoint WHERE run_id=? AND reply IS NOT NULL",Integer.class,ctx.runId())).isZero();
        assertThat(engine.execute(ctx,p,c->c.candidates().isEmpty()?ok("风险已核对"):new Reply("风险","risk",false)).text()).isEqualTo("风险已核对");
    }

    @Test void todoLifecycleHooksAndResourcesAreBoundToActualInvocation(){
        var lifecycle=new ArrayList<String>(); var hooks=new ArrayList<Hook>();
        try(var observed=new FlowEngine(store,List.of((hook,c,id)->hooks.add(hook)),List.of(
                (c,p)->{lifecycle.add("mount-memory");return ()->lifecycle.add("release-memory");},
                (c,p)->{lifecycle.add("mount-skills");return ()->lifecycle.add("release-skills");}))){
            observed.execute(ctx,seq(),call->{
                var tools=observed.todoTools(call);
                if(call.node().id().equals("read")){
                    tools.plan(List.of("取数","复核"));
                    assertThat(tools.current()).contains("取数");
                    tools.finish(1);
                }else{
                    assertThat(call.todoHint()).contains("复核");
                    tools.finish(2);
                }
                return ok("完成");
            });
        }
        assertThat(store.todos(ctx.runId())).extracting(m->m.get("status")).containsExactly("DONE","DONE");
        assertThat(db.queryForList("SELECT todo_ordinal FROM flow_checkpoint WHERE run_id=? ORDER BY step",Integer.class,ctx.runId()))
                .containsExactly(1,2);
        assertThat(lifecycle).containsExactly("mount-memory","mount-skills","release-skills","release-memory");
        assertThat(hooks).containsSubsequence(Hook.BEFORE_RUN,Hook.BEFORE_MOUNT,Hook.AFTER_MOUNT,Hook.BEFORE_AGENT,Hook.AFTER_AGENT,Hook.AFTER_RUN);
    }

    @Test void mountedChildFlowUsesItsOwnDurableIdentityAndReplays(){
        var n=new AtomicInteger();
        var mounted=engine.mount(ctx,new Plan(Strategy.ONE_AGENT,List.of(node("risk")),1),c->{
            n.incrementAndGet();assertThat(c.context().tenant()).isEqualTo(ctx.tenant());return ok("已复核");
        });
        assertThat(mounted.run("确认风险")).isEqualTo("已复核");
        assertThat(mounted.run("确认风险")).isEqualTo("已复核");
        assertThat(n).hasValue(1);
    }
}

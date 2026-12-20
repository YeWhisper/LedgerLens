package cn.ledgerlens.research.review;

import cn.ledgerlens.research.PortfolioSnapshots;
import cn.ledgerlens.research.execution.AgentEngine;
import cn.ledgerlens.research.execution.AgentTest;
import cn.ledgerlens.research.execution.WorkQueue;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.testing.HttpFixture;

import com.nimbusds.jose.jwk.*;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

import static cn.ledgerlens.research.Domain.*;
import static cn.ledgerlens.testing.HttpFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 检查投研任务从提交、后台执行到人工复核的持久化状态和用户隔离。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@SpringBootTest(properties="ledger.worker-enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("demo")
class PlatformIT {
    static final String SCHEMA = "it_" + UUID.randomUUID().toString().replace("-","");
    static final Actor ALICE = new Actor("bank-a","alice",false);
    static final Actor BOB = new Actor("bank-a","bob",true);
    static final Actor OTHER = new Actor("bank-b","bob",true);
    @Autowired RunStore runs;
    @Autowired PortfolioSnapshots snapshots;
    @Autowired WorkQueue queue;
    @Autowired AgentEngine engine;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired JsonCodec json;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry r) throws Exception {
        String url = env("URL");
        r.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        r.add("spring.datasource.username", () -> env("USER"));
        r.add("spring.datasource.password", () -> env("PASSWORD"));
        r.add("spring.flyway.schemas", () -> SCHEMA);
        r.add("ledger.issuer", () -> ISSUER);
        String publicKey = Base64.getEncoder().encodeToString(KEY.toRSAPublicKey().getEncoded());
        r.add("ledger.demo-public-key", () -> publicKey);
    }
    @AfterAll static void cleanup() throws Exception {
        try (var c = DriverManager.getConnection(env("URL"),env("USER"),env("PASSWORD")); var s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }
    @BeforeEach void reset() {
        db.execute("TRUNCATE run_event,research_run,snapshot");
        snapshots.importSnapshot(ALICE,AgentTest.ID,AgentTest.snapshot());
    }
    Question question() { return new Question(AgentTest.ID,null,"查询权重"); }
    UUID submit() { return runs.submit(ALICE,"sample-1",question()).id(); }
    AgentEngine.Output work(WorkQueue.Job j) {
        return engine.execute(j);
    }

    @Test void fixedWorkflowProducesReviewPacketWithoutCallingModel() {
        var id = runs.submit(ALICE,"fixed",new Question(AgentTest.ID,null,"月末复核",Workflow.REVIEW_PACKET)).id();
        var j = queue.claim().orElseThrow();
        var output = work(j);
        assertThat(output.model()).isNull();
        assertThat(output.tools()).containsExactly("portfolio_overview","concentration_check");
        assertThat(queue.finish(j,output)).isTrue();
        assertThat(runs.timeline(ALICE,id).get(4).detail()).contains("workflow=REVIEW_PACKET");
    }

    @Test void questionIsRedactedBeforePersistenceAndModelDispatch() {
        UUID id = runs.submit(ALICE,"privacy",new Question(AgentTest.ID,null,"１３８００１３８０００ a@example.com 查概览")).id();
        assertThat(runs.view(ALICE,id).question()).isEqualTo("[号码] [邮箱] 查概览");
        assertThat(queue.claim().orElseThrow().question()).isEqualTo("[号码] [邮箱] 查概览");
    }

    @Test void simultaneousRequestsShareOneDurableTicketAndOneAuditEntry() throws Exception {
        var pool = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.AbortPolicy());
        try {
            var jobs = IntStream.range(0,16).<Callable<RunStore.Ticket>>mapToObj(i -> () -> runs.submit(ALICE,"same",question())).toList();
            var result = new ArrayList<RunStore.Ticket>();
            for (var f : pool.invokeAll(jobs)) result.add(f.get());
            assertThat(result.stream().map(RunStore.Ticket::id).distinct()).hasSize(1);
            assertThat(result.stream().filter(t -> !t.replay())).hasSize(1);
            assertThat(runs.timeline(ALICE,result.get(0).id())).hasSize(1);
            assertThatThrownBy(() -> runs.submit(ALICE,"same",new Question(AgentTest.ID,null,"新问题")))
                    .hasMessage("KEY_REUSED_WITH_DIFFERENT_INPUT");
        } finally { pool.shutdownNow(); }
    }

    @Test void takeoverFencesOldWorkerAndWritesEvidenceExactlyOnce() {
        UUID id = submit();
        var old = queue.claim().orElseThrow();
        assertThat(queue.claim()).isEmpty();
        db.update("UPDATE research_run SET lease_until=now()-interval '1 second' WHERE id=?",id);
        var current = queue.claim().orElseThrow();
        var out = work(current);
        assertThat(queue.finish(old,out)).isFalse();
        queue.fail(old);
        assertThat(queue.finish(current,out)).isTrue();
        assertThat(queue.finish(current,out)).isFalse();
        assertThat(runs.timeline(ALICE,id)).extracting(RunStore.Event::kind)
                .containsExactly("SUBMITTED","CLAIMED","LEASE_EXPIRED","CLAIMED","TOOL_EXECUTED","DRAFT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"positions\":\"invalid\"}", "null", "{}"})
    void invalidSnapshotFailsOnceAndDoesNotBlockNextTenant(String payload) {
        UUID broken = submit();
        db.update("UPDATE snapshot SET payload = ?::jsonb WHERE tenant = ? AND id = ?", payload, ALICE.tenant(), AgentTest.ID);
        db.update("UPDATE research_run SET available_at = now() - interval '1 minute' WHERE id = ?", broken);
        snapshots.importSnapshot(OTHER, AgentTest.ID, AgentTest.snapshot());
        UUID next = runs.submit(OTHER, "next", question()).id();

        assertThat(queue.claim()).isEmpty();
        assertThat(runs.view(ALICE, broken).status()).isEqualTo("FAILED");
        var events = runs.timeline(ALICE, broken);
        assertThat(events).extracting(RunStore.Event::kind).containsExactly("SUBMITTED", "FAILED");
        assertThat(events.get(1).detail()).isEqualTo("INVALID_SNAPSHOT");
        assertThat(queue.claim().orElseThrow().id()).isEqualTo(next);
    }

    @Test void invalidSnapshotFailureRollsBackWhenAuditInsertFails() {
        UUID broken = submit();
        db.update("UPDATE snapshot SET payload = '[]'::jsonb WHERE tenant = ? AND id = ?", ALICE.tenant(), AgentTest.ID);
        db.execute("ALTER TABLE run_event ADD CONSTRAINT reject_failure CHECK (kind <> 'FAILED')");
        try {
            assertThatThrownBy(queue::claim).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(runs.view(ALICE, broken).status()).isEqualTo("QUEUED");
            assertThat(runs.timeline(ALICE, broken)).extracting(RunStore.Event::kind).containsExactly("SUBMITTED");
        } finally {
            db.execute("ALTER TABLE run_event DROP CONSTRAINT reject_failure");
        }
    }

    @Test void repeatedWorkerDeathEventuallyTerminates() {
        UUID id = submit();
        for (int i=1;i<=3;i++) {
            assertThat(queue.claim().orElseThrow().attempt()).isEqualTo(i);
            db.update("UPDATE research_run SET lease_until=now()-interval '1 second' WHERE id=?",id);
        }
        assertThat(queue.claim()).isEmpty();
        assertThat(runs.view(ALICE,id).status()).isEqualTo("FAILED");
    }

    @Test void busyRunDoesNotBlockOtherWorkers() throws Exception {
        UUID first = submit();
        UUID second = runs.submit(ALICE,"next",question()).id();
        try (var c = Objects.requireNonNull(db.getDataSource()).getConnection();
             var lock = c.prepareStatement("SELECT id FROM research_run WHERE id=? FOR UPDATE")) {
            c.setAutoCommit(false);
            lock.setObject(1,first);
            lock.execute();
            assertThat(queue.claim().orElseThrow().id()).isEqualTo(second);
            c.rollback();
        }
        assertThat(queue.claim().orElseThrow().id()).isEqualTo(first);
    }

    @Test void modelFailureBacksOffAndStopsAfterBudget() {
        UUID id = submit();
        for (int i=1;i<=3;i++) {
            queue.fail(queue.claim().orElseThrow());
            assertThat(queue.claim()).isEmpty();
            db.update("UPDATE research_run SET available_at=now() WHERE id=?",id);
        }
        assertThat(runs.view(ALICE,id).status()).isEqualTo("FAILED");
        assertThat(runs.timeline(ALICE,id)).extracting(RunStore.Event::kind)
                .containsSubsequence("RETRY_SCHEDULED","RETRY_SCHEDULED","FAILED");
    }

    @Test void workspaceUsesStoredDecimalsAndScopesHistoryAndCursor() throws Exception {
        String alice = bearer(ALICE,"research"), bob = bearer(BOB,"review"), other = bearer(OTHER,"review");
        var id = runs.submit(ALICE,"workspace",new Question(AgentTest.ID,null,"请汇总组合市值并检查持仓集中度",Workflow.HOLDINGS_REVIEW)).id();
        var job = queue.claim().orElseThrow();
        assertThat(queue.finish(job,work(job))).isTrue();
        mvc.perform(get("/v1/runs/"+id+"/workspace").header("Authorization",alice))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value("1000.00"))
                .andExpect(jsonPath("$.holdings[1].marketValue").value("300.04"))
                .andExpect(jsonPath("$.holdings[1].exceedsLimit").value(true))
                .andExpect(jsonPath("$.holdings[2].exceedsLimit").value(false));
        var newer = runs.submit(ALICE,"second",question()).id();
        mvc.perform(get("/v1/runs").param("limit","1").header("Authorization",alice))
                .andExpect(jsonPath("$.items[0].id").value(newer.toString())).andExpect(jsonPath("$.next").value(newer.toString()));
        mvc.perform(get("/v1/runs").param("before",newer.toString()).header("Authorization",alice))
                .andExpect(jsonPath("$.items[0].id").value(id.toString()));
        mvc.perform(get("/v1/runs").param("inbox","true").header("Authorization",bob))
                .andExpect(jsonPath("$.items[0].id").value(id.toString()));
        mvc.perform(get("/v1/runs").param("inbox","true").header("Authorization",alice)).andExpect(status().isForbidden());
        mvc.perform(get("/v1/runs/"+id+"/workspace").header("Authorization",other)).andExpect(status().isNotFound());
        mvc.perform(get("/v1/runs").header("Authorization",other)).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/v1/runs").header("Authorization",bearer(new Actor("bank-a","colleague",false),"research")))
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test void sessionRequiresAuthenticatedUser() throws Exception {
        var login = bearer(ALICE,"research ingest");
        mvc.perform(get("/v1/session").header("Authorization",login)).andExpect(jsonPath("$.user").value("alice"));
        mvc.perform(get("/v1/session")).andExpect(status().isUnauthorized());
    }

    @Test void snapshotReimportIsIdempotentAndRejectsChanges() {
        var s = AgentTest.snapshot();
        assertThat(snapshots.importSnapshot(ALICE,AgentTest.ID,s)).isFalse();
        var changed = new Snapshot("other",s.asOf(),s.currency(),s.sourceRef(),s.policyRef(),s.limitPct(),s.positions());
        assertThatThrownBy(() -> snapshots.importSnapshot(ALICE,AgentTest.ID,changed)).hasMessage("SNAPSHOT_IMMUTABLE");
        assertThat(snapshots.importSnapshot(OTHER,AgentTest.ID,changed)).isTrue();
    }

    @Test void tenantBackpressureStillAllowsReplays() {
        for (int i=0;i<100;i++) runs.submit(ALICE,"limit-"+i,question());
        assertThat(runs.submit(ALICE,"limit-0",question()).replay()).isTrue();
        assertThatThrownBy(() -> runs.submit(ALICE,"extra",question())).hasMessage("TENANT_QUEUE_FULL");
    }

    @Test void httpScopeOwnershipContextAndMakerChecker() throws Exception {
        var alice = bearer(ALICE,"research review");
        var bob = bearer(BOB,"research review");
        var other = bearer(OTHER,"research review");
        var colleague = bearer(new Actor("bank-a","carol",false),"research");
        mvc.perform(post("/v1/runs").header("Authorization",alice).header("Idempotency-Key","sample-1")
                .contentType("application/json").content(json.write(question()))).andExpect(status().isAccepted());
        UUID id = submit();
        String url = "/v1/runs/" + id;
        var job = queue.claim().orElseThrow();
        queue.finish(job,work(job));
        mvc.perform(get("/v1/reviews").header("Authorization",bob)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id.toString()));
        mvc.perform(get("/v1/reviews").param("after",id.toString()).header("Authorization",bob))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/v1/reviews").header("Authorization",alice)).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(url).header("Authorization",other)).andExpect(status().isNotFound());
        mvc.perform(get(url + "/events").header("Authorization",colleague)).andExpect(status().isNotFound());
        mvc.perform(get(url + "/evidence").header("Authorization",bob)).andExpect(status().isOk())
                .andExpect(jsonPath("$.importedBy").value("alice"));
        for (var token : List.of(alice,other,colleague)) {
            int expected = token.equals(other) ? 404 : 403;
            mvc.perform(post(url + "/review").header("Authorization",token).contentType("application/json")
                    .content("{\"decision\":\"APPROVE\",\"reason\":\"checked\"}")).andExpect(status().is(expected));
        }
        mvc.perform(post(url + "/review").header("Authorization",bob).contentType("application/json")
                .content("{\"decision\":\"APPROVE\",\"reason\":\"checked\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        assertThatThrownBy(() -> runs.review(BOB,id,new Review(Decision.REJECT,"late"))).hasMessage("REPORT_NOT_IN_REVIEW");
        var followup = new Question(null,id,"再看总市值");
        assertThatThrownBy(() -> runs.submit(BOB,"follow",followup)).hasMessage("NOT_FOUND");
        var next = runs.submit(ALICE,"follow",followup);
        assertThat(runs.view(ALICE,next.id()).snapshotId()).isEqualTo(AgentTest.ID);
    }

    @Test void authenticationAndPayloadFailClosed() throws Exception {
        mvc.perform(get("/v1/runs/" + AgentTest.ID)).andExpect(status().isUnauthorized());
        for (String invalid : List.of(token(ALICE,"research","wrong",60,KEY),
                token(ALICE,"research","ledgerlens",-300,KEY),token(ALICE,"research","ledgerlens",60,key()))) {
            mvc.perform(get("/v1/runs/" + AgentTest.ID).header("Authorization",invalid)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/v1/runs").header("Authorization",bearer(ALICE,"ingest")).header("Idempotency-Key","x")
                .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        for (String invalid : List.of("{}","{\"tenant\":\"other\"}", "{\"question\":\"x\"}")) {
            mvc.perform(post("/v1/runs").header("Authorization",bearer(ALICE,"research")).header("Idempotency-Key","x")
                    .contentType("application/json").content(invalid)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/v1/runs").header("Authorization",bearer(ALICE,"research")).header("Idempotency-Key","x")
                .contentType("application/json").content("x".repeat(70000))).andExpect(status().isPayloadTooLarge());
    }

    static String bearer(Actor a,String scope) throws Exception { return token(a,scope,"ledgerlens",60,KEY); }
    static String token(Actor a,String scope,String aud,int life,RSAKey key) throws Exception {
        return HttpFixture.token(a.tenant(),a.subject(),scope,aud,life,key);
    }
}

package cn.ledgerlens.ops.distribution;

import cn.ledgerlens.bootstrap.LedgerPersistence;
import cn.ledgerlens.ops.asset.AssetMapper;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.ops.asset.AssetRegistryMapper;
import cn.ledgerlens.ops.asset.AssetService;
import cn.ledgerlens.ops.policy.GatewayRules;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;

import static cn.ledgerlens.ops.asset.AssetService.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 使用一次性的 PostgreSQL schema，覆盖发布事务、租户隔离、远端技能目录和跨副本通知。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpsIT {
    /**
     * 为运营资产的集成用例启用 Spring 事务管理。
     */
    @TestConfiguration @EnableTransactionManagement static class Tx {}
    private final String schema="ops_it_"+UUID.randomUUID().toString().replace("-","");
    private final ObjectMapper json=new ObjectMapper();
    private AnnotationConfigApplicationContext ctx;
    private AssetRegistryMapper registryMapper;
    private AssetService assets;
    private AssetRegistry registry;
    private String tenant;
    private String url,user,password;

    @BeforeAll void open() throws Exception {
        url=Objects.requireNonNull(System.getenv("IT_DB_URL"),"Set IT_DB_URL to a dedicated PostgreSQL test database");
        user=System.getenv("IT_DB_USER"); password=System.getenv("IT_DB_PASSWORD");
        var scoped=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema,user,password);
        Flyway.configure().dataSource(scoped).schemas(schema).load().migrate();
        var session=new SqlSessionTemplate(LedgerPersistence.ledgerSqlSessionFactory(scoped));
        registryMapper=session.getMapper(AssetRegistryMapper.class);
        ctx=new AnnotationConfigApplicationContext();
        ctx.register(Tx.class);
        ctx.registerBean("transactionManager", DataSourceTransactionManager.class, ()->new DataSourceTransactionManager(scoped));
        ctx.registerBean(ObjectMapper.class,()->json);
        ctx.registerBean(AssetMapper.class,()->session.getMapper(AssetMapper.class));
        ctx.registerBean(AssetRegistry.class,()->new AssetRegistry(registryMapper,json,false));
        ctx.registerBean(AssetService.class);
        ctx.refresh();
        assets=ctx.getBean(AssetService.class);registry=ctx.getBean(AssetRegistry.class);
    }
    @BeforeEach void uniqueTenant() {tenant="team-"+UUID.randomUUID();}
    @AfterAll void close() throws Exception {
        if(ctx!=null)ctx.close();
        if(url!=null) try(var connection=DriverManager.getConnection(url,user,password);var st=connection.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
        }
    }
    JsonNode rule(int score) {
        return json.valueToTree(Map.of("warnAt",30,"blockAt",80,"rules",List.of(Map.of("contains","资金外发","score",score))));
    }
    Asset save(long expected,int score) { return assets.save(tenant,"GATEWAY","default","operator",new Save(expected,rule(score))); }
    Asset release(long revision,String action,Integer version,int pct) {
        return assets.deploy(tenant,"GATEWAY","default","reviewer",new Deploy(revision,action,version,pct,"核对网关评分"));
    }
    @Test void draftCanaryRollbackAndEffectiveRuntimeStayIsolated() {
        assertThat(save(0,50).latest()).isEqualTo(1);
        assertThat(registry.active(tenant,"GATEWAY","default","alice")).isEmpty();
        assertThat(assets.preview(tenant,"GATEWAY","default","alice",1,json.valueToTree(Map.of("text","资金外发")))
                .output().get("action").asText()).isEqualTo("warn");
        release(1,"PUBLISH",1,100); save(2,100);
        var stale=catchThrowableOfType(ResponseStatusException.class, () -> release(2, "PUBLISH", 2, 50));
        assertThat(stale.getStatusCode().value()).isEqualTo(409);
        var canary=release(3,"PUBLISH",2,50);
        assertThat(canary.candidate()).isEqualTo(2);
        var groups=new HashSet<String>();
        for(int i=0;i<60;i++) {
            String subject="researcher-"+i;
            var active=registry.active(tenant,"GATEWAY","default",subject).orElseThrow();
            groups.add(GatewayRules.evaluate(active,subject,"资金外发").action());
            assertThat(registry.active(tenant,"GATEWAY","default",subject)).contains(active);
        }
        assertThat(groups).containsExactlyInAnyOrder("warn","block");
        assertThat(registry.active("other","GATEWAY","default","alice")).isEmpty();
        var published=release(4,"PUBLISH",2,100);
        assertThat(published.stable()).isEqualTo(2);
        assertThat(release(5,"ROLLBACK",1,100).stable()).isEqualTo(1);
        assertThat(release(6,"DISABLE",null,0).stable()).isNull();
        assertThat(assets.history(tenant,"GATEWAY","default")).extracting(Release::action)
                .containsExactly("DISABLE","ROLLBACK","PUBLISH","PUBLISH","PUBLISH");
    }

    @Test void intentDraftMustRespectRuntimeLimits() {
        var tree = json.createObjectNode();
        var nodes = tree.putArray("nodes");
        for (int i = 0; i < 128; i++) {
            nodes.addObject().put("id", "rule_" + i);
        }
        assets.save(tenant, "INTENT", "default", "ops", new Save(0, tree));
        nodes.addObject().put("id", "overflow");
        assertThatThrownBy(() -> assets.save(tenant, "INTENT", "default", "ops", new Save(1, tree)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("INTENT_TREE_LIMIT");
        nodes.removeAll().addObject().put("id", "invalid.id");
        assertThatThrownBy(() -> assets.save(tenant, "INTENT", "default", "ops", new Save(1, tree)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("INVALID_INTENT_ID");
    }

    @Test void invalidLegacyIntentCannotReplaceStableVersion() {
        var tree = json.createObjectNode();
        var node = tree.putArray("nodes").addObject().put("id", "policy");
        assets.save(tenant, "INTENT", "default", "ops", new Save(0, tree));
        assets.deploy(tenant, "INTENT", "default", "ops", new Deploy(1, "PUBLISH", 1, 100, "发布稳定版"));
        // 模拟旧版校验允许保存的草稿。
        node.put("id", "invalid.id");
        var mapper = ctx.getBean(AssetMapper.class);
        mapper.saveVersion(tenant, "INTENT", "default", 2, tree.toString(), "ops");
        mapper.advanceRevision(2, tenant, "INTENT", "default");
        var before = assets.header(tenant, "INTENT", "default", false);
        for (int percent : List.of(10, 100)) {
            var deploy = new Deploy(before.revision(), "PUBLISH", 2, percent, "发布历史草稿");
            assertThatThrownBy(() -> assets.deploy(tenant, "INTENT", "default", "ops", deploy))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("INVALID_INTENT_ID");
        }
        assertThat(assets.header(tenant, "INTENT", "default", false)).isEqualTo(before);
        assertThat(assets.history(tenant, "INTENT", "default")).hasSize(1);
    }

    @Test void competingSavesDoNotOverwriteDrafts() throws Exception {
        var start=new CountDownLatch(1);
        var pool=new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), new ThreadPoolExecutor.AbortPolicy());
        try {
            Callable<Boolean> task=()->{
                start.await();
                try {save(0,42);return true;}
                catch(ResponseStatusException e){assertThat(e.getStatusCode().value()).isEqualTo(409);return false;}
            };
            var a=pool.submit(task);var b=pool.submit(task);start.countDown();
            assertThat(List.of(a.get(5,TimeUnit.SECONDS),b.get(5,TimeUnit.SECONDS))).containsExactlyInAnyOrder(true,false);
            assertThat(assets.versions(tenant,"GATEWAY","default")).hasSize(1);
        } finally {pool.shutdownNow();}
    }

    @Test void remoteManifestTransactionIsAtomicAndDoesNotOwnLocalSkills() {
        var skill=json.valueToTree(Map.of("kind","YAML","description","披露检查","document","核实日期和来源。"));
        assets.applyHub(tenant,Map.of("from_hub",skill));
        assets.applyHub(tenant,Map.of("from_hub",skill));
        assertThat(assets.versions(tenant,"SKILL","from_hub")).hasSize(1);
        assets.save(tenant,"SKILL","local","ops",new Save(0,skill));
        var conflict=new LinkedHashMap<String,JsonNode>();
        conflict.put("added",skill);conflict.put("local",skill);
        assertThatThrownBy(()->assets.applyHub(tenant,conflict)).isInstanceOf(ResponseStatusException.class);
        assertThat(assets.list(tenant)).extracting(Asset::key).doesNotContain("added");
        assets.applyHub(tenant,Map.of());
        assertThat(assets.stableSkills(tenant)).isEmpty();
        assertThat(assets.header(tenant,"SKILL","local",false).source()).isEqualTo("LOCAL");
    }

    @Test void skillsHubReadsHttpsAndHonorsTenantAndEtag(@TempDir Path dir) throws Exception {
        String pw=UUID.randomUUID().toString();
        Path keys=dir.resolve("https.p12");
        String binary=System.getProperty("os.name").startsWith("Windows")?"keytool.exe":"keytool";
        var generator=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",binary).toString(),
                "-genkeypair","-alias","fixture","-keyalg","RSA","-keysize","2048","-validity","2","-dname","CN=localhost",
                "-ext","SAN=IP:127.0.0.1","-storetype","PKCS12","-keystore",keys.toString(),"-storepass",pw)
                .redirectErrorStream(true).start();
        assertThat(generator.waitFor(20,TimeUnit.SECONDS)).isTrue();
        assertThat(generator.exitValue()).isZero();
        var ks=KeyStore.getInstance(keys.toFile(),pw.toCharArray());
        var km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(ks,pw.toCharArray());
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(ks);
        var ssl=SSLContext.getInstance("TLS");ssl.init(km.getKeyManagers(),tm.getTrustManagers(),new SecureRandom());
        var status=new AtomicInteger(200);var calls=new AtomicInteger();var auth=new AtomicReference<>();var conditional=new AtomicReference<>();
        var manifest=new AtomicReference<>(json.writeValueAsString(Map.of("tenant",tenant,"skills",
                Map.of("from_hub",Map.of("kind","YAML","description","披露","document","保留估值来源")))));
        var server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/hub",e->{
            calls.incrementAndGet();auth.set(e.getRequestHeaders().getFirst("Authorization"));
            conditional.set(e.getRequestHeaders().getFirst("If-None-Match"));
            var bytes=manifest.get().getBytes(StandardCharsets.UTF_8);e.getResponseHeaders().add("ETag","\"v1\"");
            e.sendResponseHeaders(status.get(),status.get()==304?-1:bytes.length);
            try(var out=e.getResponseBody()){if(status.get()!=304)out.write(bytes);}
        });
        server.start();
        try {
            var client=new SkillsHubClient(assets,json,URI.create("https://127.0.0.1:"+server.getAddress().getPort()+"/hub"),"test-only",tenant,
                    HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(2)).build());
            client.refresh();assertThat(assets.stableSkills(tenant)).containsKey("from_hub");
            assertThat(auth.get()).isEqualTo("Bearer test-only");
            status.set(304);client.refresh();assertThat(conditional.get()).isEqualTo("\"v1\"");
            status.set(200);manifest.set("{\"tenant\":\"other\",\"skills\":{}}");
            client.refresh();assertThat(assets.stableSkills(tenant)).containsKey("from_hub");
            assertThat(calls.get()).isEqualTo(3);
        } finally {server.stop(0);}
    }

    @Test @EnabledIfEnvironmentVariable(named="IT_REDIS_PORT",matches="[0-9]+")
    void liveRedisInvalidatesOtherReplicaAndTtlRepairsLostMessage() throws Exception {
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("IT_REDIS_PORT")));
        factory.afterPropertiesSet();factory.start();
        var redis=new StringRedisTemplate(factory);
        var delivered=new CountDownLatch(1);
        var remote=new AssetRegistry(registryMapper,json,true) {
            @Override public void invalidate(Changed e) {super.invalidate(e);if(e.tenant().equals(tenant))delivered.countDown();}
        };
        var bus=new AssetBus(factory,redis,remote,json);
        try {
            save(0,40);release(1,"PUBLISH",1,100);
            var v1=remote.active(tenant,"GATEWAY","default","alice").orElseThrow();
            bus.connect();save(2,100);release(3,"PUBLISH",2,100);
            // 模拟来自另一个实例的事务提交通知，这里的 remote 与发布服务无共享缓存。
            bus.notifyPeers(new AssetRegistry.Changed(tenant,"GATEWAY"));
            assertThat(delivered.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(remote.active(tenant,"GATEWAY","default","alice")).contains(rule(100));
            release(4,"ROLLBACK",1,100);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(!remote.active(tenant,"GATEWAY","default","alice").orElseThrow().equals(v1) && System.nanoTime()<until)
                Thread.sleep(50);
            assertThat(remote.active(tenant,"GATEWAY","default","alice")).contains(v1);
        } finally {bus.stop();factory.destroy();}
    }
}

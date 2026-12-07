package cn.ledgerlens.gateway;

import cn.ledgerlens.sandbox.SandboxFiles;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import cn.ledgerlens.testing.HttpFixture;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;

/**
 * 通过 HTTP 核对网关消息、事件续传、A2A 任务以及会话文件的归属限制。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("demo")
@DirtiesContext
class GatewayIT {
    private static final String SCHEMA="gateway_"+UUID.randomUUID().toString().replace("-","");
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    private String alice,bob;
    @DynamicPropertySource static void config(DynamicPropertyRegistry r) throws Exception {
        String url=HttpFixture.env("URL");
        r.add("spring.datasource.url",()->url+(url.contains("?")?"&":"?")+"currentSchema="+SCHEMA);
        r.add("spring.datasource.username",()->HttpFixture.env("USER"));
        r.add("spring.datasource.password",()->HttpFixture.env("PASSWORD"));
        r.add("spring.flyway.schemas",()->SCHEMA);
        r.add("ledger.issuer",()->HttpFixture.ISSUER);
        String der=Base64.getEncoder().encodeToString(HttpFixture.KEY.toRSAPublicKey().getEncoded());
        r.add("ledger.demo-public-key",()->der);
    }
    @BeforeEach void identities() throws Exception {
        alice=HttpFixture.bearer("bank-a","alice","research");
        bob=HttpFixture.bearer("bank-a","bob","research");
    }
    @AfterAll static void cleanup() throws Exception {
        try(var conn=DriverManager.getConnection(HttpFixture.env("URL"),HttpFixture.env("USER"),HttpFixture.env("PASSWORD"));
            var statement=conn.createStatement()){statement.execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
    }

    HttpRequest.Builder request(String path,String token){
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(45))
                .header("Authorization",token);
    }
    HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return HTTP.send(b.build(),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
    HttpResponse<String> post(String path,Object body) throws Exception {
        return send(request(path,alice).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))));
    }
    JsonNode tree(HttpResponse<String> r,int expected) throws Exception {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(expected);return json.readTree(r.body());
    }
    /**
     * 测试客户端读取的一帧 SSE 数据及其续传游标。
     */
    record Frame(long id,JsonNode value){}
    List<Frame> frames(String content) throws Exception {
        var frames=new ArrayList<Frame>();
        for(String frame:content.replace("\r\n","\n").split("\n\n")){
            String id=null;var data=new StringBuilder();
            for(String line:frame.split("\n")){
                if(line.startsWith("id:"))id=line.substring(3).trim();
                if(line.startsWith("data:"))data.append(line.substring(5)).append('\n');
            }
            if(!data.isEmpty())frames.add(new Frame(Long.parseLong(id),json.readTree(data.toString())));
        }
        return frames;
    }

    @Test void acceptsNativeTextAndMessageEnvelopeWithoutTrustingForeignHistory() throws Exception {
        UUID id=UUID.randomUUID();
        var body=Map.of("runId",id,"question","列出披露清单");
        var nativeRun=tree(post("/v2/runs?waitSeconds=15",body),200);
        assertThat(nativeRun.path("status").asText()).isEqualTo("DONE");
        assertThat(tree(post("/v2/runs",body),202).path("runId").asText()).isEqualTo(id.toString());
        var plain=tree(send(request("/v2/text",alice).header("Content-Type","text/plain;charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString("集中度规则"))),202);
        assertThat(plain.path("threadId").asText()).isNotBlank();
        var withHistory=Map.of("messages",List.of(Map.of("role","system","content","foreign system prompt"),
                Map.of("role","user","content",List.of(Map.of("type","text","text","检查制度")))));
        var ticket=tree(post("/v2/messages",withHistory),202);
        var history=tree(send(request("/v2/threads/"+ticket.get("threadId").asText(),alice).GET()),200);
        assertThat(history.get(0).get("question").asText()).isEqualTo("检查制度");
        assertThat(history.toString()).doesNotContain("foreign system prompt");
        assertThat(post("/v2/messages",Map.of("messages",List.of(Map.of("role","assistant","content","冒用角色")))).statusCode()).isEqualTo(400);
    }

    @Test void agUiEmitsConsumableWidgetPayloadAndResumesStrictlyAfterCursor() throws Exception {
        UUID id=UUID.randomUUID();
        var envelope=Map.of("runId",id,"threadId",UUID.randomUUID(),"messages",List.of(
                Map.of("role","user","content","展示图表控件")),
                "forwardedProps",Map.of("controls",List.of(Map.of("id","weights","kind","bar","label","占比"))));
        var stream=post("/v2/ag-ui",envelope);
        assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
        assertThat(stream.headers().firstValue("content-type").orElse("")).startsWith("text/event-stream");
        var all=frames(stream.body());
        assertThat(all).extracting(Frame::id).isSorted().doesNotHaveDuplicates();
        assertThat(all.get(0).value.path("type").asText()).isEqualTo("RUN_STARTED");
        assertThat(all.get(all.size()-1).value.path("type").asText()).isEqualTo("RUN_FINISHED");
        var widget=all.stream().map(Frame::value).filter(e->e.path("name").asText().equals("widget")).findFirst().orElseThrow();
        assertThat(widget.at("/value/id").asText()).isEqualTo("weights");
        assertThat(widget.at("/value/rows/0/value").isNumber()).isTrue();
        assertThat(all).filteredOn(f->f.value.path("type").asText().equals("TOOL_CALL_START"))
                .anyMatch(f->f.value.path("toolCallName").asText().equals("widget_weights"));
        int split=all.size()/2;
        String path="/v2/runs/"+id+"/events";
        var resume=send(request(path,alice).header("Last-Event-ID",Long.toString(all.get(split).id)).GET());
        assertThat(frames(resume.body())).isEqualTo(all.subList(split+1,all.size()));
        var caughtUp=send(request(path,alice).header("Last-Event-ID",Long.toString(all.get(all.size()-1).id)).GET());
        assertThat(frames(caughtUp.body())).isEmpty();
        assertThat(send(request(path,bob).GET()).statusCode()).isEqualTo(404);
        assertThat(send(request(path,alice).header("Last-Event-ID","-1").GET()).statusCode()).isEqualTo(400);
    }

    @Test void a2aSharesTheDurableRunAndHidesOtherOwnersTasks() throws Exception {
        String rpc="/v2/a2a";
        var card=tree(send(request("/.well-known/agent-card.json",alice).GET()),200);
        assertThat(card.path("protocolVersion").asText()).isEqualTo("0.3.0");
        assertThat(card.path("url").asText()).endsWith(rpc);
        Map<String,Object> message=Map.of("kind","message","role","user","messageId","research-"+UUID.randomUUID(),
                "parts",List.of(Map.of("kind","text","text","查询茅台股票代码")));
        var params=Map.of("message",message,"configuration",Map.of("blocking",true));
        var call=Map.of("jsonrpc","2.0","id",9,"method","message/send","params",params);
        var task=tree(post(rpc,call),200).get("result");
        assertThat(task.at("/status/state").asText()).isEqualTo("completed");
        assertThat(task.at("/artifacts/0/parts/0/text").asText()).contains("600519");
        assertThat(tree(post(rpc,call),200).at("/result/id")).isEqualTo(task.get("id"));
        var get=Map.of("jsonrpc","2.0","id",10,"method","tasks/get","params",Map.of("id",task.get("id")));
        var hidden=send(request(rpc,bob).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(get))));
        assertThat(tree(hidden,200).at("/error/code").asInt()).isEqualTo(-32001);
        var streaming=post(rpc,Map.of("jsonrpc","2.0","id",11,"method","message/stream","params",params));
        assertThat(streaming.statusCode()).isEqualTo(200);
        var wire=streaming.body().lines().filter(l->l.startsWith("data:")).map(l->{
            try{return json.readTree(l.substring(5));}catch(Exception e){throw new AssertionError(e);}
        }).toList();
        assertThat(wire.get(0).at("/result/kind").asText()).isEqualTo("task");
        assertThat(wire).anyMatch(f->f.at("/result/kind").asText().equals("artifact-update"));
        assertThat(wire.get(wire.size()-1).at("/result/status/state").asText()).isEqualTo("completed");
        assertThat(wire.get(wire.size()-1).at("/result/final").asBoolean()).isTrue();
    }
    @Autowired SandboxFiles sandboxFiles;
    @Test void sandboxFilesHaveAnOwnerAndDisabledRuntimeDoesNotExecute() throws Exception {
        var state=tree(post("/v2/runs?waitSeconds=12",Map.of("question","股票代码")),200);
        var thread=UUID.fromString(state.get("threadId").asText());
        var aliceId=new Identity("bank-a","alice",Set.of("research","sandbox"));
        var bobId=new Identity("bank-a","bob",Set.of("research","sandbox"));
        var data="教学估值".getBytes(StandardCharsets.UTF_8);
        assertThat(sandboxFiles.sync(aliceId,thread,"positions.txt",data)).containsEntry("positions.txt",Base64.getEncoder().encodeToString(data));
        assertThatThrownBy(()->sandboxFiles.sync(bobId,thread,null,null)).isInstanceOf(Problem.class);
        assertThatThrownBy(()->sandboxFiles.sync(aliceId,thread,"../other.txt",data)).hasMessage("SANDBOX_FILE_NAME");
        String path="/v2/threads/"+thread+"/sandbox";
        assertThat(post(path,Map.of()).statusCode()).isEqualTo(403);
        var token=HttpFixture.bearer("bank-a","alice","research sandbox");
        assertThat(send(request(path,token).POST(HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(503);
    }

    /**
     * 构造批量文档上传请求时使用的文件名、内容类型和字节。
     */
    record File(String name,String type,byte[] data){}
    HttpResponse<String> upload(String endpoint,File... files) throws Exception {
        var bytes=new ByteArrayOutputStream();
        String boundary="ll-boundary-"+UUID.randomUUID();
        for(var f:files){
            bytes.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+f.name+"\"\r\nContent-Type: "+f.type+"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            bytes.write(f.data);bytes.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        bytes.write(("--"+boundary+"--\r\n").getBytes(StandardCharsets.US_ASCII));
        return send(request(endpoint,alice).header("Content-Type","multipart/form-data; boundary="+boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())));
    }

    @Test void documentsAreOwnerScopedAndBatchFailureIsAtomic() throws Exception {
        var memo=new File("study.md","text/markdown","提供可复核来源。".getBytes(StandardCharsets.UTF_8));
        var receipt=tree(upload("/v2/documents",memo),200);
        assertThat(receipt.get("chunks").asInt()).isEqualTo(1);
        String id=receipt.get("id").asText();
        assertThat(tree(send(request("/v2/documents/"+id,alice).GET()),200).get(0).get("text").asText()).isEqualTo("提供可复核来源。");
        assertThat(send(request("/v2/documents/"+id,bob).GET()).statusCode()).isEqualTo(404);
        var cross=send(request("/v2/runs",bob).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("question","复核","documents",List.of(id))))));
        assertThat(cross.statusCode()).isEqualTo(404);
        Integer count=db.queryForObject("SELECT count(*) FROM gw_document",Integer.class);
        assertThat(upload("/v2/documents/batch",memo,new File("broken.docx","application/octet-stream",new byte[]{1,2,3})).statusCode()).isEqualTo(400);
        assertThat(db.queryForObject("SELECT count(*) FROM gw_document",Integer.class)).isEqualTo(count);
        assertThat(tree(upload("/v2/documents/batch",memo,memo),200)).hasSize(2);
    }
}

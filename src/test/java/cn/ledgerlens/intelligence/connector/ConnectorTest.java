package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.intelligence.context.KnowledgeSearch;

import com.sun.net.httpserver.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;

/**
 * 通过本地 HTTPS 对端核对 MCP 会话、OpenAPI 调用和租户授权。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class ConnectorTest {
    @Test void httpsMcpSessionAndOpenApiCarryBoundTenantPermissions(@TempDir Path temp) throws Exception {
        var keys=temp.resolve("keys.p12");String pass="fixture-only";
        String keytool=Path.of(System.getProperty("java.home"),"bin","keytool").toString();
        var cmd=new ProcessBuilder(keytool,"-genkeypair","-alias","local","-keyalg","RSA","-keysize","2048","-storetype","PKCS12",
                "-keystore",keys.toString(),"-storepass",pass,"-keypass",pass,"-dname","CN=localhost","-ext","SAN=IP:127.0.0.1","-validity","1").redirectErrorStream(true).start();
        cmd.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());assertThat(cmd.waitFor()).isZero();
        var store=KeyStore.getInstance("PKCS12");
        try(var in=Files.newInputStream(keys)){store.load(in,pass.toCharArray());}
        var km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(store,pass.toCharArray());
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(store);
        SSLContext tls=SSLContext.getInstance("TLS");tls.init(km.getKeyManagers(),tm.getTrustManagers(),null);
        var server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setHttpsConfigurator(new HttpsConfigurator(tls));
        var calls=new CopyOnWriteArrayList<String>();
        server.createContext("/",e->{
            try(e){
                String tenant=e.getRequestHeaders().getFirst("X-Ledger-Tenant");
                if(!"test-bank".equals(tenant)||!"alice".equals(e.getRequestHeaders().getFirst("X-Ledger-Subject"))||
                        !"Bearer svc-fixture".equals(e.getRequestHeaders().getFirst("Authorization"))){
                    e.sendResponseHeaders(403,-1);return;
                }
                String raw=new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
                String body;String ct="application/json";
                if(e.getRequestMethod().equals("DELETE")){calls.add("close");e.sendResponseHeaders(204,-1);return;}
                if(e.getRequestURI().getPath().equals("/kb")){body="{\"hits\":[{\"source\":\"D-01\",\"text\":\"限额依据\",\"score\":0.9}]}";calls.add("knowledge");}
                else if(e.getRequestURI().getPath().equals("/api/limits")){body="{\"percent\":30}";calls.add("api");}
                else if(e.getRequestURI().getPath().equals("/script")){body="{\"result\":\"checked\"}";calls.add(Data.parse(raw).path("scriptId").asText());}
                else {
                    var req=Data.parse(raw);String method=req.path("method").asText();calls.add(method);
                    if(!method.equals("initialize") && !"fixture-session".equals(e.getRequestHeaders().getFirst("Mcp-Session-Id"))){e.sendResponseHeaders(403,-1);return;}
                    if(method.equals("notifications/initialized")){e.sendResponseHeaders(202,-1);return;}
                    Object result=switch(method){
                        case "initialize"->{e.getResponseHeaders().set("Mcp-Session-Id","fixture-session"); yield Map.of("protocolVersion","2025-06-18");}
                        case "tools/list"->Map.of("tools",List.of(Map.of("name","read_limits")));
                        default->Map.of("structuredContent",Map.of("percent",30));
                    };
                    body=Data.json(Map.of("jsonrpc","2.0","id",req.path("id").asInt(),"result",result));
                    if(method.equals("tools/call")){ct="text/event-stream";body="event: message\ndata: "+body+"\n\n";}
                }
                var bytes=body.getBytes(StandardCharsets.UTF_8);e.getResponseHeaders().set("Content-Type",ct);
                e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);
            }
        });
        server.start();
        try{
            var origin=URI.create("https://127.0.0.1:"+server.getAddress().getPort());
            var connection=new TrustedConnections.Endpoint(origin,List.of("/mcp","/api/limits","/kb","/script"),List.of("test-bank"),"svc-fixture");
            var client=new TrustedConnections(Map.of("demo",connection),HttpClient.newBuilder().sslContext(tls).build());
            var tools=new EnterpriseTools(client);var c=new IntelligenceService.Caller("test-bank","alice",Set.of("research"),"web");
            var mcp=Data.parse("{\"kind\":\"MCP\",\"connection\":\"demo\",\"path\":\"/mcp\",\"operation\":\"read_limits\"}");
            assertThat(tools.execute(mcp,c,Map.of(),"stable-id",4)).contains("30");
            assertThat(calls).containsExactly("initialize","notifications/initialized","tools/list","tools/call","close");
            var api=ApiSchema.resolve(Data.parse("""
                    {"kind":"API","connection":"demo","operation":"limits","openapiDocument":{"paths":{"/api/limits":{"get":
                    {"operationId":"limits","parameters":[{"name":"currency","in":"query","required":true,"schema":{"type":"string"}}]}}}}}
                    """));
            assertThat(api.at("/inputSchema/required/0").asText()).isEqualTo("currency");
            assertThat(tools.execute(api,c,Map.of("currency","CNY"),"stable-api",4)).contains("30");
            var kb=Data.parse("{\"provider\":\"CUSTOM\",\"connection\":\"demo\",\"path\":\"/kb\"}");
            assertThat(new KnowledgeSearch(client,org.mockito.Mockito.mock(cn.ledgerlens.observability.BizLogger.class)).search(Map.of("test",kb),List.of("test"),c,"限额",List.of())).extracting(KnowledgeSearch.Hit::source).containsExactly("D-01");
            var script=Data.parse("{\"kind\":\"SCRIPT\",\"connection\":\"demo\",\"path\":\"/script\",\"operation\":\"review_check\"}");
            assertThat(tools.execute(script,c,Map.of(),"stable-script",4)).contains("checked");
            assertThat(calls).contains("review_check");
            assertThatThrownBy(()->client.send("demo","/unknown",c,"GET",Map.of(),Map.of(),Duration.ofSeconds(1))).hasMessageContaining("403");
        }finally{server.stop(0);}
    }
}

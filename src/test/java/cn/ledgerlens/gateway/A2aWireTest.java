package cn.ledgerlens.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class A2aWireTest {
    @Test void externalArtifactsBecomeTextAndStatusEvents() throws Exception {
        var json=new ObjectMapper();
        var source=Map.of("type","TEXT_MESSAGE_CONTENT","messageId","a","delta","复核");
        var run=UUID.randomUUID();var thread=UUID.randomUUID();
        var reader=new A2aWire.Reader();
        var frames=reader.accept(json.valueToTree(A2aWire.rpc(8,A2aWire.update(run,thread,json.valueToTree(source)))));
        assertThat(frames).extracting(f->f.get("type")).containsExactly("RUN_STARTED","TEXT_MESSAGE_START","TEXT_MESSAGE_CONTENT");
        assertThat(frames.get(2)).containsEntry("delta","复核");
        var end=reader.accept(json.valueToTree(A2aWire.rpc(8,A2aWire.update(run,thread,json.valueToTree(Map.of("type","RUN_FINISHED"))))));
        assertThat(end).extracting(f->f.get("type")).contains("TEXT_MESSAGE_END","RUN_FINISHED");
        assertThat(reader.finished()).isTrue();
    }

    @Test void peerMayCorrectAnArtifactAndAskForInput(){
        var json=new ObjectMapper();var reader=new A2aWire.Reader();
        for(String text:List.of("A","AB")){
            var artifact=Map.of("artifactId","estimate","parts",List.of(Map.of("kind","text","text",text)));
            var frames=reader.accept(json.valueToTree(A2aWire.rpc(2,Map.of("kind","artifact-update","taskId","run","contextId","thread",
                    "append",false,"lastChunk",false,"artifact",artifact))));
            if(text.equals("AB"))assertThat(json.valueToTree(frames).findValue("content").asText()).isEqualTo("AB");
        }
        var status=Map.of("state","input-required","message",Map.of("kind","message","messageId","ask","parts",List.of(Map.of("kind","text","text","选择估值日"))));
        var finalEvents=reader.accept(json.valueToTree(A2aWire.rpc(2,Map.of("kind","status-update","status",status))));
        assertThat(finalEvents).anyMatch(f->"选择估值日".equals(f.get("delta")));
        assertThat(finalEvents.get(finalEvents.size()-1)).containsEntry("runId","run").containsEntry("threadId","thread");
    }
}

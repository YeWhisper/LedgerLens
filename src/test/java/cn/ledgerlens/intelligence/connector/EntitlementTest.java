package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.intelligence.Data;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 核对人员授权缓存的身份隔离，以及上游故障时只读请求的放行条件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class EntitlementTest {
    @Test void cachedDecisionsNeverMoveBetweenSubjects(){
        var wire=mock(TrustedConnections.class);
        when(wire.send(anyString(),anyString(),any(),anyString(),anyMap(),anyMap(),any()))
                .thenReturn(new TrustedConnections.Response(200,"{\"allowed\":true}",null))
                .thenReturn(new TrustedConnections.Response(200,"{\"allowed\":false}",null));
        var guard=new UserEntitlements(wire,new SimpleMeterRegistry(),"acl","/authorize","CLOSED");
        guard.check("bank","alice",Set.of("research"),"assistant");
        guard.check("bank","alice",Set.of("research"),"assistant");
        assertThatThrownBy(()->guard.check("bank","bob",Set.of("research"),"assistant")).isInstanceOf(ResponseStatusException.class);
        verify(wire,times(2)).send(anyString(),anyString(),any(),anyString(),anyMap(),anyMap(),any());
    }
    @Test void onlyReadOnlyCallsMayContinueDuringExplicitlyAllowedOutage(){
        var wire=mock(TrustedConnections.class);
        when(wire.send(anyString(),anyString(),any(),anyString(),anyMap(),anyMap(),any())).thenThrow(Data.unavailable("CONNECTOR_UNAVAILABLE"));
        var guard=new UserEntitlements(wire,new SimpleMeterRegistry(),"acl","/authorize","OPEN");
        guard.check("bank","alice",Set.of("research"),"assistant");
        assertThatThrownBy(()->guard.check("bank","alice",Set.of("research","transfer"),"assistant")).isInstanceOf(ResponseStatusException.class);
        var closed=new UserEntitlements(wire,new SimpleMeterRegistry(),"acl","/authorize","CLOSED");
        assertThatThrownBy(()->closed.check("bank","alice",Set.of("research"),"assistant")).isInstanceOf(ResponseStatusException.class);
    }
}

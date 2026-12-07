package cn.ledgerlens.flow.web;

import cn.ledgerlens.flow.FlowStore;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

/**
 * 提供流程进度、事件、暂停和恢复接口，按当前登录人的身份访问运行记录。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v1/flows/{id}")
class FlowControl {
    private final FlowStore store;

    FlowControl(FlowStore store) {
        this.store = store;
    }

    private String tenant(JwtAuthenticationToken jwt) {
        return jwt.getToken().getClaimAsString("tenant_id");
    }

    @GetMapping
    Map<String, Object> view(JwtAuthenticationToken jwt, @PathVariable UUID id) {
        return store.view(id, tenant(jwt), jwt.getName());
    }

    @GetMapping("/events")
    List<Map<String, Object>> events(JwtAuthenticationToken jwt, @PathVariable UUID id,
        @RequestParam(defaultValue = "0") long after) {
        return store.events(id, tenant(jwt), jwt.getName(), after);
    }

    @PostMapping("/pause")
    void pause(JwtAuthenticationToken jwt, @PathVariable UUID id) {
        store.control(id, tenant(jwt), jwt.getName(), false);
    }

    @PostMapping("/resume")
    void resume(JwtAuthenticationToken jwt, @PathVariable UUID id) {
        store.control(id, tenant(jwt), jwt.getName(), true);
    }
}

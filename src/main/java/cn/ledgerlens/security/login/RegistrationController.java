package cn.ledgerlens.security.login;

import cn.ledgerlens.security.Identity;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 接收员工申请并为运营员提供待审核清单和审批入口。 */
@RestController
@Profile("accounts")
class RegistrationController {
    private final Registrations registrations;

    RegistrationController(Registrations registrations) {
        this.registrations = registrations;
    }

    @PostMapping(value = "/v1/session/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Receipt> apply(@RequestBody Applicant form, HttpServletRequest request) {
        UUID id = registrations.apply(form.username(), form.fullName(), form.password(), request.getRemoteAddr());
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(new Receipt(id));
    }

    @GetMapping("/v1/ops/registrations")
    ResponseEntity<List<RegistrationMapper.Application>> pending(JwtAuthenticationToken jwt,
        @RequestParam(required = false) String username) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(registrations.pending(Identity.from(jwt), username));
    }

    @PostMapping(value = "/v1/ops/registrations/{id}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> decide(JwtAuthenticationToken jwt, @PathVariable UUID id, @RequestBody Decision form) {
        registrations.decide(Identity.from(jwt), id, form.decision(), form.role());
        return ResponseEntity.noContent().build();
    }

    /** 自助申请只接受工号、姓名和新密码。 */
    record Applicant(String username, String fullName, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
        @Override
        public String toString() {
            return "Applicant[redacted]";
        }
    }

    /** 供员工与运营员线下核对的提交编号。 */
    record Receipt(UUID id) {}

    /** 运营员批准时指定岗位，驳回时不授予任何岗位。 */
    record Decision(String decision, String role) {}
}

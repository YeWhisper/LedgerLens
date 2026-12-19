package cn.ledgerlens.security.login;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 员工自助申请。由自管工作台确定租户，运营员线下核实本人后分配业务岗位。 */
@Service
@Profile("accounts")
class Registrations {
    private static final String TENANT = "local-desk";
    private static final int APPLICATIONS_PER_MINUTE = 10;
    private static final Pattern EMPLOYEE = Pattern.compile("[a-z0-9][a-z0-9._-]{1,47}");
    private static final Pattern NAME = Pattern.compile("[\\p{L}][\\p{L}\\p{M} .·’'-]{0,79}");
    private final RegistrationMapper applications;
    private final AccountSecurity security;
    private final AccountPasswords passwords;
    private final TransactionTemplate tx;

    Registrations(RegistrationMapper applications, AccountSecurity security,
        AccountPasswords passwords, TransactionTemplate tx) {
        this.applications = applications;
        this.security = security;
        this.passwords = passwords;
        this.tx = tx;
    }

    UUID apply(String employee, String fullName, String password, String source) {
        security.limit("register", source, APPLICATIONS_PER_MINUTE);
        String username = normalize(employee);
        String name = fullName == null ? "" : fullName.strip();
        if (!EMPLOYEE.matcher(username).matches() || !NAME.matcher(name).matches()) {
            throw Problem.bad("INVALID_APPLICANT");
        }
        String hash = passwords.newPassword(username, password);
        UUID id = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            if (applications.submit(id, TENANT, username, name, hash) == 0) {
                return;
            }
            // 先争用唯一工号，再用新语句查看并发审批已提交的账号，避免在审批后留下重复申请。
            if (applications.discardDuplicate(id) == 0) {
                security.audit(TENANT, "anonymous", "APPLIED", username, id, null);
            }
        });
        // 回执只标识本次提交。已注册或重复申请的工号返回相同结构，不泄露账号状态。
        return id;
    }

    List<RegistrationMapper.Application> pending(Identity operator, String username) {
        requireOperator(operator);
        String filter = normalize(username);
        if (!filter.isEmpty() && !EMPLOYEE.matcher(filter).matches()) {
            throw Problem.bad("INVALID_EMPLOYEE");
        }
        return applications.pending(operator.tenant(), filter.isEmpty() ? null : filter);
    }

    @Transactional(rollbackFor = Exception.class)
    public void decide(Identity operator, UUID id, String decision, String role) {
        requireOperator(operator);
        String tenant = operator.tenant();
        String username;
        if ("approve".equals(decision) && ("analyst".equals(role) || "reviewer".equals(role))) {
            username = applications.approve(tenant, id, role);
        } else if ("reject".equals(decision) && role == null) {
            username = applications.discard(tenant, id);
        } else {
            throw Problem.bad("INVALID_ACCOUNT_DECISION");
        }
        if (username == null || username.equals(operator.user())) {
            throw Problem.conflict("APPLICATION_UNAVAILABLE");
        }
        security.audit(tenant, operator.user(), role == null ? "REJECTED" : "APPROVED", username, id, role);
    }

    private static void requireOperator(Identity operator) {
        if (!operator.scopes().contains("ops")) {
            throw new Problem(HttpStatus.FORBIDDEN, "OPERATOR_REQUIRED");
        }
    }

    private static String normalize(String username) {
        return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
    }
}

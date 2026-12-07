package cn.ledgerlens.sandbox;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
/**
 * 核对沙箱实例名的隔离维度及允许进入工作区的文件名。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class SandboxWorkspaceTest {
    @Test void sandboxIdentitiesAndPathsAreScoped(){
        var a=new Identity("bank","alice",Set.of("sandbox"));var b=new Identity("other","alice",Set.of("sandbox"));
        var thread=UUID.randomUUID();
        assertThat(SandboxWorkspace.instanceName("app","image",a,thread)).isNotEqualTo(SandboxWorkspace.instanceName("app","image",b,thread));
        assertThatThrownBy(()->SandboxFiles.name("..\\\\settings.xml")).isInstanceOf(Problem.class);
    }
}

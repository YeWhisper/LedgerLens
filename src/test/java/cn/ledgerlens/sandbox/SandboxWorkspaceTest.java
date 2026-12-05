package cn.ledgerlens.sandbox;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class SandboxWorkspaceTest {
    @Test void sandboxIdentitiesAndPathsAreScoped(){
        var a=new Identity("bank","alice",Set.of("sandbox"));var b=new Identity("other","alice",Set.of("sandbox"));
        var thread=UUID.randomUUID();
        assertThat(SandboxWorkspace.instanceName("app","image",a,thread)).isNotEqualTo(SandboxWorkspace.instanceName("app","image",b,thread));
        assertThatThrownBy(()->SandboxFiles.name("..\\\\settings.xml")).isInstanceOf(Problem.class);
    }
}

package cn.ledgerlens.architecture;

import cn.ledgerlens.LedgerLens;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.spi.ToolProvider;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModuleBoundariesTest {
    @Test void businessModulesHaveNoCircularDependencies() throws Exception {
        Path classes = Path.of(LedgerLens.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var output = new StringWriter();
        var writer = new PrintWriter(output);
        var jdeps = ToolProvider.findFirst("jdeps").orElseThrow();
        assertEquals(0, jdeps.run(writer, writer, "--ignore-missing-deps", "-verbose:package",
                "-filter:none", classes.toString()), output::toString);

        // jdeps 查看实际编译后的引用。只比较本应用的包，忽略模块内的自引用。
        var internal = Pattern.compile("^\\s*(cn\\.ledgerlens(?:\\.\\w+)*)\\s+->\\s+(cn\\.ledgerlens(?:\\.\\w+)*)\\s+.*$");
        Map<String, Set<String>> dependencies = new HashMap<>();
        output.toString().lines().map(internal::matcher).filter(m -> m.matches()).forEach(m -> {
            String from = m.group(1), to = m.group(2);
            dependencies.computeIfAbsent(to, k -> new HashSet<>());
            if (!from.equals(to)) dependencies.computeIfAbsent(from, k -> new HashSet<>()).add(to);
        });
        assertTrue(dependencies.containsKey("cn.ledgerlens.gateway"), "Gateway dependency data is missing");
        while (!dependencies.isEmpty()) {
            var leaves = dependencies.keySet().stream().filter(k -> dependencies.get(k).isEmpty()).toList();
            assertFalse(leaves.isEmpty(), () -> "Circular package dependencies: " + dependencies);
            leaves.forEach(dependencies::remove);
            dependencies.values().forEach(edges -> edges.removeAll(leaves));
        }
    }
}

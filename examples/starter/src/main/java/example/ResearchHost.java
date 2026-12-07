package example;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 演示已有 Spring Boot 应用如何启用 LedgerLens Starter 并保留自己的业务入口。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@SpringBootApplication
@RestController
public class ResearchHost {
    public static void main(String[] args) {
        SpringApplication.run(ResearchHost.class, args);
    }

    @Bean
    SecurityFilterChain hostSecurity(HttpSecurity http) throws Exception {
        // Starter 优先匹配工作台接口，宿主在这里决定自己的哪些接口可以公开。
        return http.csrf(csrf -> csrf.ignoringRequestMatchers("/v2/host/size"))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/v2/host/ping", "/v2/host/size").permitAll()
                .anyRequest().denyAll())
            .build();
    }

    @PostMapping("/v2/host/size")
    public int size(@RequestBody String value) {
        return value.length();
    }

    @GetMapping("/v2/host/ping")
    public String ping() {
        return "host-ready";
    }
}

package example;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

@SpringBootApplication
@RestController
public class ResearchHost {
    public static void main(String[] args){SpringApplication.run(ResearchHost.class,args);}
    @org.springframework.context.annotation.Bean
    org.springframework.security.web.SecurityFilterChain hostSecurity(org.springframework.security.config.annotation.web.builders.HttpSecurity http) throws Exception {
        return http.csrf(c->c.ignoringRequestMatchers("/v2/host/size")).authorizeHttpRequests(a->a.requestMatchers("/v2/host/ping","/v2/host/size").permitAll().anyRequest().denyAll()).build();
    }
    @PostMapping("/v2/host/size") public int size(@RequestBody String value){return value.length();}
    @GetMapping("/v2/host/ping") public String ping(){return "host-ready";}
}

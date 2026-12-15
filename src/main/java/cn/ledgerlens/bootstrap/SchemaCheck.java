package cn.ledgerlens.bootstrap;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 在服务启动时检查关键表和列是否可读取，尽早发现遗漏的数据库迁移。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Configuration
class SchemaCheck {
    @Bean
    ApplicationRunner checkSchema(SchemaMapper mapper) {
        return args -> mapper.check();
    }
}

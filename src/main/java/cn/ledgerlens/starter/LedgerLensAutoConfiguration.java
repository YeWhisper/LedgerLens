package cn.ledgerlens.starter;

import cn.ledgerlens.LedgerLens;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 由宿主显式启用。复用同一套队列、事务和鉴权，不启动第二个 Web 服务器。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "ledger.starter", name = "enabled", havingValue = "true")
@EnableScheduling
@ComponentScan(basePackageClasses = LedgerLens.class,
    excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
        classes = {LedgerLens.class, LedgerLensAutoConfiguration.class}))
public class LedgerLensAutoConfiguration {
}

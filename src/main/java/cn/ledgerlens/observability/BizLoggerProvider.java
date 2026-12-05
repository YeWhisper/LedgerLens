package cn.ledgerlens.observability;

/** SPI：金融机构可增加日志中心、审计库或指标适配器，无需修改执行引擎。 */
@FunctionalInterface
public interface BizLoggerProvider {
    void accept(BizEvent event);
}

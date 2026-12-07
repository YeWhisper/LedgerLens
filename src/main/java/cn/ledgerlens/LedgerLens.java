package cn.ledgerlens;

import cn.ledgerlens.bootstrap.DatabaseMigration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 启动投研复核工作台；以 migrate 参数启动时，单独执行数据库迁移。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@SpringBootApplication
@EnableScheduling
public class LedgerLens {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("migrate")) {
            DatabaseMigration.run();
            return;
        }
        SpringApplication.run(LedgerLens.class, args);
    }

}

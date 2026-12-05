package cn.ledgerlens;

import cn.ledgerlens.bootstrap.DatabaseMigration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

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

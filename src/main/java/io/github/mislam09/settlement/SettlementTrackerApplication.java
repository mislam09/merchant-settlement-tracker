package io.github.mislam09.settlement;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SettlementTrackerApplication {

    public static void main(String[] args) {
        SpringApplication.run(SettlementTrackerApplication.class, args);
    }
}

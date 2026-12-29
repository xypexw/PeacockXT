package com.github.peacockxt;

import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Slf4j
public class PeacockXtApplication {

    public static void main(String[] args) {
        SpringApplication.run(PeacockXtApplication.class, args);
        LoggingStandard.APP_STARTED
                .apply(log.atInfo(), Outcome.SUCCESS)
                .log("Application started");
    }

}

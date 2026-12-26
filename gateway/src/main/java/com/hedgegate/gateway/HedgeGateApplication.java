package com.hedgegate.gateway;

import com.hedgegate.gateway.config.HedgeGateProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(HedgeGateProperties.class)
public class HedgeGateApplication {

    public static void main(String[] args) {
        SpringApplication.run(HedgeGateApplication.class, args);
    }
}

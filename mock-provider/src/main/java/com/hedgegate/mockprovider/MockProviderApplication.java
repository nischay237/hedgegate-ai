package com.hedgegate.mockprovider;

import com.hedgegate.mockprovider.config.MockProviderProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(MockProviderProperties.class)
public class MockProviderApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockProviderApplication.class, args);
    }
}

package com.agentos;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class AgentOsApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentOsApplication.class, args);
    }
}

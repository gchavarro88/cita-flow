package com.evolthia.citaflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class CitaFlowApplication {
    public static void main(String[] args) {
        SpringApplication.run(CitaFlowApplication.class, args);
    }
}

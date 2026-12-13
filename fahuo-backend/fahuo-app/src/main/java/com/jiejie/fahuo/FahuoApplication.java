package com.jiejie.fahuo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.jiejie.fahuo")
@EnableScheduling
public class FahuoApplication {

    public static void main(String[] args) {
        SpringApplication.run(FahuoApplication.class, args);
    }
}

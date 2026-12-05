package br.dev.pedro.pixdemo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class PixDemoApplication {
    public static void main(String[] args) {
        SpringApplication.run(PixDemoApplication.class, args);
    }
}

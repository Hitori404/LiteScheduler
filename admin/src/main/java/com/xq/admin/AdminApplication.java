package com.xq.admin;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@RestController
public class AdminApplication {
    @Value("${console.project:}")
    private String project;

    public static void main(String[] args) {
        SpringApplication.run(AdminApplication.class, args);
    }

    @GetMapping("/api/admin/ready")
    Map<String, Boolean> ready() {
        return Map.of("ready", true, "testProject", "litescheduler-it".equals(project));
    }
}

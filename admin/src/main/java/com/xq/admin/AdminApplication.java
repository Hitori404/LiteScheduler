package com.xq.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 管理端启动入口，托管前端页面并提供独立于调度集群的就绪检查。 */
@SpringBootApplication
@RestController
public class AdminApplication {
    private final boolean testProject;

    /** 固定本次启动的项目身份，避免误将演示环境作为测试环境。 */
    public AdminApplication(@Value("${console.project:}") String project) {
        this.testProject = "litescheduler-it".equals(project);
    }

    /** 管理端就绪标记与隔离测试标记，二者均为布尔值。 */
    record AdminReadiness(boolean ready, boolean testProject) {}

    /** 使用命令行参数启动管理端 Spring 应用。 */
    public static void main(String[] args) {
        SpringApplication.run(AdminApplication.class, args);
    }

    /** 仅报告管理端是否就绪和当前项目是否为隔离测试项目。 */
    @GetMapping("/api/admin/ready")
    AdminReadiness ready() {
        return new AdminReadiness(true, testProject);
    }
}

package com.xq.litescheduler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * LiteScheduler 的 Spring Boot 启动入口。
 */
@SpringBootApplication
public class LiteSchedulerApplication {

    /**
     * 启动应用并将命令行参数传给 Spring Boot，无返回值。
     *
     * @param args 启动应用时传入的命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(LiteSchedulerApplication.class, args);
    }

}

package com.xq.admin.cluster;

import com.xq.admin.common.TraceContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 仅在本机演示和隔离测试项目中监听停机脚本写入的进程标识。 */
@Component
class ConsoleShutdown {
    private final String project;

    ConsoleShutdown(@Value("${console.project:}") String project) {
        this.project = project;
    }

    /** 应用就绪后开始监听，只有标记中的进程编号与当前进程一致才停机。 */
    @EventListener(ApplicationReadyEvent.class)
    void listenForLocalStop() {
        if (!project.equals("litescheduler-console") && !project.equals("litescheduler-it")) {
            return;
        }
        Path marker = Path.of(".litescheduler", project + ".stop");
        String pid = Long.toString(ProcessHandle.current().pid());
        TraceContext.start(() -> {
            while (true) {
                try {
                    Thread.sleep(500);
                    if (Files.exists(marker) && pid.equals(Files.readString(marker).trim())) {
                        System.exit(0);
                    }
                } catch (IOException ignored) {
                    // stop.ps1 可能仍在写入停机标记，留到下一轮核对。
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }
}

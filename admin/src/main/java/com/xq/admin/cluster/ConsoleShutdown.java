package com.xq.admin.cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
class ConsoleShutdown {
    private final String project;

    ConsoleShutdown(@Value("${console.project:}") String project) {
        this.project = project;
    }

    @EventListener(ApplicationReadyEvent.class)
    void listenForLocalStop() {
        if (!project.equals("litescheduler-console") && !project.equals("litescheduler-it")) return;
        Path marker = Path.of(".litescheduler", project + ".stop");
        String pid = Long.toString(ProcessHandle.current().pid());
        Thread.startVirtualThread(() -> {
            while (true) {
                try {
                    Thread.sleep(500);
                    if (Files.exists(marker) && pid.equals(Files.readString(marker).trim())) {
                        System.exit(0);
                    }
                } catch (IOException ignored) {
                    // stop.ps1 may still be writing the marker.
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }
}

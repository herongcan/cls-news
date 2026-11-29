package com.herc.clsnews.web;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Component
public class AgentStreams {

    private final ExecutorService workers = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "agent-stream");
        t.setDaemon(true);
        return t;
    });

    private final ScheduledExecutorService pinger = Executors.newScheduledThreadPool(1, r -> {
        Thread t = new Thread(r, "agent-ping");
        t.setDaemon(true);
        return t;
    });

    public void submit(Runnable task) {
        workers.submit(task);
    }

    public ScheduledFuture<?> ping(Runnable beat) {
        return pinger.scheduleAtFixedRate(beat, 15, 15, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
        pinger.shutdownNow();
    }
}

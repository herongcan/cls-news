package com.herc.clsnews.web;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
public class AgentStreams {

    // 队列必须有界：无界队列会让第 9 个请求一直排着，等它被调度时 SSE 早就超时了，
    // 用户看到的是「转圈到死」而不是「稍后再试」。真正能跑的并发由 AgentGate 控
    private final ExecutorService workers = new ThreadPoolExecutor(
            8, 8, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "agent-stream");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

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

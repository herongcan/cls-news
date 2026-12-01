package com.herc.clsnews.agent;

import com.herc.clsnews.config.AppProps;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;

// 同时在跑的问答次数。日额度挡的是「一天总共花多少」，挡不住「一分钟内来 20 个」：
// 单个请求最多 4 轮模型调用，并发尖峰会先把上游打到 429，再让所有人的请求一起失败。
// 拿不到许可立刻拒绝而不是排队 —— 排队的结果是用户等到 SSE 超时才收到错误。
@Component
public class AgentGate {

    private final Semaphore permits;
    private final int limit;

    public AgentGate(AppProps props) {
        int n = props.getAgent().getMaxConcurrent();
        this.limit = n <= 0 ? 0 : Math.min(n, 64);
        this.permits = new Semaphore(limit, true);
    }

    public boolean tryEnter() {
        return limit == 0 || permits.tryAcquire();
    }

    public void leave() {
        if (limit > 0) {
            permits.release();
        }
    }

    public int inUse() {
        return limit == 0 ? 0 : limit - permits.availablePermits();
    }

    public int limit() {
        return limit;
    }
}

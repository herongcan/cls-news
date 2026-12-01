package com.herc.clsnews.agent;

import com.herc.clsnews.config.AppProps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGateTest {

    private static AppProps withLimit(int n) {
        AppProps p = new AppProps();
        p.getAgent().setMaxConcurrent(n);
        return p;
    }

    @Test
    @DisplayName("许可发完就拒绝，还回去才能再进")
    void blocksBeyondLimit() {
        AgentGate gate = new AgentGate(withLimit(1));

        assertThat(gate.tryEnter()).isTrue();
        assertThat(gate.tryEnter()).isFalse();
        assertThat(gate.inUse()).isEqualTo(1);

        gate.leave();
        assertThat(gate.tryEnter()).isTrue();
        assertThat(gate.inUse()).isEqualTo(1);
    }

    @Test
    @DisplayName("0 表示不限：既不放行失败也不记账")
    void zeroMeansUnlimited() {
        AgentGate gate = new AgentGate(withLimit(0));

        for (int i = 0; i < 100; i++) {
            assertThat(gate.tryEnter()).isTrue();
        }
        gate.leave();
        assertThat(gate.inUse()).isZero();
        assertThat(gate.limit()).isZero();
    }

    @Test
    @DisplayName("上限被夹到 64，防止配错一个数量级把上游打穿")
    void limitIsClamped() {
        assertThat(new AgentGate(withLimit(10_000)).limit()).isEqualTo(64);
        assertThat(new AgentGate(withLimit(-3)).limit()).isZero();
    }
}

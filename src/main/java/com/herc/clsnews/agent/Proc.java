package com.herc.clsnews.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class Proc {

    public interface Sink {
        void step(Step s);

        default void delta(String chunk) {
        }

    }

    public static final Sink NOOP = new Sink() {
        @Override
        public void step(Step s) {
        }
    };

    private final List<Step> steps = new ArrayList<>(8);
    private final Sink sink;

    public Proc(Sink sink) {
        this.sink = sink == null ? NOOP : sink;
    }

    public Proc add(Step s) {
        steps.add(s);
        push(s);
        return this;
    }

    public List<Step> list() {
        return Collections.unmodifiableList(steps);
    }

    public void delta(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        try {
            sink.delta(chunk);
        } catch (Exception ignored) {
            // 见上
        }
    }

    private void push(Step s) {
        try {
            sink.step(s);
        } catch (Exception ignored) {
            // 见类注释：连接断了是传输层的事，不能连带把这次生成废掉
        }
    }
}

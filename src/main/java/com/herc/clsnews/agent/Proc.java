package com.herc.clsnews.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一次生成的过程记录器：一边攒成列表（落库 / 随结果返回），一边往外推（SSE）。
 *
 * <p><b>为什么不是"返回 List 然后自己推"</b>：步骤散在 {@link AgentResearchService#ask} 的分支里，每个分支各自 add 一次。若推送要由调用方补，就得在每处再写一行
 * 「如果有人在听，把刚才那行推出去」—— 漏一处就是界面上少一行，而且漏了不会报错。
 * 收在一个对象里，加步骤的人只写 {@code proc.add(...)}，推不推由构造时给的口决定。
 *
 * <p><b>推送失败绝不打断生成。</b>客户端关掉页面时 {@code SseEmitter.send} 会抛，
 * 而那一刻模型可能已经算到一半、钱已经花出去了。让一个断开的连接把这次生成带崩，
 * 结果是「付了钱、什么都没存下来、下次还得再付一次」。所以 sink 的异常在这里一律吞掉，
 * 由传输层自己标记连接已断。
 *
 * <p><b>同步路径就传 {@link #NOOP}</b>：{@code /api/agent/research} 仍然是"等模型出结果再一次性返回"，
 * 它要的只是这份列表，不需要推。
 */
public final class Proc {

    /** 往外推的口。传输层实现它（SSE emitter / 什么也不做）。 */
    public interface Sink {
        void step(Step s);

        /**
         * 推一段<b>正文</b>增量（模型正在解答的那段话）。
         *
         * <p>过程（step）是「一步完成后的快照」，正文是「进行中的增量」——
         * 前者只有几行，后者会被回调上百次，所以不混进同一个口子。
         * 默认空实现，同步路径不受影响。
         */
        default void delta(String chunk) {
        }

    }

    /** 同步路径用：只攒列表，不推。 */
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

    /** 追加一行并推送。 */
    public Proc add(Step s) {
        steps.add(s);
        push(s);
        return this;
    }

    /** 落库与返回值用这份。不可变，避免调用方误改已经推出去的东西。 */
    public List<Step> list() {
        return Collections.unmodifiableList(steps);
    }

    /**
     * 把一段正文增量透传给 sink。
     *
     * <p>增量<b>不进 steps 列表</b>：列表里每行是一个已完成步骤，而增量会被回调上百次。
     * 落库的仍是由调用方攒全后的正文（{@code answer_json}）。
     *
     * <p>吞异常：断线不该让一次已经花过钱的生成作废。
     */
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

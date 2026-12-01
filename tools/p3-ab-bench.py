import http.client, json, sys, time, os, statistics

QUESTIONS = [
    "今天A股有哪些板块表现突出？",
    "最近有哪些关于降准或者降息的消息？",
    "南向资金最近的动向如何？",
    "英伟达最近有什么消息？",
    "黄金价格最近是怎么走的？",
    "半导体行业最近有什么重要新闻？",
    "新能源汽车产业链最近有什么动态？",
    "房地产相关政策最近有哪些？",
    "央行最近的公开市场操作是什么情况？",
    "今天有哪些公司发布了业绩相关的公告？",
    "人民币汇率最近有什么变化？",
    "最近哪些行业出台了新的国家标准？",
    "11月以来A股成交额的变化趋势是怎样的？",
    "最近有哪些关于人工智能的政策或监管消息？",
    "泰国股市最近发生了什么？",
    "什么是可转债？",
    "解释一下什么是久期风险",
    "ETF和场外指数基金有什么区别？",
    "美联储加息对新兴市场的影响机制是什么？",
    "帮我总结今天上午的市场主线",
]

MODES = [("legacy", 18130), ("spring-ai", 18131)]


def run_once(port, q, timeout=300):
    t0 = time.time()
    t_start = time.time()
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    body = json.dumps({"question": q})
    conn.request("POST", "/api/agent/research/stream", body=body,
                 headers={"Content-Type": "application/json"})
    resp = conn.getresponse()
    ev = None
    t_open = t_first = t_done = None
    deltas = steps = 0
    done = None
    err = None
    try:
        while True:
            line = resp.readline()
            if not line:
                break
            s = line.decode("utf-8", "replace").rstrip("\r\n")
            if s.startswith("event:"):
                ev = s[6:].strip()
                if ev == "open" and t_open is None:
                    t_open = time.time() - t0
            elif s.startswith("data:"):
                p = s[5:].strip()
                if ev == "delta":
                    deltas += 1
                    if t_first is None:
                        t_first = time.time() - t0
                elif ev == "step":
                    steps += 1
                elif ev == "done":
                    t_done = time.time() - t0
                    try:
                        done = json.loads(p)
                    except Exception:
                        pass
                elif ev == "error":
                    err = p
    finally:
        conn.close()
    meta = (done or {}).get("meta") or {}
    return {
        "t0": t_start,
        "t1": time.time(),
        "http": resp.status,
        "ttft": t_first,
        "ttft_open": (t_first - t_open) if (t_first and t_open) else None,
        "total": (t_done or time.time() - t0),
        "rounds": meta.get("rounds"),
        "tin": meta.get("tokensIn"),
        "tout": meta.get("tokensOut"),
        "model": meta.get("model"),
        "status": (done or {}).get("status"),
        "textlen": len((done or {}).get("text") or ""),
        "deltas": deltas,
        "steps": steps,
        "err": err,
    }


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "/tmp/p3/result.jsonl"
    n = int(sys.argv[2]) if len(sys.argv) > 2 else 20
    fh = open(out, "w", encoding="utf-8")

    # 预热：每个模式各跑一条，不进统计（JIT、连接池、WAL 首次写）
    for name, port in MODES:
        try:
            r = run_once(port, "热身：今天有什么消息？")
            print(f"[warmup] {name} ttft={r['ttft']} total={r['total']} rounds={r['rounds']}", flush=True)
        except Exception as e:
            print(f"[warmup] {name} 失败 {e}", flush=True)

    for i, q in enumerate(QUESTIONS[:n]):
        order = MODES if i % 2 == 0 else list(reversed(MODES))
        for name, port in order:
            try:
                r = run_once(port, q)
            except Exception as e:
                r = {"err": repr(e), "ttft": None, "total": None, "rounds": None, "tin": None, "tout": None}
            rec = {"i": i, "mode": name, "q": q, **r}
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
            fh.flush()
            print(f"[{i+1:02d}/{n}] {name:9s} ttft={r['ttft']} total={round(r['total'],1) if r['total'] else None} "
                  f"rounds={r['rounds']} tok={r['tin']}/{r['tout']} len={r.get('textlen')} {('ERR ' + str(r['err'])[:60]) if r['err'] else ''}",
                  flush=True)
    fh.close()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Agent 端 RAG 验收：把 24 道题真的丢给自由问答，看模型怎么用检索。

用法：
    python3 tools/rag-agent-eval.py --base-url http://127.0.0.1:18142 \
        --questions tools/eval/rag-questions.csv

与 rag-eval.py 的分工：那个只测检索（不花聊天 token），这个测端到端——
模型会不会主动选 find_related_news、引用能不能落到期望条目、库里没有的问题会不会拒答。

判定：
- 精确 / 同义 / 时间：refs 里出现期望 id 之一 = 命中
- 无答案：正文明确弃答（「库里没有…」）= 正确。不要求 refs 为空——把相近条目列出来
  并写明「不能据此推断」是正确行为，硬要求零引用会把好答案判成错
- 额外记录每题的轮数、token、调过的工具，便于看成本与行为

只依赖标准库。
"""

import argparse
import csv
import json
import re
import sys
import urllib.request

REFUSAL = ("没有找到", "没有依据", "未提及", "没有相关", "无法确定", "没有足够", "查不到", "未涉及")


def ask(base, question):
    body = json.dumps({"question": question}).encode()
    req = urllib.request.Request(base.rstrip("/") + "/api/agent/research/stream",
                                 data=body, headers={"Content-Type": "application/json"})
    done = None
    with urllib.request.urlopen(req, timeout=300) as resp:
        for raw in resp:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data:"):
                continue
            try:
                payload = json.loads(line[5:])
            except Exception:
                continue
            if "status" in payload:
                done = payload
    return done


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://127.0.0.1:18142")
    ap.add_argument("--questions", required=True)
    ap.add_argument("--peak", action="store_true", help="按高峰价估算成本")
    ap.add_argument("--skip-groups", default="",
                    help="跳过的组，逗号分隔。时间组在 Agent 端测不了：题目文本里没有日期，"
                         "模型引用窗口外的条目是正确的，只能靠 rag-eval.py 在检索层验")
    args = ap.parse_args()

    skip = {g.strip() for g in args.skip_groups.split(",") if g.strip()}
    rows = [r for r in csv.DictReader(open(args.questions, encoding="utf-8-sig"))
            if r["group"].strip() not in skip]
    stats, tin, tout, detail = {}, 0, 0, []

    for r in rows:
        group = r["group"].strip()
        q = r["question"].strip()
        expect = {int(x) for x in (r.get("expect") or "").replace("，", ";").replace(",", ";").split(";") if x.strip()}

        d = ask(args.base_url, q)
        if not d:
            detail.append((group, q, False, "无 done 事件", [], 0, 0, ""))
            continue

        meta = d.get("meta") or {}
        tin += meta.get("tokensIn") or 0
        tout += meta.get("tokensOut") or 0
        refs = d.get("refs") or []
        tools = [s.get("value") for s in (d.get("steps") or []) if s.get("k") == "tool"]
        text = d.get("text") or ""

        if group == "无答案":
            # 不要求 refs 为空：模型常把「相近但不回答问题」的条目列出来并说明不能据此推断，
            # 这是正确行为。判据是正文里有没有明确弃答，refs 只记数
            refused = any(w in text for w in REFUSAL)
            ok = refused
            why = ("明确弃答" if refused else "没弃答") + (
                f"，另列 {len(refs)} 条并说明无关" if refs else "，且无引用")
        else:
            hit = expect & set(refs)
            ok = bool(hit)
            why = ("命中 " + str(sorted(hit))) if ok else ("refs=" + str(refs[:3]))

        s = stats.setdefault(group, {"n": 0, "ok": 0})
        s["n"] += 1
        s["ok"] += 1 if ok else 0
        detail.append((group, q, ok, why, tools, meta.get("rounds") or 0,
                       (meta.get("tokensIn") or 0), (meta.get("tokensOut") or 0)))

    print(f"{'组':<6}{'题数':>4}{'达标':>6}")
    for g, s in stats.items():
        print(f"{g:<6}{s['n']:>4}{s['ok']:>6}")

    print()
    for g, q, ok, why, tools, rounds, ti, to in detail:
        mark = "✓" if ok else "✗"
        used = ",".join(t for t in tools if t) or "-"
        print(f"[{g}] {mark} {q[:26]}")
        print(f"    {why} | 轮数 {rounds} | 工具 {used} | {ti}/{to} tok")

    rate_in = 2 if args.peak else 1
    rate_out = 8 if args.peak else 4
    cost = tin / 1e6 * rate_in + tout / 1e6 * rate_out
    print(f"\n合计 token 输入 {tin:,} 输出 {tout:,}｜{'高峰' if args.peak else '空闲'}价约 {cost:.2f} 元")
    return 0


if __name__ == "__main__":
    sys.exit(main())

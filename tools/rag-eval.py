#!/usr/bin/env python3
"""RAG 检索验收：同一批题分别走 keyword 与 hybrid，按组比较命中。

用法：
    python3 tools/rag-eval.py --base-url http://127.0.0.1:18142 \
        --questions tools/eval/rag-questions.csv

题目 CSV 列：group,question,expect,from,to
    group    同义 / 精确 / 时间 / 无答案
    expect   期望命中的 news id，多个用分号分隔；无答案组留空
    from/to  可选，yyyy-MM-dd

判定口径：
- 命中 = 期望 id 出现在前 5 条里（hit@5）。无答案组反过来看「返回了几条」。
- 时间组额外检查有没有越界条目（返回条目的 publishTime 落在窗口外）。
- 只调检索接口，不花聊天 token。

只依赖标准库。
"""

import argparse
import csv
import json
import os
import sys
import urllib.parse
import urllib.request

TOP_K = 5


def call(base, q, mode, date_from, date_to, token=""):
    params = {"q": q, "mode": mode, "limit": str(TOP_K)}
    if date_from:
        params["from"] = date_from
    if date_to:
        params["to"] = date_to
    url = base.rstrip("/") + "/api/rag/search?" + urllib.parse.urlencode(params)
    headers = {"Accept": "application/json"}
    # 线上 /api/rag/** 对匿名与只读角色一律拒绝，评测必须带 rw 令牌
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.load(resp)


def ids_of(payload):
    return [it["id"] for it in payload.get("items") or []]


def ranks(ids, expect):
    out = {}
    for i in ids:
        if i in expect:
            out[i] = ids.index(i) + 1
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://127.0.0.1:18142")
    ap.add_argument("--questions", required=True)
    ap.add_argument("--verbose", action="store_true")
    ap.add_argument("--token", default=os.environ.get("RAG_EVAL_TOKEN", ""),
                    help="Bearer 令牌；线上必须给，本地关认证时可空")
    ap.add_argument("--with-vector", action="store_true",
                    help="额外跑一次 mode=vector，输出原始余弦相似度（判 min-score 用）")
    args = ap.parse_args()

    # utf-8-sig：题目 CSV 是手工编辑的，Excel/Numbers 存盘会带 BOM
    rows = list(csv.DictReader(open(args.questions, encoding="utf-8-sig")))
    stats = {}
    detail = []
    noise = []   # 无答案题的向量首位分：阈值必须高于它们的上界，否则全被当成依据
    solid = []   # 有答案题里期望条目的最低向量分：阈值必须低于它们的下界，否则真答案被剔

    for r in rows:
        group = r["group"].strip()
        q = r["question"].strip()
        expect = [int(x) for x in (r.get("expect") or "").replace("，", ";").replace(",", ";").split(";") if x.strip()]
        date_from = (r.get("from") or "").strip() or None
        date_to = (r.get("to") or "").strip() or None

        kw = call(args.base_url, q, "keyword", date_from, date_to, args.token)
        hy = call(args.base_url, q, "hybrid", date_from, date_to, args.token)
        kw_ids, hy_ids = ids_of(kw), ids_of(hy)

        vec = call(args.base_url, q, "vector", date_from, date_to, args.token) if args.with_vector else None
        vec_top = round((vec.get("items") or [{}])[0].get("score", 0), 3) if (vec and vec.get("items")) else 0.0
        # vector 模式下的 item.score 就是原始余弦，不含 RRF；取期望条目里的最低分即为「正确命中的下限」
        vec_expect = [it["score"] for it in (vec or {}).get("items") or [] if it["id"] in set(expect)]

        if group == "无答案":
            kw_hit = len(kw_ids) == 0
            hy_hit = len(hy_ids) == 0
            oob = 0
        else:
            kw_hit = bool(ranks(kw_ids, set(expect)))
            hy_hit = bool(ranks(hy_ids, set(expect)))
            oob = 0
            if group == "时间":
                # 窗口外的条目一律算违规，与是否命中无关
                lo = date_from + "T00:00:00" if date_from else ""
                hi = date_to + "T23:59:59" if date_to else ""
                for it in (kw.get("items") or []) + (hy.get("items") or []):
                    t = it["publishTime"]
                    if (lo and t < lo) or (hi and t > hi):
                        oob += 1

        s = stats.setdefault(group, {"n": 0, "kw": 0, "hy": 0, "oob": 0})
        s["n"] += 1
        s["kw"] += 1 if kw_hit else 0
        s["hy"] += 1 if hy_hit else 0
        s["oob"] += oob
        if vec is not None:
            if group == "无答案":
                if vec_top:
                    noise.append((q, vec_top))
            elif vec_expect:
                solid.append((q, round(min(vec_expect), 3)))
        detail.append((group, q, kw_ids, hy_ids, kw_hit, hy_hit, oob,
                       kw.get("degraded"), kw.get("note"), vec_top))

    print(f"{'组':<6}{'题数':>4}{'keyword 命中':>12}{'hybrid 命中':>12}{'时间越界':>8}")
    for g, s in stats.items():
        print(f"{g:<6}{s['n']:>4}{s['kw']:>12}{s['hy']:>12}{s['oob']:>8}")

    if args.with_vector:
        print()
        if noise:
            lo = min(v for _, v in noise)
            hi = max(v for _, v in noise)
            print(f"无关题向量首位分：{lo:.3f} ~ {hi:.3f}（{len(noise)} 题）")
            for q, v in noise:
                print(f"    {v:.3f}  {q}")
        if solid:
            lo = min(v for _, v in solid)
            hi = max(v for _, v in solid)
            print(f"正确条目向量最低分：{lo:.3f} ~ {hi:.3f}（{len(solid)} 题）")
            for q, v in sorted(solid, key=lambda x: x[1]):
                print(f"    {v:.3f}  {q}")
        if noise and solid:
            gap = min(v for _, v in solid) - max(v for _, v in noise)
            print(f"可分性：{gap:+.3f}"
                  + ("（重叠，绝对阈值分不开）" if gap <= 0 else "（存在可用阈值区间）"))

    if args.verbose:
        print()
        for g, q, kw_ids, hy_ids, kh, hh, oob, deg, note, vt in detail:
            mark = "✓" if hh else "✗"
            print(f"[{g}] {mark} {q}")
            print(f"    kw={kw_ids}{'' if kh else ' (miss)'}  hy={hy_ids}{'' if hh else ' (miss)'}"
                  + (f"  oob={oob}" if oob else "")
                  + (f"  vecTop={vt:.3f}" if vt else "")
                  + (f"  degraded:{note}" if deg else ""))

    return 0


if __name__ == "__main__":
    sys.exit(main())

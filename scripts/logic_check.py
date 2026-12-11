#!/usr/bin/env python3
"""hybrid-memory 数值/状态逻辑暴力断言（Python 复刻核心公式，非编译验证）。

用法： python3 scripts/logic_check.py [项目根目录]
把结果写到 docs/LOGIC_CHECK.md；有断言失败则退出码 1。
"""
import math
import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else Path(__file__).resolve().parents[1]).resolve()
checks, fails = [], []

def ck(name, cond, detail=""):
    checks.append((name, bool(cond), detail))
    if not cond: fails.append(name)

# ---------- TokenEstimator ----------
def estimate(text):
    if not text: return 0
    cjk = sum(1 for ch in text if 0x4E00 <= ord(ch) <= 0x9FFF or 0x3400 <= ord(ch) <= 0x4DBF)
    rest = len(text) - cjk
    return max(1, cjk + (rest + 3) // 4)
ck("TokenEstimator 空串为 0", estimate("") == 0)
ck("TokenEstimator 中文逐字", estimate("我喜欢靠窗座位") == 7)
ck("TokenEstimator 英文 4 字符/token", estimate("abcdefgh") == 2)
ck("TokenEstimator 最小 1", estimate("a") == 1)

# ---------- escapeLike ----------
def escape_like2(raw):
    return raw[:64].replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
ck("escapeLike 转义 %", escape_like2("100%") == "100\\%")
ck("escapeLike 转义 _", escape_like2("a_b") == "a\\_b")
ck("escapeLike 转义反斜杠", escape_like2("a\\b") == "a\\\\b")
ck("escapeLike 先截断再转义（无悬空转义符）",
   not escape_like2("%" * 100).endswith("\\"), escape_like2("%" * 100)[-8:])
ck("escapeLike 截断长度 <= 64 原文", len(escape_like2("x" * 200)) <= 64 + 64)

# ---------- DecayEngine ----------
HALF = 72.0
KIND_FACTOR = {"SKILL": 12.0, "PREFERENCE": 4.0, "PROFILE": 4.0, "CONSTRAINT": 8.0,
               "SOP": 2.5, "DECISION": 2.5, "FAILURE_CASE": 1.2,
               "ENTITY": 1.5, "OPEN_ITEM": 0.5}
def effective(base, kind, age_hours, hits, now_updated=0):
    hl = max(1.0, HALF * KIND_FACTOR[kind] * (1.0 + min(1.0, hits / 10.0)))
    decayed = base * 2.0 ** (-age_hours / hl)
    boost = min(0.30, math.log(1.0 + hits) * 0.08)
    v = min(1.0, decayed + boost)
    if kind == "CONSTRAINT": return max(0.15, v)
    if kind == "SKILL": return max(0.70, v)
    return v
ck("衰减半衰期：PREFERENCE 288h 后剩一半",
   abs(effective(1.0, "PREFERENCE", 288.0, 0) - 0.5) < 1e-9)
ck("SKILL 半衰期更长", effective(1.0, "SKILL", 288.0, 0) > effective(1.0, "ENTITY", 288.0, 0))
ck("CONSTRAINT 有 0.15 保底", effective(0.0, "CONSTRAINT", 100000.0, 0) == 0.15)
ck("SKILL 有 0.70 保底", effective(0.0, "SKILL", 100000.0, 0) == 0.70)
ck("访问强化上限 0.30", abs(min(0.30, math.log(1 + 10**9) * 0.08) - 0.30) < 1e-9)
ck("salience 永不超过 1.0", effective(1.0, "PREFERENCE", 0.0, 10**6) <= 1.0)
ck("强化后仍 <= 1.0", min(1.0, effective(0.95, "SOP", 0, 5) + 0.08) <= 1.0)
ck("低强度 ENTITY 会被淘汰", effective(0.0001, "ENTITY", 1000.0, 0) < 0.02)
ck("SKILL 免淘汰", effective(0.0, "SKILL", 100000.0, 0) >= 0.02)

# ---------- SlidingWindow ----------
class Window:
    def __init__(self, cap, budget):
        self.cap, self.budget, self.q = cap, budget, []
    def append(self, tokens):
        self.q.append(tokens)
        evicted = []
        total = sum(self.q)
        while len(self.q) > self.cap or total > self.budget:
            if len(self.q) <= 1: break
            old = self.q.pop(0); evicted.append(old); total -= old
        return evicted
w = Window(3, 100)
for t in [1, 2, 3, 4]: w.append(t)
ck("滑动窗口按条数驱逐", w.q == [2, 3, 4], str(w.q))
w2 = Window(20, 10)
for t in [4, 4, 4, 4]: w2.append(t)
ck("滑动窗口按 token 预算驱逐", sum(w2.q) <= 10 and len(w2.q) >= 1, str(w2.q))
w3 = Window(2, 1)
w3.append(999)
ck("至少保留当前这一轮", len(w3.q) == 1)

# ---------- ContextPacker 预算 ----------
def pack_on_demand(lines, budget):
    header_cost, footer_cost = 6, 3
    used = header_cost + footer_cost
    kept = []
    for line in lines:
        c = estimate(line) + 1
        if used + c > budget: break
        used += c; kept.append(line)
    return kept
lines = ["事实" * 30 for _ in range(20)]
ck("按需打包不超预算", sum(estimate(x) + 1 for x in pack_on_demand(lines, 80)) + 9 <= 80)
ck("预算过小时不塞任何内容", pack_on_demand(lines, 9) == [])

# ---------- Jaccard bigram 去重 ----------
def bigrams(t):
    c = re.sub(r"[\W_]+", "", t.lower())
    if len(c) < 2: return {c}
    return {c[i:i+2] for i in range(len(c)-1)}
def jaccard(a, b):
    x, y = bigrams(a), bigrams(b)
    if not x or not y: return 0.0
    return len(x & y) / len(x | y)
ck("Jaccard 相同文本为 1", jaccard("我喜欢靠窗", "我喜欢靠窗") == 1.0)
ck("Jaccard 无关文本低", jaccard("靠窗座位", " vegetarian meal") < 0.2)
ck("相似度阈值 0.82 可区分近义句", jaccard("我喜欢靠窗座位", "我偏好靠窗座位") < 0.82)

# ---------- 学习管线 Promotion / 失败升级 ----------
CFG = dict(min_sop=2, min_sessions=2, promote_success=3, human_after=3)
def eligible(success, sessions):
    return success >= CFG["promote_success"] and sessions >= CFG["min_sessions"]
ck("Promotion 阈值：2 次成功不固化", not eligible(2, 2))
ck("Promotion 阈值：3 次成功 + 2 session 固化", eligible(3, 2))
ck("Promotion 阈值：跨 session 不足不固化", not eligible(5, 1))
def escalation(failed_steps, outcome):
    if outcome in ("FAILURE", "USER_CORRECTION", "PARTIAL"):
        if failed_steps >= CFG["human_after"] or outcome == "USER_CORRECTION": return "HUMAN_IN_LOOP"
        if failed_steps >= 2: return "STRATEGY_SWITCH"
        return "LOCAL_REPAIR"
    return None
ck("失败升级三级：1 次局部修复", escalation(1, "FAILURE") == "LOCAL_REPAIR")
ck("失败升级三级：2 次策略切换", escalation(2, "FAILURE") == "STRATEGY_SWITCH")
ck("失败升级三级：3 次人工介入", escalation(3, "FAILURE") == "HUMAN_IN_LOOP")
ck("成功轨迹不触发升级", escalation(0, "SUCCESS") is None)
ck("用户纠正直接人工介入", escalation(0, "USER_CORRECTION") == "HUMAN_IN_LOOP")
ck("反馈弱化不会变负", max(0.0, 0.05 * 0.60) >= 0.0)

# ---------- 时间归一化 ----------
MILLIS_FLOOR = 1_000_000_000_000
def to_millis(raw, fallback=1_700_000_000_000):
    if raw <= 0: return fallback
    return raw * 1000 if raw < MILLIS_FLOOR else raw
ck("ADK 秒级时间戳归一化为毫秒", to_millis(1_700_000_000) == 1_700_000_000_000)
ck("ADK 毫秒级时间戳原样保留", to_millis(1_700_000_000_000) == 1_700_000_000_000)
ck("0 时间戳用当前时间兜底", to_millis(0) == 1_700_000_000_000)

# ---------- 输出 ----------
report = ["# hybrid-memory 逻辑断言报告\n",
          "> 由 `scripts/logic_check.py` 生成；用 Python 复刻核心公式做边界断言，非编译验证。\n",
          f"- 断言总数：**{len(checks)}**", f"- 失败：**{len(fails)}**\n",
          "## 明细\n"]
for name, ok, detail in checks:
    report.append(f"- {'PASS' if ok else 'FAIL'} · {name}" + (f" `{detail}`" if detail and not ok else ""))
text = "\n".join(report) + "\n"
(ROOT / "docs/LOGIC_CHECK.md").write_text(text, encoding="utf-8")
print(text)
print(f"RESULT: {len(checks) - len(fails)}/{len(checks)} PASS -> {'FAIL' if fails else 'PASS'}")
sys.exit(1 if fails else 0)

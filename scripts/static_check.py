#!/usr/bin/env python3
"""hybrid-memory 暴力静态检查（不编译，纯词法/结构/契约扫描）。

用法： python3 scripts/static_check.py [项目根目录]
退出码：有 ERROR 则 1，否则 0。同时把报告写到 docs/CHECK_REPORT.md。
"""
import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else Path(__file__).resolve().parents[1]).resolve()
KT = sorted((ROOT / "memory-core/src/main/kotlin").rglob("*.kt")) + \
     sorted((ROOT / "memory-adk/src/main/kotlin").rglob("*.kt")) + \
     sorted((ROOT / "examples").rglob("*.kt"))

errors, warnings, infos = [], [], []

def err(msg): errors.append(msg)
def warn(msg): warnings.append(msg)
def info(msg): infos.append(msg)

# ---------- 0. 基础 ----------
if not KT:
    err("没有找到 .kt 文件")
info(f"扫描 Kotlin 文件 {len(KT)} 个，总行数 {sum(len(f.read_text().splitlines()) for f in KT)}")

# ---------- 1. package 与路径一致性 ----------
for f in KT:
    text = f.read_text()
    m = re.search(r"^package\s+([\w.]+)", text, re.M)
    if not m:
        err(f"{f.relative_to(ROOT)}: 缺少 package 声明")
        continue
    pkg = m.group(1)
    if "/src/main/kotlin/" in str(f):
        expected = str(f).split("/src/main/kotlin/")[1].rsplit("/", 1)[0].replace("/", ".")
        if pkg != expected:
            err(f"{f.relative_to(ROOT)}: package={pkg} 与路径={expected} 不一致")

# ---------- 2. 词法级括号/引号配对 ----------
def check_balance(text, path):
    stack = []
    i, n = 0, len(text)
    state = "code"
    pairs = {")": "(", "]": "[", "}": "{"}
    line = 1
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if c == "\n":
            line += 1
        if state == "code":
            if c == "/" and nxt == "/":
                state = "line_comment"; i += 2; continue
            if c == "/" and nxt == "*":
                state = "block_comment"; i += 2; continue
            if c == '"':
                state = "string"; i += 1; continue
            if c == "'":
                state = "char"; i += 1; continue
            if c in "([{":
                stack.append((c, line))
            elif c in ")]}":
                if not stack or stack[-1][0] != pairs[c]:
                    err(f"{path}:{line}: 括号不匹配 '{c}'")
                    return
                stack.pop()
        elif state == "line_comment":
            if c == "\n": state = "code"
        elif state == "block_comment":
            if c == "*" and nxt == "/":
                state = "code"; i += 2; continue
        elif state == "string":
            if c == "\\": i += 2; continue
            if c == '"': state = "code"
        elif state == "char":
            if c == "\\": i += 2; continue
            if c == "'": state = "code"
        i += 1
    if stack:
        err(f"{path}: 未闭合括号 {stack[-3:]}")
    if state in ("string", "char", "block_comment"):
        err(f"{path}: 词法状态未结束 state={state}")

for f in KT:
    check_balance(f.read_text(), f.relative_to(ROOT))

# ---------- 3. 自建符号定义表 ----------
decl = set()
decl_re = re.compile(
    r"^\s*(?:@\w+(?:\([^)]*\))?\s*)*"
    r"(?:public\s+|internal\s+|private\s+)?"
    r"(?:data\s+|enum\s+|sealed\s+|abstract\s+|open\s+|final\s+)*"
    r"(class|object|interface|fun)\s+([\w]+)", re.M)
fun_re = re.compile(r"^\s*(?:public\s+|internal\s+|private\s+|protected\s+)?(?:suspend\s+)?fun\s+(?:[\w<>,.?]+\.)?([\w]+)\s*\(", re.M)
for f in KT:
    s = f.read_text()
    for m in decl_re.finditer(s):
        decl.add(m.group(2))
    for m in fun_re.finditer(s):
        decl.add(m.group(1))
# 顶层属性/常量
for f in KT:
    for m in re.finditer(r"^\s*(?:internal\s+|public\s+|private\s+)?(?:const\s+)?val\s+([\w]+)", f.read_text(), re.M):
        decl.add(m.group(1))
info(f"自建顶层符号 {len(decl)} 个")

for f in KT:
    for m in re.finditer(r"^import\s+(io\.yuanbao\.memory\.[\w.]+)", f.read_text(), re.M):
        name = m.group(1).split(".")[-1]
        if name not in decl:
            err(f"{f.relative_to(ROOT)}: import 的符号未定义 -> {m.group(1)}")

ALLOWED_IMPORT_PREFIX = (
    "android.", "androidx.", "com.google.", "io.reactivex.", "kotlinx.",
    "java.", "javax.", "org.json.", "kotlin.", "io.yuanbao.memory."
)
for f in KT:
    for m in re.finditer(r"^import\s+([\w.]+)", f.read_text(), re.M):
        imp = m.group(1)
        if not imp.startswith(ALLOWED_IMPORT_PREFIX):
            warn(f"{f.relative_to(ROOT)}: 非白名单 import {imp}")

# ---------- 4. data class 构造参数一致性 ----------
def extract_ctor_params(text, name):
    m = re.search(r"(?:data\s+)?class\s+" + re.escape(name) + r"\s*\(", text)
    if not m: return None
    i = m.end(); depth = 1; buf = []
    while i < len(text) and depth:
        c = text[i]
        if c == "(": depth += 1
        elif c == ")": depth -= 1
        if depth: buf.append(c)
        i += 1
    body = "".join(buf)
    # 参数之间可能夹 KDoc 注释或 @PrimaryKey 等注解，直接抓所有 val/var 声明，
    # 不依赖逗号前缀（否则会漏掉带注释/注解的参数）。
    return set(re.findall(r"\b(?:val|var)\s+([\w]+)\s*:", body))

def extract_named_args(text, start):
    i = start; depth = 1; buf = []
    while i < len(text) and depth:
        c = text[i]
        if c == "(": depth += 1
        elif c == ")": depth -= 1
        if depth: buf.append(c)
        i += 1
    body = "".join(buf)
    return set(re.findall(r"(?:^|,)\s*([\w]+)\s*=", body))

ctor_params = {}
for f in KT:
    s = f.read_text()
    for m in re.finditer(r"^\s*(?:data\s+)?class\s+([\w]+)\s*\(", s, re.M):
        p = extract_ctor_params(s, m.group(1))
        if p: ctor_params[m.group(1)] = p

ALL_KT_TEXT = {f: f.read_text() for f in KT}
for name, params in ctor_params.items():
    if not params: continue
    pat = re.compile(r"(?<![\w.])" + re.escape(name) + r"\s*\(")
    for f, s in ALL_KT_TEXT.items():
        for m in pat.finditer(s):
            args = extract_named_args(s, m.end())
            if not args: continue
            unknown = args - params
            if unknown:
                line = s.count("\n", 0, m.start()) + 1
                err(f"{f.relative_to(ROOT)}:{line}: {name}(...) 未知命名参数 {sorted(unknown)}")

# ---------- 5. Room @Query 参数绑定一致性 ----------
dao_files = [f for f in KT if f.name == "RoomDaos.kt"]
for f in dao_files:
    s = f.read_text()
    for q in re.finditer(r"@Query\s*\(", s):
        i = q.end(); depth = 1
        while i < len(s) and depth:
            if s[i] == "(": depth += 1
            elif s[i] == ")": depth -= 1
            i += 1
        sql = s[q.end():i-1]
        used = set(re.findall(r":(\w+)", sql))
        rest = s[i:]
        fn = re.search(r"suspend\s+fun\s+\w+\s*\(([^)]*)\)", rest)
        if not fn:
            err(f"{f.relative_to(ROOT)}: @Query 后找不到 suspend fun"); continue
        supplied = set(re.findall(r"\b(\w+)\s*:", fn.group(1)))
        missing = used - supplied
        if missing:
            line = s.count("\n", 0, q.start()) + 1
            err(f"{f.relative_to(ROOT)}:{line}: @Query 引用了未声明参数 {sorted(missing)}")

# ---------- 6. 高风险模式扫描 ----------
BANNED = [
    (r"setForceOverride\s*\(\s*true", "禁止 setForceOverride(true)", "ERROR"),
    (r"\.nextPageAsync\s*\(\s*\)", "应使用 getNextPageAsync()", "ERROR"),
    (r"as\s+List<Event>", "Session.events() 必须按 List<*> 防御解析", "ERROR"),
    (r"runBlocking\s*\(", "ADK 桥接禁止 runBlocking", "ERROR"),
    (r"\.blockingAwait\s*\(", "协程内禁止 blockingAwait", "ERROR"),
    (r"TODO\(", "残留 TODO()", "WARN"),
    (r"FIXME", "残留 FIXME", "WARN"),
    (r"\w+!!\.", "非空断言 !!", "WARN"),
]
for f in KT:
    s = f.read_text()
    # 去掉行注释，避免注释里的示例触发
    code = "\n".join(re.sub(r"//.*$", "", ln) for ln in s.splitlines())
    for pat, msg, level in BANNED:
        for m in re.finditer(pat, code):
            line = code.count("\n", 0, m.start()) + 1
            where = f"{f.relative_to(ROOT)}:{line} {msg}"
            (err if level == "ERROR" else warn)(where)

# 检查 InteractionDao 区域里没有 @Upsert
for f in dao_files:
    s = f.read_text()
    # 先剥离注释，避免「绝不能用 @Upsert」这类说明文字触发误报。
    code_only = re.sub(r"/\*[\s\S]*?\*/", "", s)
    code_only = re.sub(r"//.*$", "", code_only, flags=re.M)
    block = code_only.split("interface InteractionDao {")[1].split("interface FactDao {")[0]
    if "@Upsert" in block:
        err(f"{f.relative_to(ROOT)}: InteractionDao 禁止 @Upsert（会把 compacted 重置）")

# ---------- 7. Room 实体 / DAO / Database 一致性 ----------
db_file = ROOT / "memory-core/src/main/kotlin/io/yuanbao/memory/longterm/room/MemoryDatabase.kt"
db_text = db_file.read_text()
entities = set(re.findall(r"(\w+Entity)::class", db_text))
for e in entities:
    if not any(f"data class {e}" in p.read_text() or f"class {e}" in p.read_text()
               for p in (ROOT / "memory-core/src/main/kotlin").rglob("*.kt")):
        err(f"Database 引用了不存在的实体 {e}")
daos = set(re.findall(r"abstract fun \w+Dao\(\):\s*(\w+Dao)", db_text))
for dao_type in daos:
    if not any(f"interface {dao_type}" in p.read_text()
               for p in (ROOT / "memory-core/src/main/kotlin").rglob("*.kt")):
        err(f"Database 引用了不存在的 DAO {dao_type}")
info(f"Room 实体 {len(entities)} 个 / DAO 类型 {len(daos)} 个")

# ---------- 8. Gradle alias / catalog 一致性 ----------
catalog = (ROOT / "gradle/libs.versions.toml").read_text()
plugins = set(re.findall(r"^(\w[\w-]*)\s*=\s*\{", catalog, re.M))
libs = set(re.findall(r"^([a-zA-Z][\w-]*)\s*=\s*\{", catalog, re.M))
for f in sorted(ROOT.rglob("build.gradle.kts")):
    s = f.read_text()
    for m in re.finditer(r"alias\(libs\.plugins\.([\w.]+)\)", s):
        key = m.group(1).replace(".", "-")
        if key not in plugins:
            err(f"{f.relative_to(ROOT)}: 未声明的 plugin alias {m.group(1)}")
    for m in re.finditer(r"libs\.(?!plugins\.)([\w.]+)\)", s):
        key = m.group(1).replace(".", "-")
        if key not in libs and key not in plugins:
            warn(f"{f.relative_to(ROOT)}: 未声明的 library alias {m.group(1)}")

# ---------- 9. 门面闭环 ----------
iface = (ROOT / "memory-core/src/main/kotlin/io/yuanbao/memory/api/HybridMemory.kt").read_text()
impl = (ROOT / "memory-core/src/main/kotlin/io/yuanbao/memory/core/HybridMemoryImpl.kt").read_text()
iface_methods = set(re.findall(r"^\s*suspend fun (\w+)\s*\(", iface, re.M))
impl_overrides = set(re.findall(r"^\s*override suspend fun (\w+)\s*\(", impl, re.M))
for m in sorted(iface_methods - impl_overrides):
    err(f"HybridMemory 接口方法未在 Impl 实现: {m}")
info(f"门面接口方法 {len(iface_methods)} 个，Impl 覆盖 {len(impl_overrides)} 个")

# ADK 服务必须覆盖两个抽象方法
adk = (ROOT / "memory-adk/src/main/kotlin/io/yuanbao/memory/adk/AdkHybridMemoryService.kt").read_text()
for m in ("addSessionToMemory", "searchMemory"):
    if f"override fun {m}" not in adk:
        err(f"AdkHybridMemoryService 缺少 override {m}")

# ---------- 10. 学习管线闭环 ----------
learning_files = sorted((ROOT / "memory-core/src/main/kotlin/io/yuanbao/memory/learning").glob("*.kt"))
info(f"learning 包文件 {len(learning_files)} 个")
for token in ["ExperienceVerifier", "ExperienceLearner", "LearningEngine",
              "HeuristicExperienceVerifier", "HeuristicExperienceLearner"]:
    if not any(token in p.read_text() for p in KT):
        err(f"学习管线缺少 {token}")
if "learning" not in impl:
    err("HybridMemoryImpl 未装配学习引擎")

# ---------- 11. 跨包顶层函数调用必须 import ----------
# Kotlin 同包可直接用，跨包必须显式 import 或写全限定名；漏 import 只有编译器能发现，
# 这里用「自建符号 -> 定义包」映射提前拦住。
owner = {}
for f in KT:
    s = ALL_KT_TEXT[f]
    m = re.search(r"^package\s+([\w.]+)", s, re.M)
    if not m: continue
    pkg = m.group(1)
    for d in re.finditer(
        r"^\s*(?:public\s+|internal\s+|private\s+)?(?:suspend\s+)?fun\s+"
        r"(?:<[^>]+>\s*)?(?:[\w<>,.?]+\.)?([\w]+)\s*\(", s, re.M):
        owner.setdefault(d.group(1), pkg)
cross_funcs = {"toEntity", "toModel", "toTrajectory", "escapeLike",
               "rxSingle", "rxCompletable", "indexEntry",
               "asAdkMemoryService", "toMemoryEntry"}
for f in KT:
    s = ALL_KT_TEXT[f]
    m = re.search(r"^package\s+([\w.]+)", s, re.M)
    if not m: continue
    pkg = m.group(1)
    imports = set(re.findall(r"^import\s+([\w.]+)", s, re.M))
    for fn in cross_funcs:
        if owner.get(fn) == pkg: continue
        if not re.search(r"(?<![\w.])" + re.escape(fn) + r"\s*\(", s): continue
        fq = (owner.get(fn) or "?") + "." + fn
        if fq not in imports and not re.search(re.escape(fq) + r"\s*\(", s):
            err(f"{f.relative_to(ROOT)}: 跨包调用 {fn}(...) 缺少 import {fq}")
info(f"跨包顶层函数 {len(cross_funcs)} 个，import 完整性已校验")

# ---------- 报告 ----------
report = []
report.append("# hybrid-memory 暴力静态检查报告\n")
report.append("> 由 `scripts/static_check.py` 生成；**未做 Gradle / kotlinc 编译验证**。\n")
report.append(f"- Kotlin 文件：**{len(KT)}**")
report.append(f"- 自建顶层符号：**{len(decl)}**")
report.append("- 检查项：package/路径、词法括号、import 解析、构造参数、DAO 绑定、禁用模式、Room 实体、Gradle alias、门面闭环、学习闭环、跨包顶层函数 import 完整性")
report.append(f"- **ERROR：{len(errors)} ；WARN：{len(warnings)}**\n")
report.append("## ERROR\n")
report.extend([f"- {e}" for e in errors] or ["- 无"])
report.append("\n## WARN\n")
report.extend([f"- {w}" for w in warnings] or ["- 无"])
report.append("\n## INFO\n")
report.extend([f"- {i}" for i in infos] or ["- 无"])
out = "\n".join(report) + "\n"
(ROOT / "docs/CHECK_REPORT.md").write_text(out, encoding="utf-8")
print(out)
print(f"RESULT: ERROR={len(errors)} WARN={len(warnings)} -> {'FAIL' if errors else 'PASS'}")
sys.exit(1 if errors else 0)

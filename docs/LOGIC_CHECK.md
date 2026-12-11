# hybrid-memory 逻辑断言报告

> 由 `scripts/logic_check.py` 生成；用 Python 复刻核心公式做边界断言，非编译验证。

- 断言总数：**38**
- 失败：**0**

## 明细

- PASS · TokenEstimator 空串为 0
- PASS · TokenEstimator 中文逐字
- PASS · TokenEstimator 英文 4 字符/token
- PASS · TokenEstimator 最小 1
- PASS · escapeLike 转义 %
- PASS · escapeLike 转义 _
- PASS · escapeLike 转义反斜杠
- PASS · escapeLike 先截断再转义（无悬空转义符）
- PASS · escapeLike 截断长度 <= 64 原文
- PASS · 衰减半衰期：PREFERENCE 288h 后剩一半
- PASS · SKILL 半衰期更长
- PASS · CONSTRAINT 有 0.15 保底
- PASS · SKILL 有 0.70 保底
- PASS · 访问强化上限 0.30
- PASS · salience 永不超过 1.0
- PASS · 强化后仍 <= 1.0
- PASS · 低强度 ENTITY 会被淘汰
- PASS · SKILL 免淘汰
- PASS · 滑动窗口按条数驱逐
- PASS · 滑动窗口按 token 预算驱逐
- PASS · 至少保留当前这一轮
- PASS · 按需打包不超预算
- PASS · 预算过小时不塞任何内容
- PASS · Jaccard 相同文本为 1
- PASS · Jaccard 无关文本低
- PASS · 相似度阈值 0.82 可区分近义句
- PASS · Promotion 阈值：2 次成功不固化
- PASS · Promotion 阈值：3 次成功 + 2 session 固化
- PASS · Promotion 阈值：跨 session 不足不固化
- PASS · 失败升级三级：1 次局部修复
- PASS · 失败升级三级：2 次策略切换
- PASS · 失败升级三级：3 次人工介入
- PASS · 成功轨迹不触发升级
- PASS · 用户纠正直接人工介入
- PASS · 反馈弱化不会变负
- PASS · ADK 秒级时间戳归一化为毫秒
- PASS · ADK 毫秒级时间戳原样保留
- PASS · 0 时间戳用当前时间兜底

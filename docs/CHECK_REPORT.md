# hybrid-memory 暴力静态检查报告

> 由 `scripts/static_check.py` 生成；**未做 Gradle / kotlinc 编译验证**。

- Kotlin 文件：**27**
- 自建顶层符号：**530**
- 检查项：package/路径、词法括号、import 解析、构造参数、DAO 绑定、禁用模式、Room 实体、Gradle alias、门面闭环、学习闭环、跨包顶层函数 import 完整性
- **ERROR：0 ；WARN：0**

## ERROR

- 无

## WARN

- 无

## INFO

- 扫描 Kotlin 文件 27 个，总行数 3236
- 自建顶层符号 530 个
- Room 实体 7 个 / DAO 类型 7 个
- 门面接口方法 17 个，Impl 覆盖 17 个
- learning 包文件 4 个
- 跨包顶层函数 9 个，import 完整性已校验

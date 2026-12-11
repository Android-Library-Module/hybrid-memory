package io.yuanbao.memory.api

/**
 * Room 的 `LIKE '%' || :q || '%' ESCAPE '\'` 把用户输入做参数绑定，
 * 但 `%` / `_` 在 LIKE 里仍是通配符，必须转义，否则搜 "%" 会返回全表。
 */
fun escapeLike(raw: String): String = raw
    .take(64)                       // 先截断，避免生成悬空的转义符
    .replace("\\", "\\\\")
    .replace("%", "\\%")
    .replace("_", "\\_")

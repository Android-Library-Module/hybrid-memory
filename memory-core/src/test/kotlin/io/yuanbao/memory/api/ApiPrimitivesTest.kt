package io.yuanbao.memory.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯函数层：LIKE 转义、namespace 隔离、token 估算。 */
class ApiPrimitivesTest {

    @Test
    fun `LIKE 通配符与反斜杠被转义`() {
        assertEquals("100\\%\\_a\\\\b", escapeLike("100%_a\\b"))
        assertEquals("普通查询", escapeLike("普通查询"))
    }

    @Test
    fun `LIKE 转义先截断不会留下悬空反斜杠`() {
        val raw = "a".repeat(63) + "\\" + "b"
        val escaped = escapeLike(raw)
        assertEquals("转义后长度 = 63a + 双反斜杠", 65, escaped.length)
        assertTrue("转义结果必须收在双反斜杠上: $escaped", escaped.endsWith("\\\\"))
    }

    @Test
    fun `namespace 同租户稳定且不同租户隔离`() {
        val a = MemoryScope("app", "u1").namespace
        val b = MemoryScope("app", "u2").namespace
        assertEquals(a, MemoryScope("app", "u1").namespace)
        assertNotEquals(a, b)
        assertTrue(a.startsWith("hm_"))
        assertEquals(19, a.length)
    }

    @Test
    fun `factId 稳定且带作用域`() {
        val s1 = MemoryScope("app", "u1")
        val s2 = MemoryScope("app", "u2")
        assertEquals(Namespace.factId(s1, "preference:dark"), Namespace.factId(s1, "preference:dark"))
        assertNotEquals(Namespace.factId(s1, "preference:dark"), Namespace.factId(s2, "preference:dark"))
        assertTrue(Namespace.factId(s1, "preference:dark").startsWith("f_"))
    }

    @Test
    fun `slug 生成稳定可读片段`() {
        assertEquals("hello_world", Namespace.slug("Hello, World!"))
        assertEquals("general", Namespace.slug("!!!"))
        assertTrue(Namespace.slug("a".repeat(200)).length <= 48)
    }

    @Test
    fun `token 估算中英文分别计量`() {
        assertEquals(0, TokenEstimator.estimate(""))
        assertEquals(1, TokenEstimator.estimate("abcd"))
        assertEquals(2, TokenEstimator.estimate("abcdefgh"))
        assertEquals(2, TokenEstimator.estimate("你好"))
        assertEquals(3, TokenEstimator.estimate("你好abc"))
    }
}
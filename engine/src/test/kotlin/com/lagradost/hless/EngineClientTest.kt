package com.lagradost.hless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class EngineClientTest {
    private val client = OkHttpEngineClient("http://127.0.0.1:1", "t")

    @Test
    fun `an error without failure details keeps its status`() {
        val e = client.parseError(429, """{"error":"rate limited","detail":null,"failure":null}""")
        assertEquals(429, e.status)
        assertNull(e.code)
        assertEquals("rate limited", e.message)
        assertEquals("engine returned HTTP 500", client.parseError(500, "<html>").message)
        assertEquals("timeout", client.parseError(504, """{"error":"x","failure":{"code":"timeout"}}""").code)
    }

    @Test
    fun `links are told one by one and a failure carries its code`() {
        val link = { url: String -> """{"type":"link","link":{"url":"$url","name":"n","source":"s","quality":1,"type":"VIDEO"}}""" }
        val failure = """{"code":"timeout","stage":"loadLinks","requestId":"r","publicMessage":"m","retryable":true}"""
        val told = ArrayList<String>()
        fun read(vararg lines: String) {
            told.clear()
            client.readLinks(lines.asSequence(), { told += "sub " + it.url }, { told += it.url })
        }
        read(link("a"), """{"type":"subtitle","subtitle":{"url":"x","language":"de"}}""", link("b"), """{"type":"done","outcome":"partial","failures":[$failure]}""")
        assertEquals(listOf("a", "sub x", "b"), told)
        val e = assertFailsWith<EngineException> { read("""{"type":"done","outcome":"failure","failures":[$failure]}""") }
        assertEquals("timeout", e.code)
        assertFailsWith<EngineException> { read(link("a")) }   // cut off before "done"
        assertEquals(listOf("a"), told)
    }

    @Test
    fun `a search tells nothing found from failed`() {
        val done = """{"type":"done"}"""
        assertEquals(emptyList(), client.parseSearch("""{"type":"provider_result","results":[]}""" + "\n$done\n"))
        assertEquals(
            listOf("A"),
            client.parseSearch("""{"type":"provider_result","results":[{"name":"A","url":"u","provider":"p","type":"Movie"}]}""" + "\n$done\n").map { it.name },
        )
        val failure = """{"code":"timeout","stage":"search","requestId":"r","publicMessage":"m","retryable":true}"""
        val e = assertFailsWith<ProviderSearchException> {
            client.parseSearch("""{"type":"provider_error","error":"m","failure":$failure}""" + "\n$done\n")
        }
        assertEquals("timeout", e.code)
        assertFailsWith<ProviderSearchException> { client.parseSearch("") }   // cut off before "done"
    }
}

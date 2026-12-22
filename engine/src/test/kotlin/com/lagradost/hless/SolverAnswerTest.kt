package com.lagradost.hless

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SolverAnswerTest {
    @Test
    fun `a good answer gives the site's cookies and the user agent`() {
        val answer = readSolverAnswer(
            "a.example", 200,
            """{"status":"ok","solution":{"userAgent":"UA","cookies":[{"name":"cf_clearance","value":"x","domain":".a.example"}]}}""",
        )
        assertIs<SolverAnswer.Solved>(answer)
        assertEquals("cf_clearance=x", answer.cookieHeader)
        assertEquals("UA", answer.userAgent)
    }

    @Test
    fun `answers in an unexpected shape are failures, never an exception`() {
        val refused = listOf(
            """{"status":"error","message":"Challenge not solved"}""",
            """{"status":{"code":1}}""",
            """{"status":"ok","solution":"done"}""",
            """{"status":"ok","solution":{"cookies":{"name":"a"}}}""",
            """{"status":"ok","solution":{"cookies":[{"name":{"x":1},"value":"v"}, "x", 3]}}""",
            """{"status":"ok"}""",
        )
        for (body in refused) assertTrue(assertIs<SolverAnswer.Failed>(readSolverAnswer("a.example", 200, body), body).refused, body)
        for (body in listOf("", "<html>", "[1,2]", "\"ok\"")) {
            assertFalse(assertIs<SolverAnswer.Failed>(readSolverAnswer("a.example", 200, body), body).refused, body)
        }
    }

    @Test
    fun `a user agent of the wrong type is just missing`() {
        val answer = readSolverAnswer("a.example", 200, """{"status":"ok","solution":{"userAgent":{},"cookies":[{"name":"c","value":"1"}]}}""")
        assertIs<SolverAnswer.Solved>(answer)
        assertNull(answer.userAgent)
    }

    private fun cookies(vararg c: Triple<String, String, String?>) = JsonArray(
        c.map { (name, value, domain) ->
            buildJsonObject {
                put("name", name)
                put("value", value)
                if (domain != null) put("domain", domain)
            }
        },
    )

    @Test
    fun `only the cookies of the challenged site go back to the engine`() {
        val header = solutionCookieHeader(
            "moflix-stream.xyz",
            cookies(
                Triple("cf_clearance", "abc", ".moflix-stream.xyz"),
                Triple("__cf_bm", "def", "moflix-stream.xyz"),
                Triple("tracker", "x", ".ads.example"),
                Triple("plain", "y", null),
            ),
        )
        assertEquals("cf_clearance=abc; __cf_bm=def; plain=y", header)
    }

    @Test
    fun `cookies the engine would refuse are left out, and the header stays short enough`() {
        val header = solutionCookieHeader(
            "a.example",
            cookies(
                Triple("ok", "1", ".a.example"),
                Triple("bad name", "1", ".a.example"),
                Triple("semi", "a;b", ".a.example"),
                Triple("umlaut", "\u00fc", ".a.example"),
                Triple("big", "x".repeat(5_000), ".a.example"),
                Triple("also", "2", ".a.example"),
            ),
        )
        assertEquals("ok=1; also=2", header)
        assertNull(solutionCookieHeader("a.example", cookies(Triple("t", "1", ".other.example"))))
    }
}

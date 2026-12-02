package com.lagradost.hless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class SolverAnswerTest {
    @Test
    fun `a good answer gives the site's cookies and the user agent`() {
        val answer = readSolverAnswer(
            "a.example",
            """{"status":"ok","solution":{"userAgent":"UA","cookies":[{"name":"cf_clearance","value":"x","domain":".a.example"}]}}""",
        )
        assertIs<SolverAnswer.Solved>(answer)
        assertEquals("cf_clearance=x", answer.cookieHeader)
        assertEquals("UA", answer.userAgent)
    }

    @Test
    fun `answers in an unexpected shape are refusals or unreadable, never an exception`() {
        val refused = listOf(
            """{"status":"error","message":"Challenge not solved"}""",
            """{"status":{"code":1}}""",
            """{"status":"ok","solution":"done"}""",
            """{"status":"ok","solution":{"cookies":{"name":"a"}}}""",
            """{"status":"ok","solution":{"cookies":[{"name":{"x":1},"value":"v"}, "x", 3]}}""",
            """{"status":"ok"}""",
        )
        for (body in refused) assertIs<SolverAnswer.Refused>(readSolverAnswer("a.example", body), body)
        for (body in listOf("", "<html>", "[1,2]", "\"ok\"")) {
            assertIs<SolverAnswer.Unreadable>(readSolverAnswer("a.example", body), body)
        }
    }

    @Test
    fun `a user agent of the wrong type is just missing`() {
        val answer = readSolverAnswer("a.example", """{"status":"ok","solution":{"userAgent":{},"cookies":[{"name":"c","value":"1"}]}}""")
        assertIs<SolverAnswer.Solved>(answer)
        assertNull(answer.userAgent)
    }
}

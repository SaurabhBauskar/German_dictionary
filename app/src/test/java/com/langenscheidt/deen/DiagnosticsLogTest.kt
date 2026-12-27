package com.langenscheidt.deen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticsLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun aCrashSurvivesARestartUntilCleared() {
        DiagnosticsLog(tmp.root).recordCrash(Thread.currentThread(), IllegalStateException("boom"))

        val afterRestart = DiagnosticsLog(tmp.root)
        val report = afterRestart.lastCrash()!!
        assertTrue(report, "IllegalStateException: boom" in report && "DiagnosticsLogTest" in report)
        assertTrue("boom" in afterRestart.recentLog())

        afterRestart.clearCrash()
        assertNull(afterRestart.lastCrash())
    }

    @Test
    fun theLogStaysBoundedAndKeepsTheNewestLines() {
        val log = DiagnosticsLog(tmp.root, maxLogBytes = 2_000)
        repeat(500) { log.log("line $it") }
        assertTrue(tmp.root.resolve("app.log").length() <= 2_000)
        assertTrue(log.recentLog().endsWith("line 499"))
    }

    @Test
    fun anUnwritableDirectoryNeverThrows() {
        val log = DiagnosticsLog(tmp.newFile("not-a-directory"))
        log.log("x")
        log.recordCrash(Thread.currentThread(), RuntimeException())
        assertEquals("", log.recentLog())
    }
}

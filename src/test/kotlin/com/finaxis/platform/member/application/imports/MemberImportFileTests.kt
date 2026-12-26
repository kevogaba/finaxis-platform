package com.finaxis.platform.member.application.imports

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Test
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val UPLOAD_LIMIT = 5 * 1024 * 1024

// Measured for 5 MiB of newlines or commas, once the reader's classes are loaded: 15 MiB (the
// decoded text and its copy) with the JIT on, off and under the coverage agent. A reader that keeps
// what states nothing takes over 500 MiB for the newlines and over 100 MiB for the commas.
private const val ALLOCATION_LIMIT = 48L * 1024 * 1024

/** What reading a legacy member file costs, whatever an accepted upload holds (#549). */
class MemberImportFileTests {
    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

    @Test
    fun `lines and cells that state nothing are not kept`() {
        // Loading and instrumenting the classes allocates on this thread too: not measured.
        MemberImportFile.read("x\n,\n".toByteArray(), ImportIssues())
        listOf("\n", ",").forEach { filler ->
            val content = filler.repeat(UPLOAD_LIMIT).toByteArray()
            val before = threads.currentThreadAllocatedBytes

            val file = MemberImportFile.read(content, ImportIssues())

            val allocated = threads.currentThreadAllocatedBytes - before
            assertEquals(0, file.lines.size)
            assertTrue(allocated < ALLOCATION_LIMIT, "$allocated bytes for '$filler'")
        }
    }

    @Test
    fun `lines beyond the limit are counted and dropped`() {
        val issues = ImportIssues()
        val content = "x\n".repeat(UPLOAD_LIMIT / 2).toByteArray()

        val file = MemberImportFile.read(content, issues)

        assertEquals(UPLOAD_LIMIT / 2, file.rowCount)
        assertEquals(0, file.lines.size)
        assertEquals(1, issues.errorCount)
    }

    @Test
    fun `a cell far beyond a record's columns is still refused`() {
        val issues = ImportIssues()
        val content = ("IDENTIFIER,M-1,PHONE,1" + ",".repeat(500) + "stray").toByteArray()

        MemberImportFile.read(content, issues)

        assertEquals(
            listOf("too_many_columns"),
            issues.report(10).map { it.code.code },
        )
    }
}

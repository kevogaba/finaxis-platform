package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportIssue
import com.finaxis.platform.member.domain.ImportSeverity

/** The findings of one dry run, and which members a warning flags. */
class ImportIssues {
    private val found = mutableListOf<ImportIssue>()
    private val flagged = mutableSetOf<String>()

    /** Records [code] on [line]; a warning flags [member] for review. */
    fun add(
        line: Int,
        code: ImportCode,
        column: String? = null,
        member: String? = null,
    ) {
        found += ImportIssue(line, code, column)
        if (code.severity == ImportSeverity.WARNING && member != null) flagged += member
    }

    val errorCount: Int get() = found.count { it.code.severity == ImportSeverity.ERROR }

    val warningCount: Int get() = found.size - errorCount

    val flaggedCount: Int get() = flagged.size

    /** At most [limit] findings, errors first and then by line. */
    fun report(limit: Int): List<ImportIssue> =
        found
            .sortedWith(compareBy({ it.code.severity }, { it.line }, { it.code }))
            .take(limit)
}

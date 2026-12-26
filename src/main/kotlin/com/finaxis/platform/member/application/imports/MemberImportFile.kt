package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportCsv
import com.finaxis.platform.member.domain.ImportFormat
import com.finaxis.platform.member.domain.ImportRecordType
import com.finaxis.platform.member.domain.MalformedCsvException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

private val NONE = emptyList<Pair<Int, List<String>>>()

/** The lines of a file that state something, and how many there are. */
class MemberImportFile(
    val lines: List<ImportLine>,
    val rowCount: Int,
) {
    /** The lines of one record type, in file order. */
    fun of(type: ImportRecordType): List<ImportLine> = lines.filter { it.type == type }

    /** Reads a file; a finding about the file itself leaves no lines. */
    companion object {
        /** [content] as lines; blank lines and notes are not counted. */
        fun read(
            content: ByteArray,
            issues: ImportIssues,
        ): MemberImportFile {
            val (stated, count) =
                decode(content, issues)?.let { stated(it, issues) } ?: (NONE to 0)
            if (count > ImportFormat.MAX_LINES) {
                issues.add(0, ImportCode.TOO_MANY_LINES)
                return MemberImportFile(emptyList(), count)
            }
            return MemberImportFile(
                stated.mapNotNull { (line, cells) -> lineOf(line, cells, issues) },
                count,
            )
        }

        /**
         * The numbered records that state something and how many there are; only those within the
         * limit are kept. Null when [text] is not CSV.
         */
        private fun stated(
            text: String,
            issues: ImportIssues,
        ): Pair<List<Pair<Int, List<String>>>, Int>? {
            val kept = ArrayList<Pair<Int, List<String>>>()
            var count = 0
            return try {
                ImportCsv.parse(text) { line, cells ->
                    if (!cells.first().trim().startsWith(ImportFormat.COMMENT)) {
                        count++
                        if (count <= ImportFormat.MAX_LINES) kept += line to cells
                    }
                }
                kept to count
            } catch (malformed: MalformedCsvException) {
                issues.add(malformed.row, ImportCode.FILE_NOT_CSV)
                null
            }
        }

        private fun decode(
            content: ByteArray,
            issues: ImportIssues,
        ): String? =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(content))
                    .toString()
            } catch (ignored: CharacterCodingException) {
                issues.add(0, ImportCode.FILE_NOT_UTF8)
                null
            }

        private fun lineOf(
            line: Int,
            cells: List<String>,
            issues: ImportIssues,
        ): ImportLine? {
            val name = cells.first().trim().uppercase()
            val type = ImportRecordType.entries.firstOrNull { it.name == name }
            if (type == null) {
                issues.add(line, ImportCode.UNKNOWN_RECORD_TYPE)
                return null
            }
            return ImportLine(line, type, cells, issues).also { it.requireNoExtraCells() }
        }
    }
}

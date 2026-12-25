package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportRecordType
import com.finaxis.platform.member.domain.RelatedParty

private const val MAX_NUMBER_TEXT = 40
private const val MAX_PARTIES = 20
private const val MAX_EMPLOYMENTS = 20
private const val MAX_SIGNATORIES = 50
private val HUNDRED = java.math.BigDecimal("100")

/** The members of a file, each with the parts its other lines state. */
class MemberImportAssembly(
    private val members: MemberImportMemberReader,
    private val details: MemberImportDetailReader,
    private val issues: ImportIssues,
) {
    private class Parts(
        val member: ImportedMember,
    ) {
        val identifiers = mutableListOf<ImportedIdentifier>()
        val addresses = mutableListOf<MemberAddress>()
        val relatedParties = mutableListOf<RelatedParty>()
        val employments = mutableListOf<ImportedEmployment>()
        val signatories = mutableListOf<ImportedSignatory>()

        fun whole(): ImportedMember =
            member.copy(
                identifiers = identifiers,
                addresses = addresses,
                relatedParties = relatedParties,
                employments = employments,
                signatories = signatories,
            )
    }

    /** By number; null for a member whose own line was refused. */
    private val stated = LinkedHashMap<String, Parts?>()

    /** The members of [file] whose core fields are accepted. */
    fun assemble(file: MemberImportFile): List<ImportedMember> {
        file.of(ImportRecordType.MEMBER).forEach(::member)
        file.lines.filter { it.type != ImportRecordType.MEMBER }.forEach(::part)
        return stated.values.filterNotNull().map { it.whole() }
    }

    private fun member(line: ImportLine) {
        val number = members.number(line)
        line.member = number
        if (number != null && number in stated) {
            line.report(ImportCode.MEMBER_NUMBER_REPEATED, "member_number")
            return
        }
        val read = members.read(line)
        if (number != null) stated[number] = read?.let(::Parts)
    }

    private fun part(line: ImportLine) {
        val number = line.required("member_number", MAX_NUMBER_TEXT) ?: return
        line.member = number
        if (number !in stated) {
            line.report(ImportCode.MEMBER_NOT_IN_FILE, "member_number")
            return
        }
        val parts = stated[number] ?: return
        when (line.type) {
            ImportRecordType.IDENTIFIER -> identifier(line, parts)
            ImportRecordType.ADDRESS -> address(line, parts)
            ImportRecordType.RELATED_PARTY -> relatedParty(line, parts)
            ImportRecordType.EMPLOYMENT -> employment(line, parts)
            ImportRecordType.SIGNATORY -> signatory(line, parts)
            ImportRecordType.MEMBER -> Unit
        }
    }

    private fun identifier(
        line: ImportLine,
        parts: Parts,
    ) {
        val read = details.identifier(line, parts.member.memberType) ?: return
        if (parts.identifiers.any { it.type == read.type }) {
            line.report(ImportCode.REPEATED_FOR_MEMBER, "identifier_type")
        } else {
            parts.identifiers += read
        }
    }

    private fun address(
        line: ImportLine,
        parts: Parts,
    ) {
        val read = details.address(line) ?: return
        if (parts.addresses.any { it.type == read.type }) {
            line.report(ImportCode.REPEATED_FOR_MEMBER, "address_type")
        } else {
            parts.addresses += read
        }
    }

    private fun relatedParty(
        line: ImportLine,
        parts: Parts,
    ) {
        val read = details.relatedParty(line) ?: return
        val shares =
            (parts.relatedParties + read)
                .mapNotNull { it.allocationPercent }
                .fold(java.math.BigDecimal.ZERO, java.math.BigDecimal::add)
        when {
            parts.relatedParties.size == MAX_PARTIES -> {
                line.report(ImportCode.TOO_MANY_FOR_MEMBER)
            }

            shares > HUNDRED -> {
                line.report(ImportCode.ALLOCATION_EXCEEDED, "allocation_percent")
            }

            else -> {
                parts.relatedParties += read
            }
        }
    }

    private fun employment(
        line: ImportLine,
        parts: Parts,
    ) {
        if (parts.member.memberType != MemberType.INDIVIDUAL) {
            line.report(ImportCode.NOT_FOR_MEMBER_TYPE)
            return
        }
        val read = details.employment(line) ?: return
        val overlaps =
            parts.employments.any {
                it.employerId == read.employerId &&
                    (it.toDate == null || read.fromDate <= it.toDate) &&
                    (read.toDate == null || it.fromDate <= read.toDate)
            }
        when {
            parts.employments.size == MAX_EMPLOYMENTS -> {
                line.report(ImportCode.TOO_MANY_FOR_MEMBER)
            }

            overlaps -> {
                line.report(ImportCode.PERIODS_OVERLAP, "from_date")
            }

            else -> {
                parts.employments += read
            }
        }
    }

    private fun signatory(
        line: ImportLine,
        parts: Parts,
    ) {
        if (parts.member.memberType == MemberType.INDIVIDUAL) {
            line.report(ImportCode.NOT_FOR_MEMBER_TYPE)
            return
        }
        val read = details.signatory(line) ?: return
        when {
            parts.signatories.size == MAX_SIGNATORIES -> {
                line.report(ImportCode.TOO_MANY_FOR_MEMBER)
            }

            parts.signatories.any { it.memberNumber == read.memberNumber } -> {
                issues.add(line.line, ImportCode.REPEATED_FOR_MEMBER, "signatory_member_number")
            }

            else -> {
                parts.signatories += read
            }
        }
    }
}

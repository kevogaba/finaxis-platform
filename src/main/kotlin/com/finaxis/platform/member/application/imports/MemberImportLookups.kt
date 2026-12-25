package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import java.time.LocalDate
import java.util.UUID

/** A member already in the register, as a file may name them. */
data class RegisteredMember(
    val memberType: MemberType,
    val status: MemberStatus,
    /** An erased member signs for nobody. */
    val erased: Boolean,
    val id: UUID,
)

/** The days one payroll number is held with one employer, by its blind index. */
data class HeldPayrollNumber(
    val employerId: UUID,
    val blindIndex: ByteArray,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
)

/** What a dry run reads of the register, one tenant at a time. */
interface MemberImportLookups {
    /** The members of the tenant holding any of [numbers], by number. */
    fun membersByNumber(
        organisationId: UUID,
        numbers: Collection<String>,
    ): Map<String, RegisteredMember>

    /** Those of [blindIndexes] a live identifier of [type] holds, as hex. */
    fun liveIdentifiers(
        organisationId: UUID,
        type: IdentifierType,
        blindIndexes: Collection<ByteArray>,
    ): Set<String>

    /** The current employments holding any of the payroll [blindIndexes]. */
    fun heldPayrollNumbers(
        organisationId: UUID,
        blindIndexes: Collection<ByteArray>,
    ): List<HeldPayrollNumber>
}

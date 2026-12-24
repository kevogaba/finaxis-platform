package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.FallbackReason
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import java.time.Instant
import java.util.UUID

/** One check to append. */
data class NewIdentityVerification(
    val organisationId: UUID,
    val identifierId: UUID,
    val source: IdentityVerificationSource,
    val evidence: IdentityEvidence,
    val fallbackReason: FallbackReason?,
    val verifiedBy: UUID,
)

/** One recorded check, as it is read. */
data class IdentityVerificationRecord(
    val id: UUID,
    val source: IdentityVerificationSource,
    val outcome: VerificationOutcome,
    val documentSeen: DocumentSeen?,
    val externalReference: String?,
    val fallbackReason: FallbackReason?,
    val verifiedBy: UUID,
    val verifiedAt: Instant,
)

/** One page of checks, newest first, and the total. */
data class IdentityVerificationPage(
    val items: List<IdentityVerificationRecord>,
    val totalItems: Long,
)

/** The persistence port of `identity_verification`. Every statement is restricted to one tenant. */
interface IdentityVerificationStore {
    /** Appends one check. */
    fun append(verification: NewIdentityVerification)

    /** Whether [actorId] ever submitted the member's application. */
    fun hasSubmitted(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ): Boolean

    /**
     * A page of the checks of an identifier of [memberId], current or superseded, or `null` when
     * the member has no such identifier.
     */
    fun page(
        organisationId: UUID,
        memberId: UUID,
        identifierId: UUID,
        page: Int,
        size: Int,
    ): IdentityVerificationPage?
}

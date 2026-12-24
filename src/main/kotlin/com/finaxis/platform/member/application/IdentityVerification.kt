package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource

/** What an officer attests after seeing a document. The identifier itself is not part of it. */
data class IdentityAttestation(
    val outcome: VerificationOutcome,
    val documentSeen: DocumentSeen,
)

/** What one source found. [externalReference] is the provider's opaque id, never its response. */
data class IdentityEvidence(
    val outcome: VerificationOutcome,
    val documentSeen: DocumentSeen?,
    val externalReference: String?,
)

/**
 * One source that verifies identity (ADR 0062 D8). `MANUAL` is the one adapter built; a NIDA or
 * IPRS adapter needs access to the service and a different contract from this one.
 *
 * This contract is synchronous and runs inside the check's transaction, which only suits an
 * officer's own attestation. A live source is an external call: it needs an asynchronous JobRunr
 * flow (ADR 0063) that records its evidence when the answer arrives.
 */
interface IdentityVerification {
    /** The source this adapter asks. */
    val source: IdentityVerificationSource

    /** The evidence of one check. */
    fun check(attestation: IdentityAttestation): IdentityEvidence
}

package com.finaxis.platform.member.adapter.outbound.verification

import com.finaxis.platform.member.application.IdentityAttestation
import com.finaxis.platform.member.application.IdentityEvidence
import com.finaxis.platform.member.application.IdentityVerification
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import org.springframework.stereotype.Component

/** An officer checks the document by hand: the evidence is what they attest (ADR 0062 D8). */
@Component
class ManualIdentityVerification : IdentityVerification {
    override val source = IdentityVerificationSource.MANUAL

    override fun check(attestation: IdentityAttestation) =
        IdentityEvidence(
            outcome = attestation.outcome,
            documentSeen = attestation.documentSeen,
            externalReference = null,
        )
}

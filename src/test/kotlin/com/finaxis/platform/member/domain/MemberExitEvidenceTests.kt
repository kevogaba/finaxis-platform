package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberExitKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** What an exit still needs before it completes (#547). */
class MemberExitEvidenceTests {
    @Test
    fun `each kind asks for its own evidence and no other`() {
        assertEquals(listOf(MemberExitEvidence.DEATH_RECORD), missing(MemberExitKind.DECEASED))
        assertEquals(
            listOf(MemberExitEvidence.RESOLUTION_REFERENCE),
            missing(MemberExitKind.EXPELLED),
        )
        assertEquals(listOf(MemberExitEvidence.SIGNED_FORM), missing(MemberExitKind.VOLUNTARY))
    }

    @Test
    fun `evidence held is not missing`() {
        assertEquals(emptyList(), missing(MemberExitKind.DECEASED, deathRecord = true))
        assertEquals(emptyList(), missing(MemberExitKind.EXPELLED, resolution = true))
        assertEquals(emptyList(), missing(MemberExitKind.VOLUNTARY, signedForm = true))
    }

    @Test
    fun `the signed form is asked only where the society requires it`() {
        assertEquals(emptyList(), missing(MemberExitKind.VOLUNTARY, formRequired = false))
    }

    private fun missing(
        kind: MemberExitKind,
        deathRecord: Boolean = false,
        signedForm: Boolean = false,
        resolution: Boolean = false,
        formRequired: Boolean = true,
    ) = missingExitEvidence(kind, deathRecord, signedForm, resolution, formRequired)
}

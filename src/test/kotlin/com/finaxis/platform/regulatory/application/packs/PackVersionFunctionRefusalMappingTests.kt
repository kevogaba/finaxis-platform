package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Each refusal a lifecycle function raises (review F2) maps to the domain refusal the service's own
 * check raises for the same rule: the Q2 date is the 422 `requireFuture` raises, a predecessor
 * that does not start before the version is the 422 the service raises, a moved predecessor is the
 * 409 `stale`, and any other refused transition is the 409 the state machine names.
 */
class PackVersionFunctionRefusalMappingTests {
    @Test
    fun `the date refusal is the 422 the service's own date check raises`() {
        val refusal =
            RegulatoryPackVersionErrors.forFunctionRefusal(
                PackVersionFunctionRefusal.EFFECTIVE_FROM_NOT_FUTURE,
            )

        assertIs<InvalidOperationException>(refusal)
        assertEquals(RegulatoryPackVersionErrors.EFFECTIVE_FROM_NOT_FUTURE, refusal.code)
    }

    @Test
    fun `a predecessor that does not start before the version is a 422`() {
        val refusal =
            RegulatoryPackVersionErrors.forFunctionRefusal(
                PackVersionFunctionRefusal.PREDECESSOR_STARTS_NOT_BEFORE,
            )

        assertIs<InvalidOperationException>(refusal)
        assertEquals(RegulatoryPackVersionErrors.STARTS_BEFORE_PREDECESSOR, refusal.code)
    }

    @Test
    fun `a predecessor that moved and any other refused transition are 409s`() {
        val moved =
            RegulatoryPackVersionErrors.forFunctionRefusal(
                PackVersionFunctionRefusal.PREDECESSOR_CHANGED,
            )
        val other =
            RegulatoryPackVersionErrors.forFunctionRefusal(
                PackVersionFunctionRefusal.REFUSED,
            )

        assertIs<ConflictException>(moved)
        assertEquals(RegulatoryPackVersionErrors.STALE, moved.code)
        assertIs<ConflictException>(other)
        assertEquals(RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED, other.code)
    }
}

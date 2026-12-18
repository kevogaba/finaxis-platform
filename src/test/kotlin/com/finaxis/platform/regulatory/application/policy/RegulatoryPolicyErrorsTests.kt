package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionErrors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame

class RegulatoryPolicyErrorsTests {
    @Test
    fun `each refusal has its code and status class`() {
        assertIs<ConflictException>(RegulatoryPolicyErrors.bindingMissing)
        assertIs<ConflictException>(RegulatoryPolicyErrors.packVersionMissing)
        assertIs<ConflictException>(RegulatoryPolicyErrors.contentMismatch)
        assertIs<ConflictException>(RegulatoryPolicyErrors.parameterMissing("x"))
        assertIs<ResourceNotFoundException>(RegulatoryPolicyErrors.packNotFound)

        assertEquals("regulatory.binding_missing", RegulatoryPolicyErrors.bindingMissing.code)
        assertEquals(
            "regulatory.pack_version_missing",
            RegulatoryPolicyErrors.packVersionMissing.code,
        )
        assertEquals("regulatory.pack_not_found", RegulatoryPolicyErrors.packNotFound.code)
        assertEquals(
            "regulatory.pack_version_content_mismatch",
            RegulatoryPolicyErrors.contentMismatch.code,
        )
        assertEquals(
            "regulatory.parameter_missing",
            RegulatoryPolicyErrors.parameterMissing("x").code,
        )
    }

    @Test
    fun `the reused codes are the lifecycle's own`() {
        assertEquals(
            RegulatoryPackVersionErrors.PACK_NOT_FOUND,
            RegulatoryPolicyErrors.PACK_NOT_FOUND,
        )
        assertEquals(
            RegulatoryPackVersionErrors.CONTENT_MISMATCH,
            RegulatoryPolicyErrors.CONTENT_MISMATCH,
        )
    }

    @Test
    fun `each access builds a new exception`() {
        assertNotSame(RegulatoryPolicyErrors.bindingMissing, RegulatoryPolicyErrors.bindingMissing)
    }

    @Test
    fun `a missing parameter names its key and nothing else`() {
        val refusal = RegulatoryPolicyErrors.parameterMissing("min_liquidity_ratio_pct")

        assertEquals(
            "The regulatory pack version in force has no value for parameter " +
                "min_liquidity_ratio_pct.",
            refusal.safeDetail,
        )
    }
}

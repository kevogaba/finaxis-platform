package com.finaxis.platform.architecture

import com.finaxis.platform.lending.application.product.LoanProduct
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a loan does follows from the terms of its product's version, never from which product it is
 * (ADR 0069 D1). So nothing in `lending` reads a product's code but what creates, shows and
 * records the product: code that cannot read it cannot compare it.
 */
class ProductCodeRuleTests {
    private val readers: List<String> =
        ProductionClasses.all
            .filter { type ->
                type.methodCallsFromSelf.any {
                    it.targetOwner.name == PRODUCT && it.target.name == "getCode"
                }
            }.map { it.name }

    @Test
    fun `only what creates, shows or records a product reads its code`() {
        assertEquals(emptyList(), readers - ALLOWED, "decide by the terms of the version instead")
    }

    @Test
    fun `the rule sees the uses it allows`() {
        assertTrue(readers.containsAll(ALLOWED), "a rename left the rule over nothing: $readers")
    }

    private companion object {
        val PRODUCT: String = LoanProduct::class.java.name
        val ALLOWED =
            setOf(
                // A loan's number names its product.
                "com.finaxis.platform.lending.application.accounts.LoanMovementService",
                "com.finaxis.platform.lending.application.product.LoanProductService",
                // A file of old loans names the product of each by its code (#618).
                "com.finaxis.platform.lending.adapter.outbound.persistence.JooqLoanProductStore",
                "com.finaxis.platform.lending.adapter.inbound.web.dto.LoanProductApiDtosKt",
            )
    }
}

package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.payments.domain.StatementLines
import jakarta.validation.Validation
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** A short payment may leave everybody in the largest file unpaid (#581). */
class SubmitRemittanceRequestTests {
    @Test
    fun `as many people stay unpaid as a file has lines, and no more`() {
        Validation.buildDefaultValidatorFactory().use { factory ->
            fun refused(people: Int): Int {
                val unpaid = List(people) { UnpaidLineRequest(uuidV7(), null) }
                return factory.validator.validate(SubmitRemittanceRequest(uuidV7(), unpaid)).size
            }
            assertEquals(0, refused(StatementLines.MAX_LINES))
            assertEquals(1, refused(StatementLines.MAX_LINES + 1))
        }
    }
}

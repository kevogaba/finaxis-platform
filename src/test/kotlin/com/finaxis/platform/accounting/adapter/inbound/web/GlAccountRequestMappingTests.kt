package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.toPatch
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.common.application.InvalidRequestException
import org.junit.jupiter.api.Test
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class GlAccountRequestMappingTests {
    @Test
    fun `an absent field is Unchanged, an empty optional is an explicit null`() {
        val absent: Optional<String>? = null

        assertEquals(Patch.Unchanged, absent.toPatch())
        assertEquals(Patch.Set(null), Optional.empty<String>().toPatch())
        assertEquals(Patch.Set("x"), Optional.of("x").toPatch())
    }

    @Test
    fun `a cursor is the exact last code, and null or empty starts at the first page`() {
        assertNull(parseGlAccountCursor(null))
        assertNull(parseGlAccountCursor(""))
        assertEquals(AccountCode("1010.A_b-c"), parseGlAccountCursor("1010.A_b-c"))
    }

    @Test
    fun `a cursor that is not an account code is an invalid_parameter 400`() {
        listOf(" ", "has space", "semi;colon", "x".repeat(AccountCode.MAX_LENGTH + 1))
            .forEach { cursor ->
                val failure =
                    assertFailsWith<InvalidRequestException> { parseGlAccountCursor(cursor) }
                assertEquals("invalid_parameter", failure.code)
            }
    }
}

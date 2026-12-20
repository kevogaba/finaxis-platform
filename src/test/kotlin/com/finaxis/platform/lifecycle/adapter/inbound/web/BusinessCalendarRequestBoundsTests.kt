package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ClosureReasonRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.CreateMarketHolidayRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ProposeClosureRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RenameMarketHolidayRequest
import jakarta.validation.Validation
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

/**
 * The business calendar's request DTOs leave text length to the service, which counts code points.
 * A DTO `@Size` would count UTF-16 units, so 200 emoji (400 units) would be refused at the
 * boundary while the service accepts them. Blank text is still refused by `@NotBlank`.
 */
class BusinessCalendarRequestBoundsTests {
    private val validator = Validation.buildDefaultValidatorFactory().validator

    @Test
    fun `text at the code-point limits passes the DTOs, which leave the bound to the service`() {
        assertEquals(
            0,
            validator
                .validate(
                    CreateMarketHolidayRequest(
                        marketCode = "KE",
                        holidayDate = LocalDate.of(2098, 12, 25),
                        name = emoji(200),
                        sourceCitation = emoji(500),
                    ),
                ).size,
        )
        assertEquals(0, validator.validate(RenameMarketHolidayRequest(emoji(200))).size)
        assertEquals(
            0,
            validator
                .validate(ProposeClosureRequest(null, LocalDate.of(2097, 12, 24), emoji(500)))
                .size,
        )
        assertEquals(0, validator.validate(ClosureReasonRequest(emoji(500))).size)
    }

    @Test
    fun `blank or missing text is still refused at the boundary`() {
        assertEquals(1, validator.validate(RenameMarketHolidayRequest("   ")).size)
        assertEquals(1, validator.validate(RenameMarketHolidayRequest(null)).size)
        assertEquals(1, validator.validate(ClosureReasonRequest("")).size)
        assertEquals(1, validator.validate(ClosureReasonRequest(null)).size)
    }

    /** One emoji is one code point and two UTF-16 units. */
    private fun emoji(count: Int): String = "\uD83D\uDE00".repeat(count)
}

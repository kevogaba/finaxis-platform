package com.finaxis.platform.regulatory.adapter.inbound.web.dto

import com.finaxis.platform.regulatory.application.packs.PackVersionLimits
import jakarta.validation.Validation
import jakarta.validation.Validator
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bean Validation of the regulatory request DTOs (#513, decision I). A plain validator, so each
 * constraint is proved on the DTO itself: the list cap, the element check (`List<@Valid T>`), the
 * pack code's shape and the required effective date.
 */
class RegulatoryApiDtoValidationTests {
    private val validator: Validator = Validation.buildDefaultValidatorFactory().validator

    @Test
    fun `100 parameters pass and 101 are refused on the list`() {
        val atTheCap = proposal(parameters(PackVersionLimits.MAX_PARAMETERS))
        val overTheCap = proposal(parameters(PackVersionLimits.MAX_PARAMETERS + 1))

        assertTrue(validator.validate(atTheCap).isEmpty())
        assertEquals(
            listOf("parameters"),
            validator.validate(overTheCap).map { it.propertyPath.toString() },
        )
    }

    @Test
    fun `an empty parameter list is refused`() {
        val violations = validator.validate(proposal(emptyList()))

        assertEquals(listOf("parameters"), violations.map { it.propertyPath.toString() })
    }

    @Test
    fun `a blank key in the second element is refused at its own parameterKey path`() {
        val blank = parameter("second").copy(parameterKey = " ")
        val violations = validator.validate(proposal(listOf(parameter("first"), blank)))

        assertEquals(
            listOf("parameters[1].parameterKey"),
            violations.map { it.propertyPath.toString() },
        )
    }

    @Test
    fun `a malformed pack code is refused`() {
        val malformed = RequestRegulatoryBindingRequest(regulatoryPackCode = "ke-kra-vat")
        val wellFormed = RequestRegulatoryBindingRequest(regulatoryPackCode = "KE-KRA-VAT")

        assertEquals(
            listOf("regulatoryPackCode"),
            validator.validate(malformed).map { it.propertyPath.toString() },
        )
        assertTrue(validator.validate(wellFormed).isEmpty())
    }

    @Test
    fun `a missing effective date is refused`() {
        val undated = proposal(listOf(parameter("only")), effectiveFrom = null)

        assertEquals(
            listOf("effectiveFrom"),
            validator.validate(undated).map { it.propertyPath.toString() },
        )
    }

    private fun proposal(
        parameters: List<RegulatoryParameterRequest>,
        effectiveFrom: LocalDate? = LocalDate.of(2059, 1, 1),
    ) = ProposePackVersionRequest(
        effectiveFrom = effectiveFrom,
        changeSummary = "Validation test",
        parameters = parameters,
    )

    private fun parameters(count: Int): List<RegulatoryParameterRequest> =
        List(count) { parameter("key_$it") }

    private fun parameter(key: String) =
        RegulatoryParameterRequest(
            parameterKey = key,
            valueType = null,
            value = JsonMapper.builder().build().readTree("1"),
            sourceCitation = "Validation source",
        )
}

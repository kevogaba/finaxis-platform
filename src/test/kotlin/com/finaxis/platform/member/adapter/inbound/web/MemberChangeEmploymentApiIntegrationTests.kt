package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PAYROLL = "PAY-0417"

/** An admitted member's employment is changed by its id, without typing its hidden number again. */
class MemberChangeEmploymentApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApprovalTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Test
        fun `a payroll number left out stays as held, and stays hidden from the proposer`() {
            val held = employed()
            val change = held.amend("payroll_number" to null)

            val shown = held.proposed(change)
            assertEquals("01-01-2022", shown.text("from_date"))
            assertTrue(shown.text("payroll_number").startsWith("*"))
            approveChange(held.case.checker, held.case, change, 0).expect(200)
            assertEquals(held.shownNumber, held.current().text("payroll_number"))
        }

        @Test
        fun `a payroll number is replaced when stated, and removed only when asked`() {
            val held = employed()
            val replaced = held.amend("payroll_number" to "PAY-0999")
            assertEquals("PAY-0999", held.proposed(replaced).text("payroll_number"))
            approveChange(held.case.checker, held.case, replaced, 0).expect(200)

            val removed = held.amend(removes = true)
            approveChange(held.case.checker, held.case, removed, 0).expect(200)
            assertTrue(held.current().required("payroll_number").isNull)
        }

        @Test
        fun `a payroll number does not follow a change of employer`() {
            val held = employed()
            val other = approved(held.registry, "OTHER", "Other Ltd", null)

            val change = held.amend("employer_id" to other)

            assertTrue(held.proposed(change).required("payroll_number").isNull)
        }

        @Test
        fun `an employment the member does not hold, or named twice, is refused by its place`() {
            val held = employed()
            val id = held.current().text("id")
            listOf(
                listOf(uuidV7()) to 0,
                listOf(id, id) to 1,
            ).forEach { (ids, position) ->
                val refused =
                    send(
                        held.case.maker,
                        "${path(held.case)}/changes",
                        json(
                            "row_version" to version(held.case.member),
                            "amended_employments" to ids.map { amended(it, held.terms()) },
                        ),
                    ).expect(422)
                assertEquals("member.kept_entry_unknown", refused.text("code"))
                assertEquals(
                    "amended_employments[$position]",
                    refused.required("violations").single().text("field"),
                )
            }
        }

        private fun amended(
            id: Any,
            employment: Map<String, Any?>,
            removes: Boolean? = null,
        ) = mapOf(
            "employment_id" to id,
            "employment" to employment,
            "remove_payroll_number" to removes,
        )

        private fun employed(): Employed {
            val society = society()
            val registry = registry(society)
            val employer = approved(registry, "ACME", "Acme Ltd", null)
            val case =
                admittedMember(society) { member ->
                    replace(
                        society.maker,
                        member,
                        employments(version(member), employment(employer, PAYROLL, "01-01-2020")),
                    ).expect(200)
                }
            return Employed(case, registry, employer)
        }

        private inner class Employed(
            val case: Case,
            val registry: Registry,
            val employer: UUID,
        ) {
            val shownNumber = current().text("payroll_number")

            fun current(): JsonNode =
                get(case.maker, "${path(case)}/employments")
                    .expect(200)
                    .required("employments")
                    .single()

            /** The employment from a later day, without a payroll number. */
            fun terms(vararg changed: Pair<String, Any?>) =
                employment(employer, null, "01-01-2022") + changed

            fun amend(
                vararg changed: Pair<String, Any?>,
                removes: Boolean? = null,
            ) = propose(
                case,
                "amended_employments" to
                    listOf(amended(current().text("id"), terms(*changed), removes)),
            )

            fun proposed(change: String): JsonNode =
                get(case.maker, "${path(case)}/changes/$change")
                    .expect(200)
                    .required("values")
                    .required("employments")
                    .required("new")
                    .single()
        }
    }

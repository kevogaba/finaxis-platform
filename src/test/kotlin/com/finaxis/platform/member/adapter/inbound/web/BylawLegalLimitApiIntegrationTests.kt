package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals

/**
 * A by-law may be stricter than its market's law, never looser (ADR 0062 P13): a looser one is
 * refused, and one already adopted when the law tightened keeps its text, is flagged and gives way
 * to the legal limit.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class BylawLegalLimitApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        private val policy: SocietyPolicy,
    ) : MemberApplicationApiTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Test
        fun `a proposal looser than the law is refused, and one at the limit is approved`() {
            listOf(kenya, tanzania).forEach { rules ->
                val society = society(rules)
                bind(society.tenant.id, rules, limits = limits(notice = 30, dormancy = 24))
                val people = People(society)

                val notice = propose(people, rules, notice = 31, dormancy = 24).expect(422)
                assertEquals("member.bylaw_beyond_legal_limit", notice.text("code"))
                assertEquals(
                    "exit_notice_days may not be more than 30, the legal limit.",
                    notice.text("detail"),
                )
                assertEquals(
                    "parameters[1]",
                    notice
                        .required("violations")
                        .single()
                        .required("field")
                        .asString(),
                )
                val dormancy = propose(people, rules, notice = 30, dormancy = 23).expect(422)
                assertEquals(
                    "dormancy_months may not be less than 24, the legal limit.",
                    dormancy.text("detail"),
                )

                val lawful = propose(people, rules, notice = 30, dormancy = 24).expect(201)
                assertEquals(0, lawful.required("legal_limit_breaches").size())
                decide(people, lawful.id()).expect(200)
            }
        }

        @Test
        fun `a by-law the law has overtaken is flagged and the legal limit applies`() {
            val society = society(kenya)
            val people = People(society)
            val organisation = society.tenant.id
            assertEquals(60, policy.forTenant(organisation, TODAY).exitNoticeDays)
            assertEquals(0, onlyVersion(people).required("legal_limit_breaches").size())

            bind(organisation, kenya, limits = limits(notice = 30, dormancy = 6))

            val listed = onlyVersion(people)
            assertEquals(60, listed.required("parameters").required("exit_notice_days").asInt())
            val read = get(people.maker, "${ApiPaths.BYLAWS}/${listed.id()}").expect(200)
            listOf(listed, read).forEach {
                val breach = it.required("legal_limit_breaches").single()
                assertEquals("exit_notice_days", breach.text("parameter"))
                assertEquals(60, breach.required("stated").asInt())
                assertEquals(30, breach.required("legal_limit").asInt())
                assertEquals("MAXIMUM", breach.text("limit_kind"))
            }

            val applied = policy.forTenant(organisation, TODAY)
            assertEquals(30, applied.exitNoticeDays)
            assertEquals(12, applied.dormancyMonths)
            val adopted = policy.version(organisation, applied.policyVersionId)
            assertEquals(60, adopted.exitNoticeDays)
        }

        @Test
        fun `a proposal the law has overtaken cannot be approved, only withdrawn`() {
            val society = society(kenya)
            val people = People(society)
            val id = propose(people, kenya, notice = 90, dormancy = 12).expect(201).id()
            bind(society.tenant.id, kenya, limits = limits(notice = 60, dormancy = 6))

            assertEquals(
                "member.bylaw_beyond_legal_limit",
                decide(people, id).expect(422).text("code"),
            )
            val pending = get(people.maker, "${ApiPaths.BYLAWS}/$id").expect(200)
            assertEquals("PENDING", pending.text("status"))
            assertEquals(1, pending.required("legal_limit_breaches").size())

            send(people.maker, "${ApiPaths.BYLAWS}/$id/withdraw", "{}").expect(200)
            val withdrawn = get(people.maker, "${ApiPaths.BYLAWS}/$id").expect(200)
            assertEquals(0, withdrawn.required("legal_limit_breaches").size())
        }

        @Test
        fun `with the switch off the proposer's own approval is still held to the law`() {
            val society = society(kenya)
            val organisation = society.tenant.id
            dsl.switchSecondPersonOff(organisation, "require_maker_checker_for_bylaws")
            val proposer =
                society.holder(MemberPermissions.BYLAW_PROPOSE, MemberPermissions.BYLAW_APPROVE)
            val own = { notice: Int ->
                send(proposer, ApiPaths.BYLAWS, body(kenya, notice, dormancy = 12))
                    .expect(201)
                    .id()
            }
            val overtaken = own(90)
            bind(organisation, kenya, limits = limits(notice = 60, dormancy = 6))

            val refused = send(proposer, "${ApiPaths.BYLAWS}/$overtaken/approve", "{}")
            assertEquals("member.bylaw_beyond_legal_limit", refused.expect(422).text("code"))
            send(proposer, "${ApiPaths.BYLAWS}/$overtaken/withdraw", "{}").expect(200)

            val lawful = own(60)
            val approved = send(proposer, "${ApiPaths.BYLAWS}/$lawful/approve", "{}").expect(200)
            assertEquals("APPROVED", approved.text("status"))
            // The society's first by-laws had a second person; only the lawful act adds a row.
            assertEquals(
                listOf("HIGH" to false, "HIGH" to true),
                dsl.selfApprovals(organisation, "bylaw.approve"),
            )
        }

        /** The two people a by-law version needs. */
        private inner class People(
            society: Society,
        ) {
            val maker = society.holder(MemberPermissions.BYLAW_PROPOSE)
            val checker = society.holder(MemberPermissions.BYLAW_APPROVE)
        }

        private fun limits(
            notice: Int,
            dormancy: Int,
        ): List<ProposedParameter> =
            listOf(
                RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS to notice,
                RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS to dormancy,
            ).map { (key, value) ->
                ProposedParameter(key, null, value.toString(), "LN 82 of 2020, reg 23(6)")
            }

        private fun onlyVersion(people: People): JsonNode =
            get(people.maker, ApiPaths.BYLAWS).expect(200).required("items").single()

        private fun decide(
            people: People,
            id: UUID,
        ): ResultActionsDsl = send(people.checker, "${ApiPaths.BYLAWS}/$id/approve", "{}")

        private fun propose(
            people: People,
            rules: Rules,
            notice: Int,
            dormancy: Int,
        ): ResultActionsDsl = send(people.maker, ApiPaths.BYLAWS, body(rules, notice, dormancy))

        private fun body(
            rules: Rules,
            notice: Int,
            dormancy: Int,
        ): String =
            """
            {"effective_from": "${format(TODAY.plusDays(1))}", "parameters": [
              {"parameter_key": "entrance_fee",
               "value": {"amount": "0", "currency": "${rules.currency}"}},
              {"parameter_key": "exit_notice_days", "value": $notice},
              {"parameter_key": "dormancy_months", "value": $dormancy},
              {"parameter_key": "allowed_member_types", "value": ["INDIVIDUAL"]}]}
            """.trimIndent()

        private fun format(date: LocalDate): String =
            date.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))
    }

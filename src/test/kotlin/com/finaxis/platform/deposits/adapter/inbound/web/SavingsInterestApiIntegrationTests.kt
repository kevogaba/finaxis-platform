package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals

/** Full-stack proof of the read of a savings product's daily interest (#592, ADR 0068 N5). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class SavingsInterestApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        private val task: DepositInterestTask,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        @Test
        fun `the days of a product are read newest first by who may read the product`() {
            val society = fixture.society(interestTax = "15")
            val member = fixture.member(society, "M-0001")
            val account = fixture.openSavings(society, member)
            fixture.credit(society, member, CreditTarget.Account(account), "36500")
            fixture.moveTo(society, society.today.plusDays(2))
            task.dayLeft(society.id, society.today.plusDays(1))
            val reader = society.officer(DepositPermissions.SAVINGS_PRODUCT_VIEW)

            val page = read(reader, society.savings, 200)

            val days = page.required("items").values().toList()
            assertEquals(listOf("02-06-2093", "01-06-2093"), days.map { it.text("accrued_on") })
            val newest = days.first()
            assertEquals("POSTED", newest.text("status"))
            assertEquals("3.00", newest.text("posted_amount"))
            assertEquals("0.00", newest.text("not_taken_back_amount"))
            assertEquals("KES", newest.text("currency_code"))
            assertEquals(society.branch.toString(), newest.text("branch_id"))
            assertEquals(1, newest.required("accounts").asInt())

            val second = read(reader, society.savings, 200, "?page=1&size=1")
            assertEquals(
                "01-06-2093",
                second
                    .required("items")
                    .values()
                    .single()
                    .text("accrued_on"),
            )
            read(reader, society.savings, 400, "?size=101")
            read(reader, society.bosa, 404)
            read(reader, fixture.society().savings, 404)
            read(society.officer(DepositPermissions.BOSA_PRODUCT_VIEW), society.savings, 403)
        }

        private fun read(
            by: AppPrincipalAuthenticationToken,
            product: UUID,
            expected: Int,
            query: String = "",
        ): JsonNode {
            val path = "${ApiPaths.SAVINGS_PRODUCTS}/$product/interest-runs$query"
            val response = mockMvc.get(path) { with(authentication(by)) }.andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.text(field: String): String = required(field).asString()

        /** The token holds the code that is asked for: it is the service that must refuse. */
        private fun Society.officer(code: String): AppPrincipalAuthenticationToken {
            val person = fixture.officer(id, code)
            return AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = person,
                    keycloakSubject = "subject-$person",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$person@deposits.test",
                    fullName = "Deposit officer",
                    permissions = setOf(DepositPermissions.SAVINGS_PRODUCT_VIEW),
                ),
            )
        }
    }

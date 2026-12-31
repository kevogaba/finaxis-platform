package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the loan reads (#609, ADR 0069 N9): what is owed, the schedule and what
 * happened, page by page, and only at the branches the reader may see.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanAccountApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
    ) {
        private val fixture = LoanAccountFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, emptySet())

        @Test
        fun `a loan says what is owed, what is due and what happened to it`() {
            val at = fixture.office()
            val loan = fixture.paidOut(at)
            val fee = LoanParts(fees = BigDecimal("40.5"))
            fixture.move(at, loan, LoanPostingEvent.LOAN_CHARGE_DUE, fee)
            val paid = LoanParts(principal = BigDecimal("-500"))
            fixture.move(at, loan, LoanPostingEvent.LOAN_REPAID, paid)
            val reader = reader(at)

            val read = read(at, reader, "/${loan.id}").expect(200)
            assertEquals(loan.loanNumber, read.text("loan_number"))
            assertEquals("ACTIVE", read.text("status"))
            assertEquals("12", read.text("annual_rate_percent"))
            assertEquals(at.tenant.today.asApiDate(), read.text("disbursed_on"))
            val owed = read.required("owed")
            assertEquals(
                listOf("11500.00", "0.00", "40.50", "0.00", "11540.50"),
                listOf("principal", "interest", "fees", "penalty", "total").map(owed::text),
            )

            val schedule = read(at, reader, "/${loan.id}/schedule?page=1&size=5").expect(200)
            assertEquals(
                listOf("6", "7", "8", "9", "10"),
                schedule.items().map { it.text("number") },
            )
            assertEquals("1120.00", schedule.items().first().text("total_due"))
            assertEquals("12", schedule.required("page").text("total_items"))

            val movements = read(at, reader, "/${loan.id}/movements?size=2").expect(200)
            assertEquals(
                listOf("REPAYMENT", "FEE"),
                movements.items().map { it.text("movement_type") },
            )
            val repayment = movements.items().first()
            assertEquals("RECEIPT", repayment.text("paid_from"))
            assertEquals("-500.00", repayment.required("parts").text("principal"))
            assertEquals("3", movements.required("page").text("total_items"))
        }

        @Test
        fun `the list is filtered and paged`() {
            val at = fixture.office()
            val member = fixture.lending.member(at.tenant)
            val first = fixture.paidOut(at, member)
            val second = fixture.paidOut(at)
            val third = fixture.paidOut(at, member)
            dsl
                .update(LOAN_BALANCE)
                .set(LOAN_BALANCE.DAYS_PAST_DUE, 3)
                .set(LOAN_BALANCE.PAST_DUE_SINCE, at.tenant.today.minusDays(3))
                .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(second.id))
                .execute()
            val reader = reader(at)

            assertEquals(listOf(third.id, second.id), list(at, reader, "?size=2"))
            assertEquals(listOf(first.id), list(at, reader, "?size=2&page=1"))
            assertEquals(listOf(third.id, first.id), list(at, reader, "?member_id=$member"))
            assertEquals(listOf(second.id), list(at, reader, "?late=true"))
            assertEquals(emptyList(), list(at, reader, "?status=CLOSED"))
            read(at, reader, "?size=101").expect(400)
        }

        @Test
        fun `a reader of one branch sees its loans only`() {
            val at = fixture.office()
            val other = MemberSchemaFixture(dsl).branch(at.tenant.id, "OTHER")
            val here = fixture.paidOut(at, branch = other)
            val elsewhere = fixture.paidOut(at)
            val reader = fixture.lending.outsider()
            withRequestContext {
                TenantAdminOrganisationFixture(
                    context.getBean(OrganisationProvisioningService::class.java),
                    dsl,
                ).grantBranchPermissionsWithViews(
                    at.tenant.id,
                    other,
                    reader,
                    LendingPermissions.LOAN_VIEW,
                )
            }

            assertEquals(listOf(here.id), list(at, reader))
            read(at, reader, "?branch_id=${at.tenant.branch}").expect(403)
            listOf("", "/schedule", "/movements", "/disbursements").forEach { path ->
                read(at, reader, "/${here.id}$path").expect(200)
                read(at, reader, "/${elsewhere.id}$path").expect(403)
                read(at, reader, "/${uuidV7()}$path").expect(403)
                // Only somebody who sees them all is told that there is none.
                read(at, reader(at), "/${uuidV7()}$path").expect(404)
            }
            assertTrue(list(at, reader(at)).containsAll(listOf(here.id, elsewhere.id)))
            read(at, fixture.lending.outsider(), "").expect(403)
        }

        private fun reader(at: Office): UUID =
            fixture.lending.officer(at.tenant.id, LendingPermissions.LOAN_VIEW)

        private fun list(
            at: Office,
            person: UUID,
            query: String = "",
        ): List<UUID> = read(at, person, query).expect(200).items().map { it.id() }

        private fun read(
            at: Office,
            person: UUID,
            path: String,
        ) = api.get(at.tenant.id, person, "${ApiPaths.LOANS}$path")
    }

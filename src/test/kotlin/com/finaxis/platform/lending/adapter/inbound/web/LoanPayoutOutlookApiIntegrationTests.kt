package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.text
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

/** What a payout would come to, told before anybody pays the loan out (#603, ADR 0069 N13). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanPayoutOutlookApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val api =
            LendingApi(mockMvc, codec, AUTHORITIES, LoanPayoutFixture.branchOf(dsl))
        private val fixture = LoanPayoutFixture(context, dsl, database, api)

        @Test
        fun `it tells what the payout then does`() {
            val at = fixture.office()
            fixture.charge(at) { value = BigDecimal("2") }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)

            val told = outlook(at, id, payer).expect(200)

            assertEquals(0, dsl.fetchCount(LOAN_ACCOUNT, LOAN_ACCOUNT.ORGANISATION_ID.eq(at.org)))
            val paid = fixture.payOut(at, id, payer).expect(201).required("disbursement")
            assertEquals(paid.text("net_amount"), told.text("net"))
            assertEquals("49000.00", told.text("net"))
            assertEquals("50000.00" to "50000.00", told.text("amount") to told.text("available"))
            assertEquals(1, told.required("charges").size())
            assertEquals(12, told.required("instalments").size())
            assertEquals("false", told.text("parts_allowed"))
            assertTrue(told.required("payer_bar").isNull)
            outlook(at, id, payer).refused(409, "lending.loan_fully_paid_out")
        }

        @Test
        fun `a part is told too, before and after an earlier one`() {
            val at = fixture.office { tranchesAllowed = true }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)

            val first = outlook(at, id, payer, "?amount=20000").expect(200)
            assertEquals("20000.00" to "50000.00", first.text("net") to first.text("available"))
            assertEquals("true", first.text("parts_allowed"))
            fixture.payOut(at, id, payer, more = mapOf("amount" to "20000")).expect(201)

            val rest = outlook(at, id, payer).expect(200)
            assertEquals("30000.00" to "30000.00", rest.text("amount") to rest.text("available"))
            outlook(at, id, payer, "?amount=30000.01").expect(422)
        }

        @Test
        fun `no further part is told of a loan that is closed, and none is paid`() {
            val at = fixture.office { tranchesAllowed = true }
            val id = fixture.accepted(at).id
            val payer = fixture.payer(at)
            fixture.payOut(at, id, payer, more = mapOf("amount" to "20000")).expect(201)
            dsl
                .update(LOAN_ACCOUNT)
                .set(LOAN_ACCOUNT.STATUS, "CLOSED")
                .set(LOAN_ACCOUNT.CLOSED_ON, at.tenant.today)
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(at.org))
                .execute()

            outlook(at, id, payer).refused(409, "lending.loan_not_active")
            fixture.payOut(at, id, payer).refused(409, "lending.loan_not_active")
        }

        @Test
        fun `whoever approved it is told that another has to pay it out`() {
            val at = fixture.office()
            val offered = fixture.accepted(at)

            val told = outlook(at, offered.id, offered.approver).expect(200)

            assertEquals("APPROVED_LAST", told.text("payer_bar"))
        }

        @Test
        fun `it is there for an accepted loan only, and for who may see it`() {
            val at = fixture.office()
            val offered = fixture.offered(at).id
            val reader = fixture.reviews.officer(at, LendingPermissions.LOAN_VIEW)
            outlook(at, offered, reader).refused(409, "lending.application_wrong_state")

            val id = fixture.accepted(at).id
            outlook(at, id, reader).expect(200)
            outlook(
                at,
                id,
                fixture.reviews.offices.lending
                    .outsider(),
            ).expect(403)
            val foreign = fixture.office()
            outlook(foreign, id, fixture.payer(foreign)).expect(404)
        }

        private val Office.org: UUID get() = tenant.id

        private fun outlook(
            at: Office,
            id: UUID,
            person: UUID,
            query: String = "",
        ) = fixture.reviews.read(at, id, "/payout-outlook$query", person)

        private companion object {
            val AUTHORITIES =
                setOf(LendingPermissions.APPLICATION_CAPTURE, LendingPermissions.LOAN_DISBURSE)
        }
    }

package com.finaxis.platform.creditrisk.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.creditrisk.GuaranteeFixture
import com.finaxis.platform.creditrisk.adapter.outbound.persistence.JooqCreditRiskPersonalData
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.jooq.tables.references.GUARANTEE
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.id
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Members who stand for the loan of another (#625, ADR 0070 N2): asked while it is decided on,
 * their money held from the acceptance of the offer, and never more of it than is free.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class GuaranteeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        private val context: ApplicationContext,
    ) {
        private val fixture = GuaranteeFixture(context, dsl, database, mockMvc)
        private val api = fixture.api

        @Test
        fun `a guarantor stands for what they have free, and for no loan of their own`() {
            val at = fixture.office()
            val borrower = fixture.member(at, "90000")
            val application = fixture.application(at, borrower)
            val officer = fixture.officer(at)
            val guarantor = fixture.member(at, "30000")
            fixture.deposit(at, guarantor, "10000", "FOSA")

            fixture
                .ask(at, officer, application, guarantor, "40000.01")
                .refused(409, "creditrisk.guarantor_money_too_low")
            fixture
                .ask(at, officer, application, borrower, "100")
                .refused(422, "creditrisk.guarantor_is_borrower")
            fixture
                .ask(at, officer, application, UUID.randomUUID(), "100")
                .refused(422, "creditrisk.member_not_found")
            listOf("0", "1.005").forEach {
                fixture
                    .ask(at, officer, application, guarantor, it)
                    .refused(422, "creditrisk.amount_invalid")
            }
            fixture.ask(at, officer, application, guarantor, "-1").expect(400)

            fixture.ask(at, officer, application, guarantor, "40000").expect(201)
            fixture
                .ask(at, officer, application, guarantor, "1")
                .refused(409, "creditrisk.guarantee_exists")
            assertAmount("0", fixture.held(guarantor))
        }

        @Test
        fun `a promise counts once the member agreed, and then against the next one`() {
            val at = fixture.office()
            val guarantor = fixture.member(at, "50000")
            val officer = fixture.officer(at)
            val first = fixture.application(at)
            val second = fixture.application(at)
            val asked =
                listOf(first, second).map {
                    fixture.ask(at, officer, it, guarantor, "50000").expect(201).id()
                }

            fixture.agree(at, asked.first()).expect(200)

            fixture.agree(at, asked.last()).expect(409)
            fixture
                .ask(at, officer, fixture.application(at), guarantor, "1")
                .refused(409, "creditrisk.guarantor_money_too_low")
        }

        @Test
        fun `the money is held at acceptance, and who never agreed is let go`() {
            val at = fixture.office()
            val application = fixture.application(at)
            val guarantors = List(2) { fixture.member(at, "40000") }
            val silent = fixture.member(at, "10000")
            val unanswered =
                fixture
                    .ask(at, fixture.officer(at), application, silent, "10000")
                    .expect(201)
                    .id()
            val first = fixture.agreed(at, application, guarantors.first(), "30000")
            fixture.confirm(at, application).refused(409, "lending.security_not_met")
            val second = fixture.agreed(at, application, guarantors.last(), "20000")
            fixture.offer(at, application)
            guarantors.forEach { assertAmount("0", fixture.held(it)) }

            fixture.loans.accept(at, application).expect(200)

            assertAmount("30000", fixture.held(guarantors.first()))
            assertAmount("20000", fixture.held(guarantors.last()))
            assertAmount("0", fixture.held(silent))
            assertEquals(
                listOf("ACTIVE", "ACTIVE", "CANCELLED"),
                listOf(first, second, unanswered).map(fixture::status),
            )
            val free =
                context
                    .getBean(DepositPositions::class.java)
                    .of(at.tenant.id, guarantors.first())
                    .bosa
                    .sumOf { it.available }
            assertAmount("10000", free)

            fixture.loans
                .payOut(at, application, fixture.loans.payer(at))
                .expect(201)
            assertTrue(row(first).loanAccountId != null)
        }

        @Test
        fun `money that has gone since is found when the offer is accepted`() {
            val at = fixture.office()
            val guarantor = fixture.member(at, "50000")
            val application = fixture.application(at)
            val guarantee = fixture.agreed(at, application, guarantor, "50000")
            fixture.offer(at, application)
            fixture.hold(guarantor, "49999")

            fixture.loans.accept(at, application).refused(409, "lending.security_not_met")

            assertEquals("REQUESTED", fixture.status(guarantee))
            assertAmount("0", fixture.held(guarantor))
        }

        @Test
        fun `a request is taken back until money is held, and a loan given up frees it`() {
            val at = fixture.office()
            val officer = fixture.officer(at)
            val application = fixture.application(at)
            val guarantor = fixture.member(at, "50000")
            val asked =
                fixture.ask(at, officer, application, guarantor, "50000").expect(201).id()
            fixture.act(at, officer, asked, "cancel").expect(200)
            fixture
                .act(at, officer, asked, "cancel")
                .refused(409, "creditrisk.guarantee_not_requested")
            fixture.agree(at, asked).expect(409)

            val (accepted, held) = fixture.accepted(at, guarantor)
            fixture
                .act(at, officer, held, "cancel")
                .refused(409, "creditrisk.guarantee_not_requested")
            fixture
                .ask(at, officer, accepted, fixture.member(at, "100"), "100")
                .refused(409, "creditrisk.application_not_open")

            val version = fixture.loans.reviews.version(accepted)
            val body = mapOf("row_version" to version, "reason" to "The cow was sold")
            api
                .post(
                    at.tenant.id,
                    at.captor,
                    "${LoanReviewFixture.PATH}/$accepted/withdraw",
                    body,
                ).expect(200)

            assertEquals("RELEASED", fixture.status(held))
            assertAmount("0", fixture.held(guarantor))
        }

        @Test
        fun `another guarantor takes over once they agreed and somebody approved`() {
            val at = fixture.office()
            val officer = fixture.officer(at)
            val (old, new) = List(2) { fixture.member(at, "60000") }
            val (application, held) = fixture.accepted(at, old)
            fixture.loans.payOut(at, application, fixture.loans.payer(at)).expect(201)
            val path = "substitutions"

            fixture
                .act(at, officer, held, path, asking(new, "49999"))
                .refused(422, "creditrisk.replacement_too_small")
            val proposed =
                fixture.act(at, officer, held, path, asking(new, "50000")).expect(201).id()
            fixture
                .act(at, officer, proposed, "approve")
                .refused(409, "creditrisk.consent_missing")
            fixture
                .act(at, officer, held, "approve")
                .refused(409, "creditrisk.not_a_substitution")
            fixture.agree(at, proposed).expect(200)

            fixture.act(at, officer, proposed, "approve").expect(200)

            assertEquals("RELEASED" to "ACTIVE", fixture.status(held) to fixture.status(proposed))
            assertAmount("0", fixture.held(old))
            assertAmount("50000", fixture.held(new))
            // The switch is off until a society turns it on (owner decision), and the row says so.
            assertEquals(true, row(proposed).selfApproved)
            assertEquals(row(held).loanAccountId, row(proposed).loanAccountId)
        }

        @Test
        fun `a society may want a second person, and an interested one never approves`() {
            val at = fixture.office()
            val lending = fixture.loans.reviews.offices.lending
            lending.switchOn(at.tenant, "require_maker_checker_for_guarantee_substitutions")
            val (proposer, related) = List(2) { fixture.officer(at) }
            val (old, new, borrower) = List(3) { fixture.member(at, "50000") }
            val (_, held) = fixture.accepted(at, old, borrower)
            val proposed =
                fixture
                    .act(at, proposer, held, "substitutions", asking(new, "50000"))
                    .expect(201)
                    .id()
            fixture.agree(at, proposed).expect(200)
            fixture.insider(at, borrower, related)

            fixture
                .act(at, proposer, proposed, "approve")
                .refused(403, "creditrisk.self_decision")
            fixture
                .act(at, related, proposed, "approve")
                .refused(403, "creditrisk.interest_in_loan")
            fixture.act(at, fixture.officer(at), proposed, "approve").expect(200)

            assertEquals(false, row(proposed).selfApproved)
        }

        @Test
        fun `a guarantee is read with the loan it is for, and by whom it concerns`() {
            val at = fixture.office()
            val guarantor = fixture.member(at, "50000")
            val (application, held) = fixture.accepted(at, guarantor)
            val reader = fixture.officer(at, CreditRiskPermissions.GUARANTEE_VIEW)

            val detail = api.get(at.tenant.id, reader, "$PATH/$held").expect(200)

            assertEquals("50000.00", detail.required("loan").text("principal"))
            assertEquals("ACCEPTED", detail.required("loan").text("phase"))
            assertEquals("12", detail.required("loan").required("instalments").asString())
            assertEquals("CONFIRMED", detail.required("guarantee").text("consent"))
            assertEquals("50000.00", detail.required("liens").single().text("amount"))
            assertEquals("PLACED", detail.required("movements").single().text("type"))
            mapOf(
                "guarantor_member_id=$guarantor" to 1,
                "borrower_member_id=$guarantor" to 0,
                "loan_application_id=$application&status=ACTIVE" to 1,
                "status=RELEASED" to 0,
            ).forEach { (query, count) ->
                val page = api.get(at.tenant.id, reader, "$PATH?$query").expect(200)
                assertEquals(count, page.required("items").size(), query)
            }
            val stranger = fixture.officer(at, LendingPermissions.LOAN_VIEW)
            api.get(at.tenant.id, stranger, PATH).expect(403)
            api.get(at.tenant.id, stranger, "$PATH/$held").expect(403)
            fixture.act(at, reader, held, "cancel").expect(403)
        }

        @Test
        fun `another tenant's guarantee is not there`() {
            val at = fixture.office()
            val (application, held) = fixture.accepted(at, fixture.member(at, "50000"))
            val foreign = fixture.office()
            val officer = fixture.officer(foreign)
            val member = fixture.member(foreign, "50000")

            api.get(foreign.tenant.id, officer, "$PATH/$held").expect(404)
            listOf("cancel", "approve").forEach {
                fixture.act(foreign, officer, held, it).expect(404)
            }
            fixture.act(foreign, officer, held, "substitutions", asking(member, "1")).expect(404)
            fixture.ask(foreign, officer, application, member, "1").expect(404)
        }

        @Test
        fun `an access export tells both members, and neither who the other is`() {
            val at = fixture.office()
            val (guarantor, borrower) = List(2) { fixture.member(at, "50000") }
            fixture.accepted(at, guarantor, borrower)

            assertEquals(listOf("GUARANTEE_GIVEN"), exported(at, guarantor, borrower))
            assertEquals(listOf("GUARANTEE_RECEIVED"), exported(at, borrower, guarantor))
        }

        /** The kinds of guarantee in the export of [member], which never names [other]. */
        private fun exported(
            at: Office,
            member: UUID,
            other: UUID,
        ): List<String> {
            val entries =
                context
                    .getBean(JooqCreditRiskPersonalData::class.java)
                    .of(at.tenant.id, member)
            assertFalse("$other" in "$entries")
            return entries.map { it.kind }
        }

        private fun asking(
            guarantor: UUID,
            amount: String,
        ) = mapOf("guarantor_member_id" to guarantor, "amount" to amount)

        private fun row(id: UUID) = dsl.fetchSingle(GUARANTEE, GUARANTEE.ID.eq(id))

        private fun assertAmount(
            expected: String,
            actual: BigDecimal,
        ) = assertEquals(0, expected.toBigDecimal().compareTo(actual), "$expected but $actual")

        private companion object {
            const val PATH = ApiPaths.GUARANTEES
        }
    }

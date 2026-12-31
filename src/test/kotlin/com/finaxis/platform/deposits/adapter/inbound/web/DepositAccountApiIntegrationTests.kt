package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.adapter.outbound.persistence.JooqDepositPersonalData
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.records.AuditEventRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.payments.adapter.inbound.web.withoutIdsAndTimes
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of the deposit account routes (#588, ADR 0068 D3, D4, N3, N4, N13, N16): who
 * opens, reads and changes an account of each family, that neither family's people reach the
 * other's, and that an account is frozen only by two people unless the tenant decides otherwise.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositAccountApiIntegrationTests
    @Autowired
    @Suppress("LongParameterList") // What the fixture and the assertions read.
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val personalData: JooqDepositPersonalData,
        private val transactionManager: PlatformTransactionManager,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        @Test
        fun `a member has one account of a BOSA product and any number of savings accounts`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val officer = society.officer(BOSA_MAINTAIN, SAVINGS_MAINTAIN)

            val opened = openBosa(officer, society, member).expect(201)
            assertEquals("D-M-0001-DEP", opened.text("account_number"))
            refused(409, "deposits.account_exists") { openBosa(officer, society, member) }

            val numbers =
                List(2) { openSavings(officer, society, member).expect(201) }
                    .map { it.text("account_number") }
            assertEquals(listOf("S-M-0001-SAV", "S-M-0001-SAV-2"), numbers)

            val listed = get(officer, "$SAVINGS?member_id=$member").expect(200).items()
            assertEquals(numbers, listed.map { it.text("account_number") })
            assertEquals(listOf("0.00", "0.00"), listed.map { it.text("balance") })
            val bosa = get(officer, "$BOSA/${opened.id()}").expect(200)
            assertEquals("OPEN", bosa.text("status"))
            assertEquals(format(society.today), bosa.text("opened_on"))
        }

        @Test
        fun `an account is found by its number or by its member's`() {
            val society = fixture.society()
            val officer = society.officer(BOSA_MAINTAIN, SAVINGS_MAINTAIN)
            val member = fixture.member(society, "M-0001")
            // A number that only starts as the member's does is another member's.
            val other = fixture.member(society, "M-00012")
            listOf(member, member, other).forEach {
                openSavings(officer, society, it).expect(201)
            }
            openBosa(officer, society, member).expect(201)

            fun found(
                list: String,
                number: String,
            ) = get(officer, "$list?number=$number").expect(200).items().map {
                it.text("account_number")
            }
            assertEquals(listOf("S-M-0001-SAV", "S-M-0001-SAV-2"), found(SAVINGS, "m-0001"))
            assertEquals(listOf("S-M-0001-SAV-2"), found(SAVINGS, " S-M-0001-SAV-2 "))
            assertEquals(listOf("D-M-0001-DEP"), found(BOSA, "M-0001"))
            listOf("M-000", "D-M-0001-DEP", "M_0001", "%").forEach {
                assertEquals(emptyList(), found(SAVINGS, it), it)
            }
            assertEquals(3, found(SAVINGS, "").size)
        }

        @Test
        fun `an account is opened for an active member and a product in force only`() {
            val society = fixture.society()
            val officer = society.officer(BOSA_MAINTAIN, SAVINGS_MAINTAIN)
            val member = fixture.member(society, "M-0001")
            val bare =
                fixture.productWithoutTerms(
                    society,
                    SavingsPolicy,
                    DepositProductType.ORDINARY,
                    "BARE",
                )

            listOf("EXITING", "DORMANT", "SUSPENDED").forEachIndexed { index, status ->
                val other = fixture.member(society, "M-010$index", status)
                refused(409, "deposits.member_not_eligible") { openBosa(officer, society, other) }
            }
            openBosa(officer, society, fixture.member(society, null, "DRAFT")).expect(404)
            openBosa(officer, society, uuidV7()).expect(404)
            refused(409, "deposits.product_not_in_force") {
                openSavings(officer, society, member, product = bare)
            }
            refused(422, "deposits.product_unknown") {
                openSavings(officer, society, member, product = society.bosa)
            }
            refused(422, "deposits.product_unknown") {
                openSavings(officer, society, member, product = fixture.society().savings)
            }
        }

        @Test
        fun `one family's codes open nothing of the other's, even for a holder of its id`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val both = society.officer(BOSA_MAINTAIN, SAVINGS_MAINTAIN)
            val bosa = openBosa(both, society, member).expect(201).id()
            val savings = openSavings(both, society, member).expect(201).id()
            val savingsOnly = society.officer(SAVINGS_MAINTAIN, DepositPermissions.SAVINGS_APPROVE)

            listOf(BOSA, "$BOSA/$bosa", "$BOSA/$bosa/movements", BOSA_REQUESTS).forEach {
                get(savingsOnly, it).expect(403)
            }
            openBosa(savingsOnly, society, member).expect(403)
            // By the other family's route the id is unknown, whoever asks.
            get(both, "$SAVINGS/$bosa").expect(404)
            get(both, "$BOSA/$savings").expect(404)
            ask(both, "$SAVINGS/$bosa").expect(404)
            get(savingsOnly, "$SAVINGS/$savings").expect(200)
        }

        @Test
        fun `a branch officer works in their own branch alone`() {
            val society = fixture.society()
            val two = fixture.branch(society.id, "TWO")
            val here = fixture.member(society, "M-0001")
            val there = fixture.member(society, "M-0002", branch = two)
            val all = society.officer(BOSA_MAINTAIN)
            val officer = society.officer(BOSA_MAINTAIN, branch = two)
            val hidden = openBosa(all, society, here).expect(201).id()

            openBosa(officer, society, there).expect(201)
            openBosa(officer, society, here).expect(403)
            val numbers = get(officer, BOSA).expect(200).items().map { it.text("account_number") }
            assertEquals(listOf("D-M-0002-DEP"), numbers)
            get(officer, "$BOSA?branch_id=${society.branch}").expect(403)
            listOf("$BOSA/$hidden", "$BOSA/$hidden/movements", "$BOSA/${uuidV7()}")
                .forEach { get(officer, it).expect(403) }
            ask(officer, "$BOSA/$hidden").expect(403)
            assertEquals(1, get(all, "$BOSA?branch_id=$two").expect(200).items().size)
            assertEquals(0, get(all, "$BOSA?status=CLOSED").expect(200).items().size)
            get(fixture.society().officer(BOSA_MAINTAIN), "$BOSA/$hidden").expect(404)
        }

        @Test
        fun `movements are listed newest first with what they were for`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000", "receipt-1")
            fixture.contribute(society, member, "19.99", "receipt-2")
            val reader = society.officer(DepositPermissions.BOSA_DEPOSIT_VIEW)

            val account = get(reader, "$BOSA?member_id=$member").expect(200).items().single()
            assertEquals("1019.99", account.text("balance"))
            val rows = get(reader, "$BOSA/${account.id()}/movements").expect(200).items()

            assertEquals(listOf("19.99", "1000.00"), rows.map { it.text("amount") })
            assertEquals(listOf("receipt-2", "receipt-1"), rows.map { it.text("source_reference") })
            assertEquals(format(society.today), rows.first().text("value_date"))
        }

        @Test
        fun `what a member agreed to pay each month is added to, never rewritten`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val officer = society.officer(BOSA_MAINTAIN)
            val account = openBosa(officer, society, member, "1000").expect(201).id()
            val month = society.today.withDayOfMonth(1)
            val path = "$BOSA/$account/contribution-plans"

            fun agree(
                amount: String,
                from: LocalDate,
            ) = send(
                officer,
                path,
                mapOf("monthly_amount" to amount, "effective_from" to format(from)),
            )
            agree("1500", month.plusMonths(1)).expect(201)
            agree("1200", month).expect(201)
            listOf(month.minusMonths(1), month.plusDays(1), month.plusMonths(13)).forEach {
                refused(422, "deposits.plan_start_invalid") { agree("1500", it) }
            }
            refused(422, "deposits.amount_invalid") { agree("1500.001", month) }

            val plans = get(officer, path).expect(200).items()
            assertEquals(
                listOf("1500.00", "1200.00", "1000.00"),
                plans.map { it.text("monthly_amount") },
            )
            val audited = audits(society, "deposit_account.contribution_plan")
            assertEquals(3, audited.size)
            assertTrue(audited.none { "1200" in "${it.metadataJsonb}".withoutIdsAndTimes() })
        }

        @Test
        fun `the member chooses where the yearly interest goes`() {
            val society = fixture.society()
            val officer = society.officer(BOSA_MAINTAIN)
            val account =
                openBosa(officer, society, fixture.member(society, "M-0001")).expect(201).id()

            fun choose(route: String?) =
                send(
                    officer,
                    "$BOSA/$account/interest-route",
                    mapOf("interest_route" to route),
                    HttpMethod.PUT,
                ).expect(200)
            choose("SAVINGS")
            assertEquals("SAVINGS", get(officer, "$BOSA/$account").expect(200).route())
            choose(null)
            assertEquals("null", get(officer, "$BOSA/$account").expect(200).route())
        }

        @Test
        fun `a child's account names the child to nobody but its own reader`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val children =
                fixture.product(
                    society.tenant,
                    SavingsPolicy,
                    DepositProductType.CHILDREN,
                    "KID",
                )
            val officer = society.officer(SAVINGS_MAINTAIN)
            val child = mapOf("name" to "Asha Wanjiru", "born_on" to "01-02-2085")
            refused(422, "deposits.account_details_invalid") {
                openSavings(officer, society, member, children)
            }
            refused(422, "deposits.account_details_invalid") {
                openSavings(officer, society, member, details = mapOf("child" to child))
            }

            val opened =
                openSavings(officer, society, member, children, mapOf("child" to child))
                    .expect(201)
            assertFalse("Asha" in opened.toString())
            val id = opened.id()
            val read = get(officer, "$SAVINGS/$id").expect(200)
            assertEquals("Asha Wanjiru", read.required("child").text("name"))
            assertEquals("01-02-2085", read.required("child").text("born_on"))
            assertFalse("Asha" in get(officer, SAVINGS).expect(200).toString())
            val row = dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.ID.eq(id))
            assertFalse("Asha" in row.toString() || "2085" in "${row.beneficiaryBornOnEnc}")
            assertTrue(audits(society, "deposit_account.open").none { "Asha" in "$it" })

            val details = mapOf("name" to "Fees", "child" to child + ("name" to "Baraka"))
            send(officer, "$SAVINGS/$id/details", details, HttpMethod.PUT).expect(200)
            val changed = get(officer, "$SAVINGS/$id").expect(200)
            assertEquals("Baraka", changed.required("child").text("name"))
            assertEquals("Fees", changed.required("account").text("name"))
        }

        @Test
        fun `an account is frozen by one person and another, and still takes money`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000")
            val (asker, checker) = society.approver() to society.approver()
            val account =
                get(asker, BOSA)
                    .expect(200)
                    .items()
                    .single()
                    .id()

            val asked = ask(asker, "$BOSA/$account").expect(201)
            assertFalse(asked.has("request_reason"))
            refused(409, "deposits.request_pending_exists") { ask(checker, "$BOSA/$account") }
            listOf("approve", "reject").forEach { verb ->
                refused(403, "deposits.request_self_decision") { decide(asker, asked.id(), verb) }
                val denied = audits(society, "deposit_account_request.$verb").single()
                assertEquals("DENIED", denied.outcome)
            }
            refused(403, "deposits.request_not_requester") {
                decide(checker, asked.id(), "withdraw")
            }
            assertEquals("OPEN", get(asker, "$BOSA/$account").expect(200).text("status"))

            decide(checker, asked.id(), "approve").expect(200)
            assertEquals("FROZEN", get(asker, "$BOSA/$account").expect(200).text("status"))
            val stored = get(asker, "$BOSA_REQUESTS/${asked.id()}").expect(200)
            assertEquals("Court order", stored.text("request_reason"))
            assertEquals("false", stored.text("self_approved"))
            fixture.contribute(society, member, "5")
            assertEquals("1005.00", get(asker, "$BOSA/$account").expect(200).text("balance"))
            refused(409, "deposits.request_not_possible") { ask(asker, "$BOSA/$account") }

            val release = ask(asker, "$BOSA/$account", "UNFREEZE").expect(201).id()
            decide(checker, release, "approve").expect(200)
            assertEquals("OPEN", get(asker, "$BOSA/$account").expect(200).text("status"))
            val written =
                audits(society, "deposit_account_request.create") +
                    audits(society, "deposit_account_request.approve")
            assertTrue(written.none { "Court order" in "$it" }, "no typed reason is audited")
        }

        @Test
        fun `a request is rejected with a reason or withdrawn, and the account stays open`() {
            val society = fixture.society()
            val (asker, checker) = society.approver() to society.approver()
            val account =
                openBosa(asker, society, fixture.member(society, "M-0001")).expect(201).id()

            ask(asker, "$BOSA/$account", reason = " ").expect(422)
            ask(asker, "$BOSA/$account", reason = "x".repeat(501)).expect(422)
            listOf("REACTIVATE", "END_TERM", "UNFREEZE").forEach { kind ->
                refused(409, "deposits.request_not_possible") {
                    ask(asker, "$BOSA/$account", kind)
                }
            }
            val rejected = ask(asker, "$BOSA/$account").expect(201).id()
            decide(checker, rejected, "reject", "No order seen").expect(200)
            refused(409, "deposits.request_not_pending") { decide(checker, rejected, "approve") }
            val withdrawn = ask(asker, "$BOSA/$account").expect(201).id()
            decide(asker, withdrawn, "withdraw").expect(200)

            val page = get(asker, BOSA_REQUESTS).expect(200).items()
            assertEquals(listOf("WITHDRAWN", "REJECTED"), page.map { it.text("status") })
            val one = get(asker, "$BOSA_REQUESTS?status=REJECTED").expect(200).items().single()
            assertEquals("No order seen", one.text("decision_reason"))
            assertEquals("OPEN", get(asker, "$BOSA/$account").expect(200).text("status"))
        }

        @Test
        fun `with the switch off the asker may approve, marked HIGH as their own`() {
            val society = fixture.society()
            fixture.switchRequests(society, on = false)
            val asker = society.approver()
            val account =
                openBosa(asker, society, fixture.member(society, "M-0001")).expect(201).id()
            val asked = ask(asker, "$BOSA/$account").expect(201).id()

            // Rejecting one's own request stays a withdrawal.
            refused(403, "deposits.request_self_decision") { decide(asker, asked, "reject") }
            decide(asker, asked, "approve").expect(200)

            val stored = get(asker, "$BOSA_REQUESTS/$asked").expect(200)
            assertEquals("true", stored.text("self_approved"))
            val approval = audits(society, "deposit_account_request.approve").single()
            assertEquals("HIGH", approval.severity)
            assertContains(approval.metadataJsonb.toString(), "selfApproved")
            val outsider = society.officer(BOSA_MAINTAIN)
            val release = ask(outsider, "$BOSA/$account", "UNFREEZE").expect(201).id()
            decide(outsider, release, "approve").expect(403)
        }

        @Test
        fun `savings are moved by their own code, once for each key`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val from = fixture.openSavings(society, member)
            val to = fixture.openSavings(society, member)
            val bosa = fixture.open(society, member, BosaPolicy, society.bosa)
            fixture.credit(society, member, CreditTarget.Account(from), "1000")
            val officer = society.officer(DepositPermissions.SAVINGS_TRANSFER)
            val move = mapOf("to_savings_account_id" to to, "amount" to "250.00")

            send(society.officer(SAVINGS_MAINTAIN), "$SAVINGS/$from/transfers", move).expect(403)
            val moved = send(officer, "$SAVINGS/$from/transfers", move).expect(201)
            assertEquals(format(society.today), moved.text("value_date"))
            val pay = mapOf("to_bosa_account_id" to bosa, "amount" to "50.00")
            send(officer, "$SAVINGS/$from/bosa-contributions", pay).expect(201)

            val rows = get(officer, "$SAVINGS/$from/movements").expect(200).items()
            assertEquals(
                listOf("-50.00", "-250.00", "1000.00"),
                rows.map { it.text("amount") },
            )
            assertEquals(moved.text("from_movement_id"), rows[1].text("id"))
            // No route of the other family moves money, by any path.
            send(officer, "$BOSA/$bosa/transfers", move).expect(404)
            refused(422, "deposits.destination_invalid") {
                send(officer, "$SAVINGS/$from/transfers", move + ("to_savings_account_id" to bosa))
            }
        }

        @Test
        fun `an export holds the member's deposits and an erasure leaves only the figures`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val bystander = fixture.member(society, "M-0002")
            val officer = society.approver()
            listOf(member, bystander).forEach {
                fixture.contribute(society, it, "1000")
                openSavings(officer, society, it, details = mapOf("name" to "Asha's fees"))
                    .expect(201)
            }
            val account = get(officer, "$BOSA?member_id=$member").expect(200).items().single()
            val asked = ask(officer, "$BOSA/${account.id()}", reason = "Paid by Asha").expect(201)
            decide(society.approver(), asked.id(), "reject", "Asha objects").expect(200)

            val before = personalData.of(society.id, member).associateBy { it.kind }
            assertEquals(setOf("MEMBER_DEPOSITS", "SAVINGS"), before.keys)
            val bosa = before.getValue("MEMBER_DEPOSITS")
            assertEquals("D-M-0001-DEP", bosa.accountNumber)
            assertEquals(listOf("1000.00"), bosa.entries.map { "${it.amount}" })
            assertEquals(listOf("Paid by Asha", "Asha objects"), bosa.notes)
            assertEquals(listOf("Asha's fees"), before.getValue("SAVINGS").notes)

            TransactionTemplate(transactionManager).executeWithoutResult {
                personalData.erase(society.id, member, society.cashier)
            }

            val after = personalData.of(society.id, member).associateBy { it.kind }
            assertEquals(bosa.entries, after.getValue("MEMBER_DEPOSITS").entries)
            assertEquals(
                listOf("[erased]", "[erased]"),
                after.getValue("MEMBER_DEPOSITS").notes,
            )
            assertEquals(emptyList(), after.getValue("SAVINGS").notes)
            val untouched = personalData.of(society.id, bystander).flatMap { it.notes }
            assertEquals(listOf("Asha's fees"), untouched)
        }

        private fun openBosa(
            by: AppPrincipalAuthenticationToken,
            society: Society,
            member: UUID,
            monthly: String? = null,
        ) = send(
            by,
            BOSA,
            mapOf(
                "member_id" to member,
                "bosa_product_id" to society.bosa,
                "monthly_amount" to monthly,
            ),
        )

        private fun openSavings(
            by: AppPrincipalAuthenticationToken,
            society: Society,
            member: UUID,
            product: UUID = society.savings,
            details: Map<String, Any?>? = null,
        ) = send(
            by,
            SAVINGS,
            mapOf(
                "member_id" to member,
                "savings_product_id" to product,
                "details" to details,
            ),
        )

        private fun ask(
            by: AppPrincipalAuthenticationToken,
            account: String,
            kind: String = "FREEZE",
            reason: String = "Court order",
        ) = send(by, "$account/requests", mapOf("kind" to kind, "reason" to reason))

        private fun decide(
            by: AppPrincipalAuthenticationToken,
            request: UUID,
            verb: String,
            reason: String = "No",
        ) = send(
            by,
            "$BOSA_REQUESTS/$request/$verb",
            if (verb == "reject") mapOf("reason" to reason) else null,
        )

        private fun send(
            by: AppPrincipalAuthenticationToken,
            path: String,
            body: Map<String, Any?>?,
            method: HttpMethod = HttpMethod.POST,
        ): ResultActionsDsl =
            mockMvc.request(method, path) {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(apiJsonCodec.mapper::writeValueAsString).orEmpty()
            }

        private fun get(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(by)) }

        private fun refused(
            status: Int,
            code: String,
            request: () -> ResultActionsDsl,
        ) = assertEquals(code, request().expect(status).text("code"))

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun audits(
            society: Society,
            action: String,
        ): List<AuditEventRecord> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.eq(action))
                .fetch()

        private fun JsonNode.items(): List<JsonNode> = required("items").values().toList()

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.id(): UUID = UUID.fromString(text("id"))

        /** The chosen interest route, `null` in words when there is none, sent or left out. */
        private fun JsonNode.route(): String =
            path("interest_route").let { if (it.isString) it.asString() else "null" }

        private fun format(date: LocalDate): String =
            date.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))

        private fun Society.approver() =
            officer(BOSA_MAINTAIN, DepositPermissions.BOSA_DEPOSIT_APPROVE, SAVINGS_MAINTAIN)

        /** The token's authorities hold every code: it is the services that must refuse. */
        private fun Society.officer(
            vararg codes: String,
            branch: UUID? = null,
        ): AppPrincipalAuthenticationToken {
            val person = fixture.officer(id, *codes, branch = branch)
            return AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = person,
                    keycloakSubject = "subject-$person",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = this.branch,
                    email = "$person@deposits.test",
                    fullName = "Deposit officer",
                    permissions =
                        setOf(
                            BOSA_MAINTAIN,
                            DepositPermissions.BOSA_DEPOSIT_APPROVE,
                            SAVINGS_MAINTAIN,
                            DepositPermissions.SAVINGS_APPROVE,
                            DepositPermissions.SAVINGS_TRANSFER,
                        ),
                ),
            )
        }

        private companion object {
            const val BOSA = ApiPaths.BOSA_ACCOUNTS
            const val BOSA_REQUESTS = ApiPaths.BOSA_ACCOUNT_REQUESTS
            const val SAVINGS = ApiPaths.SAVINGS_ACCOUNTS
            const val BOSA_MAINTAIN = DepositPermissions.BOSA_DEPOSIT_MAINTAIN
            const val SAVINGS_MAINTAIN = DepositPermissions.SAVINGS_MAINTAIN
        }
    }

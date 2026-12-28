package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositOpeningBooks
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/deposits/bosa-openings` and `/savings-openings` (#591, ADR 0068
 * N14): who states what members' accounts held, who reads it and what is refused. What the approval
 * then does is `DepositOpeningIntegrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositOpeningApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val preparation: OpeningBatchPreparationService,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        @Test
        fun `a society states each family in its own terms, and one never shows the other`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val member = fixture.member(society, "M-0001")

            state(maker, SAVINGS, batch, saved(society, member, "SAV-9", "400.5")).expect(200)
            val totals =
                state(
                    maker,
                    BOSA,
                    batch,
                    deposit(society, member, "48000") + ("monthly_amount" to "2000"),
                ).expect(200)

            val total = totals.required("totals").values().single()
            assertEquals(
                listOf("48000.00", "KES", society.branch.toString()),
                listOf("amount", "currency_code", "branch_id").map { total.text(it) },
            )
            assertEquals(1, total.required("accounts").asInt())
            val reader = society.officer(AccountingPermissions.OPENING_BALANCE_VIEW)
            assertEquals(totals, read(reader, BOSA, batch, "totals").expect(200))
            val deposits = read(reader, BOSA, batch, "lines").expect(200).items().single()
            assertEquals(
                listOf(member.toString(), "DEP", "48000.00", "2000.00"),
                listOf("member_id", "product_code", "amount", "monthly_amount")
                    .map { deposits.text(it) },
            )
            assertTrue(deposits.required("bosa_account_id").isNull)
            val savings = read(reader, SAVINGS, batch, "lines").expect(200).items().single()
            assertEquals(
                listOf("SAV-9", "400.50", "14-02-2090"),
                listOf("old_account_number", "amount", "last_activity_on")
                    .map { savings.text(it) },
            )

            val left = state(maker, BOSA, batch, deposit(society, member, "0")).expect(200)
            assertEquals(0, left.required("totals").size())
        }

        @Test
        fun `each statement leaves one audit row with a count and nothing of the member's`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val member = fixture.member(society, "M-0001")

            state(maker, SAVINGS, batch, saved(society, member, "SAV-SECRET", "98765.43"))
                .expect(200)

            val audit =
                dsl
                    .fetch(
                        AUDIT_EVENT,
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society.id)
                            .and(AUDIT_EVENT.ACTION.eq("deposit_opening.state")),
                    ).single()
            assertEquals("HIGH", audit.severity)
            listOf("98765.43", "SAV-SECRET").forEach { assertFalse(it in audit.toString(), it) }
        }

        @Test
        fun `only the maker of the batch states, and only a reader of openings reads`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val member = fixture.member(society, "M-0001")
            val another = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val reader = society.officer(AccountingPermissions.OPENING_BALANCE_VIEW)
            val stranger = society.officer(AccountingPermissions.JOURNAL_VIEW)
            val other = fixture.society()
            val outsider = other.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)

            mapOf(
                BOSA to { of: Society -> deposit(of, member, "10") },
                SAVINGS to { of: Society -> saved(of, member, "SAV-9", "10") },
            ).forEach { (route, line) ->
                state(another, route, batch, line(society)).expect(403)
                state(reader, route, batch, line(society)).expect(403)
                state(outsider, route, batch, line(other)).expect(404)
                listOf("lines", "totals").forEach {
                    read(stranger, route, batch, it).expect(403)
                    read(outsider, route, batch, it).expect(404)
                }
                assertEquals(0, read(maker, route, batch, "lines").expect(200).items().size)
            }
        }

        @Test
        fun `a malformed statement is refused, and a line at fault is named`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val member = fixture.member(society, "M-0001")
            val applicant = fixture.member(society, null, "DRAFT")
            val good = saved(society, member, "SAV-1", "10")

            state(maker, SAVINGS, batch).expect(400)
            state(maker, SAVINGS, batch, good + ("amount" to "-1")).expect(400)
            state(maker, SAVINGS, batch, good - "old_account_number").expect(400)
            state(maker, SAVINGS, batch, good + ("old_account_number" to " 1")).expect(400)
            state(maker, SAVINGS, batch, *Array(501) { good }).expect(400)
            listOf(
                "deposits.opening_line_repeated" to good,
                "deposits.member_not_eligible" to saved(society, applicant, "SAV-2", "10"),
                "deposits.member_not_eligible" to saved(society, uuidV7(), "SAV-2", "10"),
                "deposits.product_unknown" to good + ("savings_product_id" to society.bosa),
            ).forEach { (code, bad) ->
                val refused = state(maker, SAVINGS, batch, good, bad).expect(422)
                assertEquals(code, refused.text("code"))
                val violation = refused.required("violations").values().single()
                assertEquals("lines[1]", violation.text("field"))
            }
        }

        @Test
        fun `only the maker of the batch loads a file, checked first`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            fixture.member(society, "M-0001")
            val another = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val reader = society.officer(AccountingPermissions.OPENING_BALANCE_VIEW)
            val outsider =
                fixture.society().officer(AccountingPermissions.OPENING_BALANCE_PREPARE)

            mapOf(
                BOSA to "$BOSA_HEADER\nM-0001,DEP,10,",
                SAVINGS to "$SAVINGS_HEADER\nM-0001,SAV,OLD-1,10,,,,,,",
            ).forEach { (route, csv) ->
                import(another, route, batch, csv).expect(403)
                import(reader, route, batch, csv).expect(403)
                import(outsider, route, batch, csv).expect(404)
                import(maker, route, batch, "").expect(400)

                val checked = import(maker, route, batch, csv, checkOnly = true).expect(200)
                assertFalse(checked.required("loaded").asBoolean())
                assertEquals(0, checked.required("totals").size())
                assertEquals(0, read(maker, route, batch, "lines").expect(200).items().size)

                val loaded = import(maker, route, batch, csv).expect(200)
                assertTrue(loaded.required("loaded").asBoolean())
                assertEquals(checked.required("file_totals"), loaded.required("totals"))
                assertEquals(1, read(maker, route, batch, "lines").expect(200).items().size)
            }

            val refused = import(maker, BOSA, batch, "$BOSA_HEADER\nM-0002,DEP,10,").expect(200)
            assertEquals(1, refused.required("problem_count").asInt())
            val problem = refused.required("problems").values().single()
            assertEquals(
                2 to "member_unknown",
                problem.required("row").asInt() to problem.text("code"),
            )
        }

        private fun import(
            by: AppPrincipalAuthenticationToken,
            route: String,
            batch: UUID,
            csv: String,
            checkOnly: Boolean = false,
        ): ResultActionsDsl =
            mockMvc.post("$route/$batch/import") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    apiJsonCodec.mapper.writeValueAsString(
                        mapOf("csv" to csv, "check_only" to checkOnly),
                    )
            }

        private fun draft(
            society: Society,
            maker: AppPrincipalAuthenticationToken,
        ): UUID {
            val person = maker.principal.userId
            return fixture.asOfficer(society, person, society.branch) {
                preparation
                    .create(
                        AccountingContext(society.id, null, person),
                        DepositOpeningBooks.OPENING_DATE,
                        "Deposits",
                    ).id
            }
        }

        private fun deposit(
            society: Society,
            member: UUID,
            amount: String,
        ): Map<String, Any?> =
            mapOf(
                "member_id" to member,
                "bosa_product_id" to society.bosa,
                "amount" to amount,
            )

        private fun saved(
            society: Society,
            member: UUID,
            oldNumber: String,
            amount: String,
        ): Map<String, Any?> =
            mapOf(
                "member_id" to member,
                "savings_product_id" to society.savings,
                "old_account_number" to oldNumber,
                "amount" to amount,
                "last_activity_on" to "14-02-2090",
            )

        private fun state(
            by: AppPrincipalAuthenticationToken,
            route: String,
            batch: UUID,
            vararg lines: Map<String, Any?>,
        ): ResultActionsDsl =
            mockMvc.put("$route/$batch/lines") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = apiJsonCodec.mapper.writeValueAsString(mapOf("lines" to lines))
            }

        private fun read(
            by: AppPrincipalAuthenticationToken,
            route: String,
            batch: UUID,
            what: String,
        ): ResultActionsDsl = mockMvc.get("$route/$batch/$what") { with(authentication(by)) }

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.items(): List<JsonNode> = required("items").values().toList()

        private fun JsonNode.text(field: String): String = required(field).asString()

        /** Someone whose token and grants hold [permission] with the views it needs. */
        private fun Society.officer(permission: String): AppPrincipalAuthenticationToken {
            val user = fixture.officer(id, permission)
            return AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = user,
                    keycloakSubject = "subject-$user",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$user@deposits.test",
                    fullName = "Deposit test",
                    permissions =
                        setOf(AccountingPermissions.OPENING_BALANCE_VIEW, permission)
                            .filterNot { permission == AccountingPermissions.JOURNAL_VIEW }
                            .toSet(),
                ),
            )
        }

        private companion object {
            const val BOSA = ApiPaths.BOSA_OPENINGS
            const val SAVINGS = ApiPaths.SAVINGS_OPENINGS
            const val BOSA_HEADER = "member_number,product_code,amount,monthly_amount"
            const val SAVINGS_HEADER =
                "member_number,product_code,old_account_number,amount,last_activity_on," +
                    "accrued_interest,rate_percent,placed_on,matures_on,instruction"
        }
    }

package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.domain.ShareOpeningCsv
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Full-stack proof of `/api/v1/share-openings` (#557, ADR 0064 S7): who states what members had
 * paid, who reads it and what is refused. What the approval then does is
 * `ShareOpeningIntegrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareOpeningApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val preparation: OpeningBatchPreparationService,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)

        @Test
        fun `a society states its members in parts and corrects one of them`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val first = fixture.member(society, "M-0001")
            val second = fixture.member(society, "M-0002")

            state(maker, batch, line(society, first, "900.00")).expect(200)
            state(maker, batch, line(society, second, "400.5", "14-02-2019")).expect(200)
            val totals = state(maker, batch, line(society, first, "1000")).expect(200)

            val total = totals.required("totals").values().single()
            assertEquals("1400.50", total.text("amount"))
            assertEquals("KES", total.text("currency_code"))
            assertEquals(society.branch.toString(), total.text("branch_id"))
            assertEquals(2, total.required("accounts").asInt())
            val reader = society.officer(AccountingPermissions.OPENING_BALANCE_VIEW)
            assertEquals(totals, totalled(reader, batch).expect(200))
            val page = lines(reader, batch).expect(200)
            val items = page.required("items").values().toList()
            assertEquals(listOf("1000.00", "400.50"), items.map { it.text("amount") })
            assertEquals(
                listOf(first, second).map { it.toString() },
                items.map { it.text("member_id") },
            )
            assertEquals("14-02-2019", items.last().text("first_paid_on"))
            assertEquals(
                items.takeLast(1),
                lines(reader, batch, "?page=1&size=1")
                    .expect(200)
                    .required("items")
                    .values()
                    .toList(),
            )

            val left = state(maker, batch, line(society, second, "0")).expect(200)
            assertEquals(
                "1000.00",
                left
                    .required("totals")
                    .values()
                    .single()
                    .text("amount"),
            )
        }

        @Test
        fun `each statement leaves one audit row with a count and no amount`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)

            val member = fixture.member(society, "M-0001")
            state(maker, batch, line(society, member, "98765.43")).expect(200)

            val audit =
                dsl
                    .fetch(
                        AUDIT_EVENT,
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society.id)
                            .and(AUDIT_EVENT.ACTION.eq("share_opening.state")),
                    ).single()
            assertEquals("HIGH", audit.severity)
            assertFalse("98765.43" in audit.toString())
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

            state(another, batch, line(society, member, "10")).expect(403)
            state(reader, batch, line(society, member, "10")).expect(403)
            lines(stranger, batch).expect(403)
            totalled(stranger, batch).expect(403)
            val other = fixture.society()
            val outsider = other.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            lines(outsider, batch).expect(404)
            totalled(outsider, batch).expect(404)
            state(outsider, batch, line(other, member, "10")).expect(404)
            assertEquals(0, lines(maker, batch).expect(200).required("items").size())
        }

        @Test
        fun `a malformed statement is refused, and a line at fault is named`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val member = fixture.member(society, "M-0001")
            val good = line(society, member, "10")

            state(maker, batch).expect(400)
            state(maker, batch, good + ("amount" to "-1")).expect(400)
            state(maker, batch, good - "member_id").expect(400)
            state(maker, batch, *Array(501) { good }).expect(400)
            val applicant = fixture.member(society, null, "DRAFT")
            listOf(
                "shares.opening_line_repeated" to good,
                "shares.member_not_eligible" to line(society, applicant, "10"),
                "shares.member_not_eligible" to line(society, uuidV7(), "10"),
            ).forEach { (code, bad) ->
                val refused = state(maker, batch, good, bad).expect(422)
                assertEquals(code, refused.text("code"))
                val violation = refused.required("violations").values().single()
                assertEquals("lines[1]", violation.text("field"))
            }
        }

        @Test
        fun `a file is checked, then loaded, and may be sent again`() {
            val society = fixture.society(cap = null)
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val first = fixture.member(society, "M-0001")
            val second = fixture.member(society, "M-0002")
            state(maker, batch, line(society, first, "250.00")).expect(200)
            val file = "M-0001,ORD,900.00,\nM-0002,ORD,400.5,14-02-2019"

            val checked = import(maker, batch, file, checkOnly = true).expect(200)

            assertFalse(checked.required("loaded").asBoolean())
            assertFalse(checked.required("cap_checked").asBoolean())
            assertEquals(2, checked.required("row_count").asInt())
            assertEquals("1300.50", checked.total().text("amount"))
            assertEquals(2, checked.total().required("accounts").asInt())
            assertEquals(mapOf(first to "250.00"), stated(maker, batch))
            repeat(2) {
                val loaded = import(maker, batch, file).expect(200)
                assertEquals(true, loaded.required("loaded").asBoolean())
                assertEquals(checked.required("totals"), loaded.required("totals"))
                assertEquals(
                    mapOf(first to "900.00", second to "400.50"),
                    stated(maker, batch),
                )
            }
            val without = import(maker, batch, "M-0002,ORD,0,").expect(200)
            assertEquals("900.00", without.total().text("amount"))
            assertEquals(mapOf(first to "900.00"), stated(maker, batch))
        }

        @Test
        fun `a file with a row at fault loads nothing and names every one`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            fixture.member(society, "M-0001")
            fixture.member(society, "M-0002", "EXITING")
            fixture.member(fixture.society(), "M-0777")
            val file =
                listOf(
                    "M-0001,ORD,900.00,",
                    "M-0001,ORD,10.00,",
                    "M-0002,ORD,10.00,",
                    "M-0777,ORD,10.00,",
                    "M-0001,NONE,10.00,",
                    "M-0001,ORD,10.001,",
                    "M-0001,ORD,10.00,01-06-2093",
                    "M-0001,ORD,ten,",
                ).joinToString("\n")

            val report = import(maker, batch, file).expect(200)

            assertFalse(report.required("loaded").asBoolean())
            assertEquals(8, report.required("row_count").asInt())
            assertEquals(
                listOf(
                    3 to "row_repeated",
                    4 to "member_unknown",
                    5 to "member_unknown",
                    6 to "product_unknown",
                    7 to "amount_invalid",
                    8 to "first_paid_after_opening",
                    9 to "amount_invalid",
                ),
                report.required("problems").values().map {
                    it.required("row").asInt() to it.text("code")
                },
            )
            assertEquals(7, report.required("problem_count").asInt())
            assertEquals(0, report.required("totals").size())
            assertEquals(emptyMap(), stated(maker, batch))
        }

        @Test
        fun `a holding above the cap is reported and loaded`() {
            val society = fixture.society(cap = "20", minimum = "100")
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            val others = (1..8).joinToString("\n") { "M-000$it,ORD,100.00," }
            (1..9).forEach { fixture.member(society, "M-000$it") }

            val report = import(maker, batch, "$others\nM-0009,ORD,300.00,").expect(200)

            assertEquals(true, report.required("loaded").asBoolean())
            assertEquals(true, report.required("cap_checked").asBoolean())
            assertEquals(1, report.required("over_cap_count").asInt())
            assertEquals(
                listOf(10),
                report.required("over_cap_rows").values().map { it.asInt() },
            )
            assertEquals(9, stated(maker, batch).size)
        }

        @Test
        fun `only the maker of the batch loads a file`() {
            val society = fixture.society()
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch = draft(society, maker)
            fixture.member(society, "M-0001")
            val file = "M-0001,ORD,10.00,"
            val another = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val reader = society.officer(AccountingPermissions.OPENING_BALANCE_VIEW)
            val outsider =
                fixture.society().officer(AccountingPermissions.OPENING_BALANCE_PREPARE)

            listOf(true, false).forEach { checkOnly ->
                import(another, batch, file, checkOnly).expect(403)
                import(reader, batch, file, checkOnly).expect(403)
                import(outsider, batch, file, checkOnly).expect(404)
            }
            assertEquals(emptyMap(), stated(maker, batch))
        }

        private fun import(
            by: AppPrincipalAuthenticationToken,
            batch: UUID,
            rows: String,
            checkOnly: Boolean = false,
        ): ResultActionsDsl =
            mockMvc.post("$OPENINGS/$batch/import") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    apiJsonCodec.mapper.writeValueAsString(
                        mapOf(
                            "csv" to "${ShareOpeningCsv.HEADER}\n$rows",
                            "check_only" to checkOnly,
                        ),
                    )
            }

        private fun JsonNode.total(): JsonNode = required("totals").values().single()

        /** What the batch states, by member. */
        private fun stated(
            by: AppPrincipalAuthenticationToken,
            batch: UUID,
        ): Map<UUID, String> =
            lines(by, batch, "?size=100").expect(200).required("items").values().associate {
                UUID.fromString(it.text("member_id")) to it.text("amount")
            }

        private fun draft(
            society: Society,
            maker: AppPrincipalAuthenticationToken,
        ): UUID {
            val person = maker.principal.userId
            return fixture.asOfficer(society, person, society.branch) {
                preparation
                    .create(AccountingContext(society.id, null, person), OPENING_DATE, "Shares")
                    .id
            }
        }

        private fun line(
            society: Society,
            member: UUID,
            amount: String,
            firstPaidOn: String? = null,
        ): Map<String, Any?> =
            mapOf(
                "member_id" to member,
                "share_product_id" to society.product,
                "amount" to amount,
                "first_paid_on" to firstPaidOn,
            )

        private fun state(
            by: AppPrincipalAuthenticationToken,
            batch: UUID,
            vararg lines: Map<String, Any?>,
        ): ResultActionsDsl =
            mockMvc.put("$OPENINGS/$batch/lines") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = apiJsonCodec.mapper.writeValueAsString(mapOf("lines" to lines))
            }

        private fun lines(
            by: AppPrincipalAuthenticationToken,
            batch: UUID,
            query: String = "",
        ): ResultActionsDsl =
            mockMvc.get("$OPENINGS/$batch/lines$query") { with(authentication(by)) }

        private fun totalled(
            by: AppPrincipalAuthenticationToken,
            batch: UUID,
        ): ResultActionsDsl = mockMvc.get("$OPENINGS/$batch/totals") { with(authentication(by)) }

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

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
                    email = "$user@shares.test",
                    fullName = "Share test",
                    permissions =
                        setOf(AccountingPermissions.OPENING_BALANCE_VIEW, permission)
                            .filterNot { permission == AccountingPermissions.JOURNAL_VIEW }
                            .toSet(),
                ),
            )
        }

        private companion object {
            const val OPENINGS = ApiPaths.SHARE_OPENINGS
            val OPENING_DATE: LocalDate = LocalDate.parse("2093-05-31")
        }
    }

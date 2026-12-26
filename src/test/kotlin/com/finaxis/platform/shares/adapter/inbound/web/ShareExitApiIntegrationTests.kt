package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.records.ShareAccountRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.domain.SharePermissions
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
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * Full-stack proof of what happens to a member's shares when they leave or die (#561, ADR 0064
 * S1): nothing is paid back, the exit waits for the last share, and the accounts close with it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareExitApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)
        private val members = MemberSchemaFixture(dsl)

        @Test
        fun `an exit waits until the last share is transferred and then closes the account`() {
            val society = society()
            val leaver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val (asker, checker) = society.officer() to society.officer()
            val exit = leaving(society, leaver, MemberExitKind.VOLUNTARY)
            assertContains(held(checker, leaver, exit), "(shares: shares_not_transferred)")

            val asked = request(asker, leaver, receiver, "1500").expect(201).text("id")
            assertContains(
                held(checker, leaver, exit),
                "(shares: share_request_pending, shares_not_transferred)",
            )
            approve(checker, asked).expect(200)
            assertEquals("OPEN", account(leaver).status)
            complete(checker, leaver, exit).expect(200)

            assertEquals("CLOSED", account(leaver).status)
            assertEquals(society.tenant.today, account(leaver).closedOn)
            assertEquals("OPEN", account(receiver).status)
            assertEquals(listOf(account(leaver).id), closed(society))
        }

        @Test
        fun `shares stated in an opening that waits to be posted hold the member`() {
            val society = society()
            val leaver = fixture.member(society, "M-0001")
            val maker = society.officer(AccountingPermissions.OPENING_BALANCE_PREPARE)
            val batch =
                post(maker, ApiPaths.ACCOUNTING_OPENING_BALANCES, emptyMap())
                    .expect(201)
                    .text("id")
            state(maker, society, batch, leaver, "900").expect(200)
            val exit = leaving(society, leaver, MemberExitKind.VOLUNTARY)
            assertContains(held(maker, leaver, exit), "(shares: share_opening_pending)")

            state(maker, society, batch, leaver, "0").expect(200)
            complete(maker, leaver, exit).expect(200)
            assertEquals("CLOSED", account(leaver).status)
        }

        @Test
        fun `a member who leaves transfers any product, held as long as the pack asks`() {
            val society = society(months = 24)
            val fixed = fixture.product(society.tenant, "FIX", transferable = false)
            val leaver = fixture.member(society, "M-0001")
            fixture.contribute(society, leaver, "1500", product = fixed)
            val receiver = fixture.member(society, "M-0002")
            val asker = society.officer()
            refused(409, "shares.product_not_transferable") {
                request(asker, leaver, receiver, "1500")
            }

            leaving(society, leaver, MemberExitKind.VOLUNTARY)
            refused(409, "shares.transfer_held_too_short") {
                request(asker, leaver, receiver, "1500")
            }
            fixture.paidSince(leaver, society.tenant.today.minusMonths(24))
            request(asker, leaver, receiver, "1500").expect(201)
        }

        @Test
        fun `each nominee of a dead member has a part, which transfers do not change`() {
            val society = society(months = 24)
            val dead = holder(society, "M-0001", "1000.10")
            val (first, second, third) =
                listOf("33.33", "33.33", "33.34").map {
                    nominee(society, dead, it)
                }
            val (asker, checker) = society.officer() to society.officer()
            refused(409, "shares.member_not_deceased") { parts(asker, dead) }
            leaving(society, dead, MemberExitKind.DECEASED)

            val before = parts(asker, dead).expect(200)
            assertEquals(
                listOf("$first 333.33", "$second 333.33", "$third 333.44"),
                before.nominees(),
            )
            assertEquals("1000.10", before.text("total_amount"))
            assertEquals("0.00", before.text("undivided_amount"))

            val heir = fixture.member(society, "M-0002")
            val asked = request(asker, dead, heir, "333.33").expect(201).text("id")
            approve(checker, asked).expect(200)
            val after = parts(asker, dead).expect(200)
            assertEquals(before.nominees(), after.nominees())
            assertEquals("333.33", after.text("transferred_amount"))
            assertEquals("666.77", after.text("remaining_amount"))

            approve(checker, request(asker, dead, heir, "666.77").expect(201).text("id"))
                .expect(200)
            assertEquals("0.00", parts(asker, dead).expect(200).text("remaining_amount"))
        }

        @Test
        fun `the parts are shown to those who see the account`() {
            val society = society()
            val dead = holder(society, "M-0001", "1000")
            nominee(society, dead, "60")
            leaving(society, dead, MemberExitKind.DECEASED)
            val elsewhere = fixture.branch(society.id, "TWO")

            assertEquals("400.00", parts(society.officer(), dead).expect(200).text(UNDIVIDED))
            val local = society.officer(branch = society.branch)
            assertEquals("400.00", parts(local, dead).expect(200).text(UNDIVIDED))
            parts(society.officer(branch = elsewhere), dead).expect(403)
        }

        private fun society(months: Int = 0) =
            fixture.society(
                PackFlags(maxOwnership = "100", transferAllowed = true, minHoldingMonths = months),
            )

        private fun holder(
            society: Society,
            number: String,
            amount: String,
        ): UUID = fixture.member(society, number).also { fixture.contribute(society, it, amount) }

        private fun nominee(
            society: Society,
            member: UUID,
            percent: String,
        ): UUID =
            members.relatedParty(
                society.id,
                member,
                MemberSchemaFixture.Party(kind = "NOMINEE", percent = BigDecimal(percent)),
            )

        /** As the exit's routes leave it once its notice has ended. */
        private fun leaving(
            society: Society,
            member: UUID,
            kind: MemberExitKind,
        ): UUID {
            val now = OffsetDateTime.now()
            fixture.setMemberStatus(member, "EXITING")
            return checkNotNull(
                dsl
                    .insertInto(MEMBER_EXIT)
                    .set(MEMBER_EXIT.ORGANISATION_ID, society.id)
                    .set(MEMBER_EXIT.MEMBER_ID, member)
                    .set(MEMBER_EXIT.EXIT_KIND, kind.name)
                    .set(MEMBER_EXIT.NOTICE_GIVEN_ON, society.tenant.today)
                    .set(MEMBER_EXIT.EFFECTIVE_ON, society.tenant.today)
                    .set(MEMBER_EXIT.PREVIOUS_STATUS, "ACTIVE")
                    .set(MEMBER_EXIT.STATUS, "REQUESTED")
                    .set(MEMBER_EXIT.REQUESTED_BY, society.poster)
                    .set(MEMBER_EXIT.CREATED_AT, now)
                    .set(MEMBER_EXIT.UPDATED_AT, now)
                    .returning(MEMBER_EXIT.ID)
                    .fetchSingle()
                    .id,
            )
        }

        private fun account(member: UUID): ShareAccountRecord =
            dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member))

        private fun closed(society: Society): List<UUID?> =
            dsl
                .select(AUDIT_EVENT.ENTITY_ID)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.eq("share_account.close"))
                .fetch(AUDIT_EVENT.ENTITY_ID)

        /** Why the member is not cleared to leave. */
        private fun held(
            by: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: UUID,
        ): String {
            val refusal = complete(by, member, exit).expect(409)
            assertEquals("member.exit_not_cleared", refusal.text("code"))
            return refusal.text("detail")
        }

        private fun complete(
            by: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: UUID,
        ) = post(by, "${ApiPaths.MEMBERS}/$member/exits/$exit/complete", mapOf("row_version" to 0))

        private fun state(
            by: AppPrincipalAuthenticationToken,
            society: Society,
            batch: String,
            member: UUID,
            amount: String,
        ): ResultActionsDsl {
            val line =
                mapOf(
                    "member_id" to member,
                    "share_product_id" to society.product,
                    "amount" to amount,
                )
            return mockMvc.put("${ApiPaths.SHARE_OPENINGS}/$batch/lines") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = apiJsonCodec.mapper.writeValueAsString(mapOf("lines" to listOf(line)))
            }
        }

        private fun request(
            by: AppPrincipalAuthenticationToken,
            from: UUID,
            to: UUID,
            amount: String,
        ) = post(
            by,
            ApiPaths.SHARE_TRANSFERS,
            mapOf(
                "from_account_id" to account(from).id,
                "to_member_id" to to,
                "amount" to amount,
                "reason" to "Leaving",
            ),
        )

        private fun approve(
            by: AppPrincipalAuthenticationToken,
            transfer: String,
        ) = post(
            by,
            "${ApiPaths.SHARE_TRANSFERS}/$transfer/approve",
            mapOf(
                "committee_minute_reference" to "MC/2026/11 item 4",
                "committee_met_on" to "30-05-2093",
            ),
        )

        private fun parts(
            by: AppPrincipalAuthenticationToken,
            member: UUID,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.SHARE_ACCOUNTS}/${account(member).id}/nominee-parts") {
                with(authentication(by))
            }

        private fun post(
            by: AppPrincipalAuthenticationToken,
            path: String,
            body: Map<String, Any?>,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = apiJsonCodec.mapper.writeValueAsString(body)
            }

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

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.nominees(): List<String> =
            required(
                "nominees",
            ).values().map { "${it.text("related_party_id")} ${it.text("amount")}" }

        /** Someone who may do all of it, tenant-wide or at [branch] only. */
        private fun Society.officer(
            vararg more: String,
            branch: UUID? = null,
        ): AppPrincipalAuthenticationToken {
            val codes =
                arrayOf(
                    SharePermissions.TRANSFER_REQUEST,
                    SharePermissions.TRANSFER_APPROVE,
                    MemberPermissions.EXIT_APPROVE,
                    *more,
                )
            val person = fixture.officer(id, *codes, branch = branch)
            return AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = person,
                    keycloakSubject = "subject-$person",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch ?: this.branch,
                    email = "$person@shares.test",
                    fullName = "Share test",
                    permissions = codes.toSet(),
                ),
            )
        }

        private companion object {
            const val UNDIVIDED = "undivided_amount"
        }
    }

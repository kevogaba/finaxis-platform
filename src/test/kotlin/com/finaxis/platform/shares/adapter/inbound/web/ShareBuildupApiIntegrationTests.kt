package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.StandingReason
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.application.buildup.ShareBuildupDaily
import com.finaxis.platform.shares.domain.SharePermissions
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** Members behind with their compulsory shares (#560): the listing, the flag and the reminder. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareBuildupApiIntegrationTests
    @Suppress("LongParameterList") // The beans the tests drive.
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val standings: MemberStandings,
        private val daily: ShareBuildupDaily,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)

        @Test
        fun `who has not paid what is due is listed until they pay it`() {
            val society = society(LAW)
            val today = society.tenant.today
            val never = fixture.member(society, "M-0001", admittedOn = today)
            val half = fixture.member(society, "M-0002")
            val late = fixture.member(society, "M-0003")
            val full = fixture.member(society, "M-0004")
            listOf(half to "500", late to "500", full to "1000").forEach { (member, amount) ->
                fixture.contribute(society, member, amount)
            }
            firstPaid(late, today.minusMonths(24).minusDays(1))
            fixture.member(society, null, status = "DRAFT")
            fixture.member(society, "M-0005", status = "EXITING")
            val reader = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW)

            val page = society.behind(reader).expect(200)
            assertEquals(listOf("M-0001", "M-0003"), page.lines("member_number"))
            assertEquals(listOf("INITIAL", "FULL"), page.lines("milestone"))
            assertEquals(listOf("01-06-2093", "31-05-2093"), page.lines("due_on"))
            assertEquals(listOf("500.00", "1000.00"), page.lines("required"))
            assertEquals(listOf("0.00", "500.00"), page.lines("paid"))
            assertEquals(listOf("500.00", "500.00"), page.lines("shortfall"))
            assertEquals(null, page.cursor())
            val flags = listOf(never, half, late, full).map { society.flagged(it) }
            assertEquals(listOf(true, false, true, false), flags)

            fixture.contribute(society, never, "500")
            fixture.contribute(society, late, "500")
            assertEquals(emptyList(), society.behind(reader).expect(200).lines("member_id"))
            assertEquals(false, society.flagged(late))
        }

        @Test
        fun `the by-laws give less time than the law, never more, and may state it alone`() {
            val never = LocalDate.of(2092, 5, 31)

            fun behind(
                law: PackFlags,
                months: Int?,
            ): List<String> {
                val society = society(law, months)
                fixture.member(society, "M-0001", admittedOn = never)
                val reader = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW)
                return society.behind(reader).expect(200).lines("milestone")
            }
            assertEquals(listOf("FULL"), behind(LAW, 12))
            val looser =
                assertFailsWith<InvalidOperationException> {
                    behind(PackFlags(buildupMonths = 12), 120)
                }
            assertEquals("member.bylaw_beyond_legal_limit", looser.code)
            assertEquals(listOf("FULL"), behind(PackFlags(), 12))
            assertEquals(emptyList(), behind(PackFlags(), 13))
            assertEquals(emptyList(), behind(PackFlags(), null))
        }

        @Test
        fun `a listing is walked page by page within the branches of the reader`() {
            val society = society(LAW)
            val two = fixture.branch(society.id, "TWO")
            val here = List(3) { fixture.member(society, "M-000$it").toString() }
            val there = fixture.member(society, "M-0009", branch = two).toString()
            val everywhere = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW)
            val local = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW, branch = two)

            val first = society.behind(everywhere, "size=2").expect(200)
            assertEquals(here.take(2), first.lines("member_id"))
            val rest = society.behind(everywhere, "size=2&cursor=${first.cursor()}").expect(200)
            assertEquals(listOf(here.last(), there), rest.lines("member_id"))
            assertEquals(null, rest.cursor())
            val inTwo = society.behind(everywhere, "branch_id=$two").expect(200)
            assertEquals(listOf(there), inTwo.lines("member_id"))

            assertEquals(listOf(there), society.behind(local).expect(200).lines("member_id"))
            society.behind(local, "branch_id=${society.branch}").refused(403, "forbidden")
            society.behind(fixture.products.outsider()).refused(403, "forbidden")
            listOf(0, 101).forEach { society.behind(everywhere, "size=$it").expect(400) }
        }

        @Test
        fun `the nightly job writes to a member once for each milestone`() {
            val society = society(LAW)
            val member = fixture.member(society, "M-0001", admittedOn = society.tenant.today)
            fixture.contribute(society, member, "20")

            repeat(2) { daily.run() }
            assertEquals(setOf("share-buildup:$member:INITIAL"), reminders(member))
            firstPaid(member, society.tenant.today.minusMonths(25))
            repeat(2) { daily.run() }
            assertEquals(
                setOf("share-buildup:$member:INITIAL", "share-buildup:$member:FULL"),
                reminders(member),
            )
        }

        private fun society(
            law: PackFlags,
            months: Int? = null,
        ): Society =
            fixture.society(
                law.copy(maxOwnership = "100"),
                bylaws = months?.let { mapOf("share_buildup_months" to it) }.orEmpty(),
            )

        private fun firstPaid(
            member: UUID,
            date: LocalDate,
        ) {
            dsl
                .update(SHARE_ACCOUNT)
                .set(SHARE_ACCOUNT.BUILDUP_STARTS_ON, date)
                .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
                .execute()
        }

        /** The reminders asked for, each once whatever the channels. */
        private fun reminders(member: UUID): Set<String> =
            dsl
                .select(NOTIFICATION_DISPATCH.DEDUPE_KEY)
                .from(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.RECIPIENT_ID.eq(member))
                .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq("member.shares.overdue"))
                .fetch(NOTIFICATION_DISPATCH.DEDUPE_KEY)
                .also { assertEquals(it.toSet().size, it.size) }
                .map { checkNotNull(it).substringBeforeLast(':') }
                .toSet()

        private fun Society.flagged(member: UUID): Boolean =
            StandingReason.SHARE_BUILDUP_OVERDUE in
                assertNotNull(standings.of(id, member)).restrictions

        private fun Society.behind(
            by: UUID,
            query: String = "",
        ): Answer {
            val response =
                mockMvc
                    .get("${ApiPaths.SHARE_BUILDUP_ARREARS}?$query") {
                        with(authentication(token(by)))
                    }.andReturn()
                    .response
            return Answer(response.status, response.contentAsString)
        }

        private data class Answer(
            val status: Int,
            val body: String,
        )

        private fun Answer.expect(expected: Int): JsonNode {
            assertEquals(expected, status, body)
            return apiJsonCodec.mapper.readTree(body)
        }

        private fun Answer.refused(
            status: Int,
            code: String,
        ) = assertEquals(code, expect(status).required("code").asString())

        private fun JsonNode.lines(field: String): List<String> =
            required("items").values().map { it.required(field).asString() }

        private fun JsonNode.cursor(): String? =
            path("next_cursor").takeIf { it.isString }?.asString()

        private fun Society.token(user: UUID) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = user,
                    keycloakSubject = "subject-$user",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$user@shares.test",
                    fullName = "Share test",
                    permissions = setOf(SharePermissions.ACCOUNT_VIEW),
                ),
            )

        private companion object {
            /** What the Tanzanian Act asks: half from admission, the rest within 24 months. */
            val LAW = PackFlags(buildupInitial = "50", buildupMonths = 24)
        }
    }

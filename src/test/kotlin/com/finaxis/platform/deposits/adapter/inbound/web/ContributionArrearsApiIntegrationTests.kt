package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.contribution.ContributionDaily
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.StandingReason
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Members behind with their monthly deposits (#598, ADR 0068 N4): the listing, the flag on their
 * standing and the reminder.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // The beans the tests drive.
class ContributionArrearsApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val apiJsonCodec: ApiJsonCodec,
    private val standings: MemberStandings,
    private val daily: ContributionDaily,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    @Test
    fun `who has not paid for the months gone by is listed until they catch up`() {
        val society = society("500")
        val never = fixture.member(society, "M-0001")
        val agreed = fixture.member(society, "M-0002")
        val ahead = fixture.member(society, "M-0003")
        val leaving = fixture.member(society, "M-0004", "EXITING")
        fixture.open(society, agreed, BosaPolicy, society.bosa, "700")
        fixture.contribute(society, agreed, "700")
        fixture.contribute(society, ahead, "1000")
        val reader = fixture.officer(society.id, DepositPermissions.BOSA_DEPOSIT_VIEW)
        // The month is not over, so nobody is behind yet.
        assertEquals(emptyList(), society.behind(reader).expect(200).lines("member_id"))

        fixture.moveTo(society, society.today.plusMonths(2))
        val page = society.behind(reader).expect(200)
        assertEquals(listOf("M-0001", "M-0002"), page.lines("member_number"))
        assertEquals(listOf("1000.00", "700.00"), page.lines("overdue"))
        assertEquals(listOf("1500.00", "1400.00"), page.lines("expected"))
        val since = listOf(society.today, society.today.plusMonths(1)).map(DAY::format)
        assertEquals(since, page.lines("overdue_since"))
        assertEquals(null, page.cursor())
        val flags = listOf(never, agreed, ahead, leaving).map { society.flagged(it) }
        assertEquals(listOf(true, true, false, false), flags)

        fixture.contribute(society, never, "1000")
        fixture.contribute(society, agreed, "700")
        assertEquals(emptyList(), society.behind(reader).expect(200).lines("member_id"))
        assertEquals(false, society.flagged(never))
    }

    @Test
    fun `nobody is behind where neither the by-laws nor the member asks for anything`() {
        val society = society(null)
        val member = fixture.member(society, "M-0001")
        fixture.moveTo(society, society.today.plusMonths(2))
        val reader = fixture.officer(society.id, DepositPermissions.BOSA_DEPOSIT_VIEW)

        assertEquals(emptyList(), society.behind(reader).expect(200).lines("member_id"))
        assertEquals(false, society.flagged(member))
    }

    @Test
    fun `a listing is walked page by page within the branches of the reader`() {
        val society = society("500")
        val two = fixture.branch(society.id, "TWO")
        val here = List(3) { fixture.member(society, "M-000$it").toString() }
        val there = fixture.member(society, "M-0009", branch = two).toString()
        fixture.moveTo(society, society.today.plusMonths(1))
        val view = DepositPermissions.BOSA_DEPOSIT_VIEW
        val everywhere = fixture.officer(society.id, view)
        val local = fixture.officer(society.id, view, branch = two)

        val first = society.behind(everywhere, "size=2").expect(200)
        assertEquals(here.take(2), first.lines("member_id"))
        val rest = society.behind(everywhere, "size=2&cursor=${first.cursor()}").expect(200)
        assertEquals(listOf(here.last(), there), rest.lines("member_id"))
        assertEquals(null, rest.cursor())
        val inTwo = society.behind(everywhere, "branch_id=$two").expect(200)
        assertEquals(listOf(there), inTwo.lines("member_id"))

        assertEquals(listOf(there), society.behind(local).expect(200).lines("member_id"))
        society.behind(local, "branch_id=${society.branch}").refused(403, "forbidden")
        val savings = fixture.officer(society.id, DepositPermissions.SAVINGS_VIEW)
        listOf(fixture.products.outsider(), savings).forEach {
            society.behind(it).refused(403, "forbidden")
        }
        listOf(0, 101).forEach { society.behind(everywhere, "size=$it").expect(400) }
    }

    @Test
    fun `the nightly job writes to a member once a month while they are behind`() {
        val society = society("500")
        val member = fixture.member(society, "M-0001")
        val paid = fixture.member(society, "M-0002")
        fixture.contribute(society, paid, "2000")
        val months = List(2) { society.today.plusMonths(it + 1L) }

        months.forEach { day ->
            fixture.moveTo(society, day)
            repeat(2) { daily.run() }
            fixture.moveTo(society, day.plusDays(1))
            daily.run()
        }

        assertEquals(
            months.map { "bosa-contribution:$member:${YearMonth.from(it)}" }.toSet(),
            reminders(member),
        )
        assertEquals(emptySet(), reminders(paid))
    }

    private fun society(monthly: String?): Society =
        fixture.society().also { fixture.products.approveBylaws(it.tenant, monthly) }

    /** The reminders asked for, each once whatever the channels. */
    private fun reminders(member: UUID): Set<String> =
        dsl
            .select(NOTIFICATION_DISPATCH.DEDUPE_KEY)
            .from(NOTIFICATION_DISPATCH)
            .where(NOTIFICATION_DISPATCH.RECIPIENT_ID.eq(member))
            .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq("member.deposits.behind"))
            .fetch(NOTIFICATION_DISPATCH.DEDUPE_KEY)
            .also { assertEquals(it.toSet().size, it.size) }
            .map { checkNotNull(it).substringBeforeLast(':') }
            .toSet()

    private fun Society.flagged(member: UUID): Boolean =
        StandingReason.BOSA_CONTRIBUTION_OVERDUE in
            assertNotNull(standings.of(id, member)).restrictions

    private fun Society.behind(
        by: UUID,
        query: String = "",
    ): Answer {
        val response =
            mockMvc
                .get("${ApiPaths.BOSA_CONTRIBUTION_ARREARS}?$query") {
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

    private fun JsonNode.cursor(): String? = path("next_cursor").takeIf { it.isString }?.asString()

    private fun Society.token(user: UUID) =
        AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = id,
                membershipId = uuidV7(),
                branchId = branch,
                email = "$user@deposits.test",
                fullName = "Deposit test",
                permissions = setOf(DepositPermissions.BOSA_DEPOSIT_VIEW),
            ),
        )

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}

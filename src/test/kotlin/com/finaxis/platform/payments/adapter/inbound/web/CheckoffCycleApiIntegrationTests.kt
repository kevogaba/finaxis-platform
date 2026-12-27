package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.payments.CheckoffFixture
import com.finaxis.platform.payments.CheckoffFixture.Job
import com.finaxis.platform.payments.LedgerObligationProvider
import com.finaxis.platform.payments.PaymentFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.jobrunr.BuildCheckoffScheduleJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.BuildCheckoffScheduleJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqCheckoffPersonalData
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of the check-off routes (#575, ADR 0067 M15): an employer is asked once a month
 * for what its staff owe, one line for each person, and who is left out is listed with the reason.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class CheckoffCycleApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val building: BuildCheckoffScheduleJobRequestHandler,
        private val context: ApplicationContext,
    ) {
        private val fixture = PaymentFixture(context, dsl)
        private val staff = CheckoffFixture(context, dsl)
        private val members = MemberSchemaFixture(dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        /** A society with one employer and a layout of its schedule. */
        private data class Setting(
            val tenant: Tenant,
            val employer: UUID,
            val profile: UUID,
            val today: LocalDate,
        ) {
            val caller = Caller(tenant.id, tenant.maker)
            val month: LocalDate = today.withDayOfMonth(1)
        }

        @Test
        fun `a schedule asks each person once for all they owe`() =
            with(requests) {
                val at = setting()
                val asha = employee(at, "M-1", "0007", "Asha")
                owes(asha, ObligationType.LOAN, "1500.5", overdue = "500")
                owes(asha, ObligationType.DEPOSIT, "200")
                val juma = employee(at, "M-2", "0003", "Juma")
                owes(juma, ObligationType.DEPOSIT, "300", accepts = "250")
                employee(at, "M-3", "0009", "Owes nothing")

                val asked = request(at, open(at).id()).expect(200)
                assertEquals("BUILDING", asked.text("status"))
                assertTrue(asked.required("schedule").isNull)
                val built = build(at, asked.id())

                assertEquals("SCHEDULED", built.text("status"))
                val schedule = built.required("schedule")
                assertEquals("2", schedule.text("line_count"))
                assertEquals("0", schedule.text("excluded_count"))
                assertEquals("1950.50", schedule.text("expected_amount"))
                assertEquals(
                    "Staff,Name,Amount\r\n0003,Juma,250.00\r\n0007,Asha,1700.50\r\n",
                    file(at, built.id()),
                )
                val lines = lines(at, built.id())
                assertEquals(
                    setOf("DEPOSIT 250.00 0.00", "LOAN 1500.50 500.00", "DEPOSIT 200.00 0.00"),
                    lines.map(::owedText).toSet(),
                )
                assertEquals(3, lines.size)
            }

        @Test
        fun `who is left out is listed with the reason and is not in the file`() =
            with(requests) {
                val at = setting()
                owes(employee(at, "M-1", "0001", "Stays"), ObligationType.LOAN, "10")
                val left = member(at, "M-2", "Left the employer")
                staff.employ(at.tenant, left, Job(at.employer, "0002", until = yesterday(at)))
                val gone = employee(at, "M-3", "0003", "Left the society")
                staff.leave(gone, at.today)
                val unknown = employee(at, "M-4", null, "No number")
                owes(unknown, ObligationType.LOAN, "10")
                val long = member(at, "M-5", "Left long ago")
                staff.employ(at.tenant, long, Job(at.employer, "0005", until = LONG_AGO))

                val id = build(at, request(at, open(at).id()).expect(200).id()).id()

                assertEquals(
                    mapOf(
                        left.toString() to "LEFT_EMPLOYER",
                        gone.toString() to "NOT_ACTIVE",
                        unknown.toString() to "NO_PAYROLL_NUMBER",
                    ),
                    lines(at, id, "?excluded=true").associate {
                        it.text("member_id") to it.text("excluded_reason")
                    },
                )
                assertEquals(1, lines(at, id, "?excluded=false").size)
                assertEquals("Staff,Name,Amount\r\n0001,Stays,10.00\r\n", file(at, id))
            }

        @Test
        fun `a schedule is built again on request, its file destroyed, and a job runs once`() =
            with(requests) {
                val at = setting()
                val asha = employee(at, "M-1", "0001", "Asha")
                owes(asha, ObligationType.LOAN, "10")
                val first = build(at, request(at, open(at).id()).expect(200).id())
                assertEquals(first, build(at, first.id()))

                request(at, first.id()).expect(200)
                val same = build(at, first.id(), run = 2)
                assertEquals(digest(first), digest(same))
                owes(asha, ObligationType.DEPOSIT, "5")
                request(at, first.id()).expect(200)
                // The job of the request before this one comes late.
                assertEquals("BUILDING", build(at, first.id(), run = 2).text("status"))
                val changed = build(at, first.id(), run = 3)

                assertNotEquals(digest(first), digest(changed))
                assertEquals(2, lines(at, first.id()).size)
                assertEquals(listOf("PURGING", "PURGING", "STORED"), objects(at.tenant))
            }

        @Test
        fun `an employer whose staff owe nothing gets no file`() =
            with(requests) {
                val at = setting()
                employee(at, "M-1", "0001", "Owes nothing")
                val built = build(at, request(at, open(at).id()).expect(200).id())

                assertEquals("OPEN", built.text("status"))
                assertEquals("NOTHING_EXPECTED", built.text("failure_code"))
                assertEquals(0, lines(at, built.id()).size)
                get(at.caller, "$CYCLES/${built.id()}/file").expect(404)
                Unit
            }

        @Test
        fun `whoever has no payroll number is listed although nobody could be asked`() =
            with(requests) {
                val at = setting()
                val unknown = employee(at, "M-1", null, "No number")
                owes(unknown, ObligationType.LOAN, "10")
                val built = build(at, request(at, open(at).id()).expect(200).id())

                assertEquals("NOTHING_EXPECTED", built.text("failure_code"))
                assertEquals(
                    listOf("$unknown NO_PAYROLL_NUMBER"),
                    lines(at, built.id(), "?excluded=true").map {
                        "${it.text("member_id")} ${it.text("excluded_reason")}"
                    },
                )
            }

        @Test
        fun `an access export holds the schedules a later one replaced, marked as such`() =
            with(requests) {
                val at = setting()
                val asha = employee(at, "M-1", "0001", "Asha")
                owes(asha, ObligationType.LOAN, "10")
                val id = build(at, request(at, open(at).id()).expect(200).id()).id()
                owes(asha, ObligationType.LOAN, "15")
                request(at, id).expect(200)
                val export: MemberHoldings = context.getBean(JooqCheckoffPersonalData::class.java)

                // While the next one is built, the one it replaces is all there is.
                val replaced = export.of(at.tenant.id, asha).single()
                assertEquals(listOf("SUPERSEDED"), replaced.notes)
                assertEquals(BigDecimal("0.00"), replaced.balance)
                assertEquals(BigDecimal("10.00"), replaced.entries.single().amount)

                build(at, id, run = 2)
                val (first, second) = export.of(at.tenant.id, asha)
                assertEquals(replaced, first)
                assertEquals(emptyList(), second.notes)
                assertEquals(BigDecimal("15.00"), second.balance)
            }

        @Test
        fun `a name the layout cannot hold opens the month again`() =
            with(requests) {
                val at = setting(encoding = "WINDOWS_1252")
                owes(employee(at, "M-1", "0001", "Łukasz"), ObligationType.LOAN, "10")
                val built = build(at, request(at, open(at).id()).expect(200).id())

                assertEquals("OPEN", built.text("status"))
                assertEquals("NOT_ENCODABLE", built.text("failure_code"))
            }

        @Test
        fun `a month is opened once for an employer that is in use`() =
            with(requests) {
                val at = setting()
                open(at)
                post(at, at.employer, at.month).refused(409, "payments.checkoff_cycle_exists")
                post(at, at.employer, at.month.plusMonths(1)).expect(201)
                listOf(at.month.minusMonths(1), at.month.plusMonths(2), at.month.plusDays(1))
                    .forEach {
                        post(at, at.employer, it).refused(422, "payments.checkoff_period_invalid")
                    }
                val unused = staff.employer(at.tenant, "OLD", status = "INACTIVE")
                post(at, unused, at.month).refused(409, "payments.checkoff_employer_inactive")
                post(at, UUID(0, 1), at.month).expect(404)
                Unit
            }

        @Test
        fun `a schedule is asked for in a schedule layout, for a month that is not over`() =
            with(requests) {
                val at = setting()
                val id = open(at).id()
                request(at, id, UUID(0, 1)).refused(422, "payments.file_profile_not_usable")
                request(at, id).expect(200)
                request(at, id).refused(409, "payments.checkoff_wrong_status")
                val owed = open(at, at.month.plusMonths(1)).id()
                moveDate(at.tenant, at.month.plusMonths(2))
                request(at, owed).refused(409, "payments.checkoff_period_over")
            }

        @Test
        fun `next month's schedule states its first day`() =
            with(requests) {
                val at = setting()
                val next = at.month.plusMonths(1)
                val leaver = member(at, "M-1", "Leaves before")
                staff.employ(at.tenant, leaver, Job(at.employer, "0001", until = next.minusDays(1)))
                val starter = member(at, "M-2", "Starts then")
                staff.employ(at.tenant, starter, Job(at.employer, "0002", from = next))
                owes(starter, ObligationType.LOAN, "10")
                val built = build(at, request(at, open(at, next).id()).expect(200).id())

                assertEquals(next.format(DAY), built.text("schedule_as_of"))
                assertEquals(
                    "Staff,Name,Amount\r\n0002,Starts then,10.00\r\n",
                    file(at, built.id()),
                )
                assertEquals(1, lines(at, built.id(), "?excluded=true").size)
            }

        @Test
        fun `another tenant sees nothing, and a list filters by employer and status`(): Unit =
            with(requests) {
                val at = setting()
                val id = open(at).id()
                val foreign = setting()
                listOf("", "/lines", "/file").forEach {
                    get(foreign.caller, "$CYCLES/$id$it").expect(404)
                }
                request(foreign, id).expect(404)
                val other = staff.employer(at.tenant, "OTHER")
                listOf("employer_id=${at.employer}" to 1, "employer_id=$other" to 0)
                    .plus(listOf("status=OPEN" to 1, "status=SCHEDULED" to 0))
                    .forEach { (filter, count) ->
                        val page = get(at.caller, "$CYCLES?$filter").expect(200)
                        assertEquals(count, page.required("items").size(), filter)
                    }
            }

        @Test
        fun `a download is audited, no audit row names a person, and an export holds the lines`() =
            with(requests) {
                val at = setting()
                val asha = employee(at, "M-1", "0007", "Asha")
                owes(asha, ObligationType.LOAN, "10")
                val id = build(at, request(at, open(at).id()).expect(200).id()).id()
                file(at, id)

                val rows =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id))
                        .and(AUDIT_EVENT.ACTION.startsWith("checkoff_cycle."))
                        .fetch()
                assertEquals(
                    setOf("open", "request_schedule", "download"),
                    rows.map { checkNotNull(it.action).substringAfter('.') }.toSet(),
                )
                rows.forEach { row ->
                    val text =
                        row.metadataJsonb
                            ?.data()
                            .orEmpty()
                            .withoutIdsAndTimes()
                    assertTrue("Asha" !in text && "0007" !in text, text)
                }
                val export: MemberHoldings = context.getBean(JooqCheckoffPersonalData::class.java)
                val holding = export.of(at.tenant.id, asha).single()
                assertEquals("CHECKOFF", holding.kind)
                assertEquals(BigDecimal("10.00"), holding.entries.single().amount)
            }

        private fun setting(encoding: String = "UTF_8"): Setting {
            val tenant = fixture.tenant()
            val today =
                dsl
                    .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                    .from(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                    .fetchSingle()
                    .value1()!!
            val profile =
                with(requests) {
                    send(
                        Caller(tenant.id, tenant.maker),
                        ApiPaths.PAYMENT_FILE_PROFILES,
                        mapOf(
                            "code" to "SCHEDULE",
                            "name" to "Deduction schedule",
                            "kind" to "CHECKOFF_SCHEDULE",
                            "format" to "CSV",
                            "layout" to mapOf("columns" to COLUMNS, "encoding" to encoding),
                        ),
                    ).expect(201).id()
                }
            return Setting(tenant, staff.employer(tenant, "EMP", "SOC-7"), profile, today)
        }

        private fun member(
            at: Setting,
            number: String,
            name: String,
        ): UUID =
            members
                .member(at.tenant.id, at.tenant.branch, MemberSchemaFixture.Row(number = number))
                .also { staff.rename(it, name) }

        private fun employee(
            at: Setting,
            number: String,
            payrollNumber: String?,
            name: String,
        ): UUID =
            member(at, number, name).also {
                staff.employ(at.tenant, it, Job(at.employer, payrollNumber))
            }

        /** Has [member] owe [expected] to the product of [type]. */
        private fun owes(
            member: UUID,
            type: ObligationType,
            expected: String,
            overdue: String = "0",
            accepts: String? = null,
        ) {
            context
                .getBeansOfType(ObligationProvider::class.java)
                .values
                .filterIsInstance<LedgerObligationProvider>()
                .single { it.type == type }
                .owed[member] =
                listOf(
                    Obligation(
                        reference = "${type.name}-1",
                        branchId = UUID(0, 1),
                        due = BigDecimal(overdue),
                        expected = BigDecimal(expected),
                        dueSince = LONG_AGO.takeIf { BigDecimal(overdue).signum() > 0 },
                        accepts = accepts?.let(::BigDecimal),
                    ),
                )
        }

        private fun post(
            at: Setting,
            employer: UUID,
            period: LocalDate,
        ) = requests.send(
            at.caller,
            CYCLES,
            mapOf("employer_id" to employer, "period" to period.format(DAY)),
        )

        private fun open(
            at: Setting,
            period: LocalDate = at.month,
        ): JsonNode = with(requests) { post(at, at.employer, period).expect(201) }

        private fun request(
            at: Setting,
            id: UUID,
            profile: UUID = at.profile,
        ) = requests.send(
            at.caller,
            "$CYCLES/$id/schedule",
            mapOf("schedule_profile_id" to profile),
        )

        /** Runs the job of request number [run] and answers the cycle. */
        private fun build(
            at: Setting,
            id: UUID,
            run: Int = 1,
        ): JsonNode {
            building.run(BuildCheckoffScheduleJobRequest(at.tenant.id, id, run))
            return with(requests) { get(at.caller, "$CYCLES/$id").expect(200) }
        }

        private fun lines(
            at: Setting,
            id: UUID,
            query: String = "",
        ): List<JsonNode> =
            with(requests) {
                val page = get(at.caller, "$CYCLES/$id/lines$query").expect(200)
                page.required("items").toList()
            }

        private fun file(
            at: Setting,
            id: UUID,
        ): String {
            val response = requests.get(at.caller, "$CYCLES/$id/file").andReturn().response
            assertEquals(200, response.status)
            assertEquals("no-store", response.getHeader("Cache-Control"))
            return response.contentAsByteArray.decodeToString()
        }

        private fun owedText(line: JsonNode): String =
            listOf("obligation_type", "expected_amount", "overdue_amount")
                .joinToString(" ") { line.text(it) }

        private fun digest(cycle: JsonNode): String = cycle.required("schedule").text("digest")

        private fun yesterday(at: Setting): LocalDate = at.today.minusDays(1)

        private fun objects(tenant: Tenant): List<String?> =
            dsl
                .select(STORED_OBJECT.STATUS)
                .from(STORED_OBJECT)
                .where(STORED_OBJECT.ORGANISATION_ID.eq(tenant.id))
                .orderBy(STORED_OBJECT.CREATED_AT)
                .fetch(STORED_OBJECT.STATUS)

        private fun moveDate(
            tenant: Tenant,
            day: LocalDate,
        ) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, day)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .execute()
        }

        private companion object {
            const val CYCLES = ApiPaths.CHECKOFF_CYCLES
            val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
            val LONG_AGO: LocalDate = LocalDate.of(2021, 1, 1)
            val COLUMNS =
                listOf("PAYROLL_NUMBER" to "Staff", "MEMBER_NAME" to "Name", "AMOUNT" to "Amount")
                    .map { mapOf("meaning" to it.first, "header" to it.second) }
        }
    }

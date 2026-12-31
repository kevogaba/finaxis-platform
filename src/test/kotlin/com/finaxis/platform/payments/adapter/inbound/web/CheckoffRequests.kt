package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.CheckoffFixture
import com.finaxis.platform.payments.CheckoffFixture.Job
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.jobrunr.BuildCheckoffScheduleJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.BuildCheckoffScheduleJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.jobrunr.CreditRemittanceJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.CreditRemittanceJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadRemittanceJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadRemittanceJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import org.springframework.test.web.servlet.ResultActionsDsl
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * One employer's month from the schedule to the money (#581), as the two people of a society that
 * takes payments call it. The jobs run where a test says so.
 */
internal class CheckoffRequests(
    private val requests: PaymentRequests,
    private val context: ApplicationContext,
    dsl: DSLContext,
) {
    /** The society and what it collects. */
    val fixture = ReceiptFixture(context, dsl)
    private val staff = CheckoffFixture(context, dsl)
    private val receipts = ReceiptRequests(requests)

    /** A society, its employer and the open cycle of the current month. */
    data class Month(
        val receiver: Receiver,
        val bank: UUID,
        val employer: UUID,
        val schedule: UUID,
        val remittance: UUID,
        val cycle: UUID,
    ) {
        val maker: Caller get() = receiver.payer.maker()
        val checker: Caller get() = receiver.payer.checker()
        val today: LocalDate get() = receiver.payer.society.today
    }

    /** A new society, or that of [receiver], that asks one employer for the month [ahead]. */
    fun month(
        receiver: Receiver = fixture.receiver(),
        ahead: Long = 0,
    ): Month {
        val maker = receiver.payer.maker()
        val employer = staff.employer(receiver.tenant, "EMP")
        val period =
            receiver.payer.society.today
                .withDayOfMonth(1)
                .plusMonths(ahead)
        val opened =
            with(requests) {
                send(
                    maker,
                    ApiPaths.CHECKOFF_CYCLES,
                    mapOf("employer_id" to employer, "period" to period.format(DAY)),
                ).expect(201)
            }
        return Month(
            receiver = receiver,
            bank = receipts.bank(receiver),
            employer = employer,
            schedule = profile(maker, "CHECKOFF_SCHEDULE"),
            remittance = profile(maker, "CHECKOFF_REMITTANCE"),
            cycle = opened.id(),
        )
    }

    /** A member with the payroll number [payroll] who owes a loan [owed], if anything. */
    fun employee(
        at: Month,
        payroll: String,
        owed: String? = null,
        until: LocalDate? = null,
        member: UUID = fixture.payouts.member(at.receiver.payer, "M-$payroll"),
    ): UUID {
        staff.employ(at.receiver.tenant, member, Job(at.employer, payroll, until = until))
        owed?.let { fixture.owes(at.receiver, member, ObligationType.LOAN, it) }
        return member
    }

    /** Has [member] leave the society today. */
    fun leave(
        at: Month,
        member: UUID,
    ) = staff.leave(member, at.today)

    /** Gives each member of [numbers] another payroll number at the employer. */
    fun renumber(
        at: Month,
        numbers: Map<UUID, String>,
    ) {
        numbers.keys.forEach(staff::endWork)
        numbers.forEach { (member, payroll) -> employee(at, payroll, member = member) }
    }

    /** Asks the employer for what its staff owe. */
    fun schedule(at: Month) {
        val path = "${ApiPaths.CHECKOFF_CYCLES}/${at.cycle}/schedule"
        with(requests) {
            send(at.maker, path, mapOf("schedule_profile_id" to at.schedule)).expect(200)
        }
        context
            .getBean(BuildCheckoffScheduleJobRequestHandler::class.java)
            .run(BuildCheckoffScheduleJobRequest(at.receiver.tenant.id, at.cycle, 1))
    }

    /** Uploads the file whose lines after the heading are [lines], a payroll number and amount. */
    fun upload(
        at: Month,
        vararg lines: String,
        caller: Caller = at.maker,
        profile: UUID = at.remittance,
    ): ResultActionsDsl =
        requests.upload(
            caller,
            "${ApiPaths.CHECKOFF_REMITTANCES}?checkoff_cycle_id=${at.cycle}" +
                "&file_profile_id=$profile",
            (listOf("Staff,Amount") + lines).joinToString("\n").toByteArray(),
        )

    /** Uploads such a file, has it read and answers the remittance. */
    fun remitted(
        at: Month,
        vararg lines: String,
    ): JsonNode {
        val id = with(requests) { upload(at, *lines).expect(201).id() }
        context
            .getBean(ReadRemittanceJobRequestHandler::class.java)
            .run(ReadRemittanceJobRequest(at.receiver.tenant.id, id))
        return remittance(at, id)
    }

    /** Records the employer's payment of [amount]; its receipt. */
    fun pay(
        at: Month,
        amount: String,
        reference: String = "FT1",
    ): UUID =
        with(requests) {
            receipts
                .record(
                    at.receiver,
                    at.bank,
                    null,
                    amount,
                    "employer_id" to at.employer,
                    "reference" to reference,
                ).expect(201)
                .required("receipt")
                .id()
        }

    /** The maker joins [remittance] to [receipt]; [unpaid] is by line, null for all of it. */
    fun submit(
        at: Month,
        remittance: UUID,
        receipt: UUID,
        unpaid: Map<UUID, String?>? = null,
    ): ResultActionsDsl =
        requests.send(
            at.maker,
            "${ApiPaths.CHECKOFF_REMITTANCES}/$remittance/submit",
            mapOf(
                "receipt_id" to receipt,
                "unpaid" to
                    unpaid?.map { (line, amount) -> mapOf("line_id" to line, "amount" to amount) },
            ),
        )

    /** Has [caller] do [verb] to [remittance]. */
    fun act(
        caller: Caller,
        remittance: UUID,
        verb: String,
        body: Map<String, Any?>? = null,
    ): ResultActionsDsl =
        requests.send(caller, "${ApiPaths.CHECKOFF_REMITTANCES}/$remittance/$verb", body)

    /** Runs the crediting of [remittance] and answers it. */
    fun credit(
        at: Month,
        remittance: UUID,
    ): JsonNode {
        context
            .getBean(CreditRemittanceJobRequestHandler::class.java)
            .run(CreditRemittanceJobRequest(at.receiver.tenant.id, remittance))
        return remittance(at, remittance)
    }

    /** The remittance [id] as a read shows it. */
    fun remittance(
        at: Month,
        id: UUID,
    ): JsonNode =
        with(requests) { get(at.maker, "${ApiPaths.CHECKOFF_REMITTANCES}/$id").expect(200) }

    /** The lines of the remittance [id]. */
    fun lines(
        at: Month,
        id: UUID,
        query: String = "",
    ): List<JsonNode> =
        with(requests) {
            get(at.maker, "${ApiPaths.CHECKOFF_REMITTANCES}/$id/lines$query")
                .expect(200)
                .required("items")
                .toList()
        }

    /** The receipts of the members that share the payment [receipt]. */
    fun parts(
        at: Month,
        receipt: UUID,
    ): List<JsonNode> =
        with(requests) {
            get(at.maker, "${ApiPaths.RECEIPTS}?channel=CHECK_OFF")
                .expect(200)
                .required("items")
                .filter { !it.required("parent_receipt_id").isNull }
                .filter { it.text("parent_receipt_id") == receipt.toString() }
        }

    private fun profile(
        caller: Caller,
        kind: String,
    ): UUID =
        with(requests) {
            val columns =
                listOf("PAYROLL_NUMBER" to "Staff", "AMOUNT" to "Amount")
                    .map { mapOf("meaning" to it.first, "header" to it.second) }
            send(
                caller,
                ApiPaths.PAYMENT_FILE_PROFILES,
                mapOf(
                    "code" to kind,
                    "name" to kind,
                    "kind" to kind,
                    "format" to "CSV",
                    "layout" to mapOf("columns" to columns),
                ),
            ).expect(201).id()
        }

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}

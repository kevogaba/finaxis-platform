package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.member.application.checkoff.CheckOffEmployee
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.member.application.checkoff.CheckOffPayrollQuery
import com.finaxis.platform.member.application.checkoff.CheckOffStanding
import com.finaxis.platform.payments.application.allocation.ObligationProviders
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffExclusion
import com.finaxis.platform.payments.domain.CheckoffExpectation
import com.finaxis.platform.payments.domain.CheckoffFailure
import com.finaxis.platform.payments.domain.CheckoffFileHeading
import com.finaxis.platform.payments.domain.CheckoffFileLine
import com.finaxis.platform.payments.domain.CheckoffFileWriter
import com.finaxis.platform.payments.domain.CheckoffLine
import com.finaxis.platform.payments.domain.OpenObligation
import com.finaxis.platform.payments.domain.StatementLines
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Who is asked for what: the lines of a schedule and those of its file. */
class CheckoffPlan(
    val lines: List<CheckoffLine>,
    val fileLines: List<CheckoffFileLine>,
)

/** Works out a schedule from the staff of the employer and what the products expect (M15). */
@Component
class CheckoffPlanner(
    private val payroll: CheckOffPayroll,
    private val obligations: ObligationProviders,
) {
    /** The schedule of [cycle] as [request] asked for it, or null when it has too many people. */
    fun plan(
        cycle: CheckoffCycle,
        request: CheckoffRequest,
    ): CheckoffPlan? {
        val query =
            CheckOffPayrollQuery(
                organisationId = cycle.organisationId,
                employerId = cycle.employerId,
                on = request.asOf,
                // Whoever left since the schedule before this one was due.
                leftSince = cycle.period.minusMonths(1),
            )
        val lines = mutableListOf<CheckoffLine>()
        val fileLines = mutableListOf<CheckoffFileLine>()
        var after: UUID? = null
        var people = 0
        do {
            val page = payroll.employees(query, after, PAGE)
            people += page.size
            if (people > MAX_PEOPLE) return null
            page.forEach { employee ->
                val found = linesOf(cycle, request, employee)
                lines += found
                fileLineOf(employee, found)?.let(fileLines::add)
            }
            after = page.lastOrNull()?.memberId
        } while (page.size == PAGE)
        return CheckoffPlan(lines, fileLines)
    }

    /** What the member should pay, or the one line that says why they are left out. */
    private fun linesOf(
        cycle: CheckoffCycle,
        request: CheckoffRequest,
        employee: CheckOffEmployee,
    ): List<CheckoffLine> {
        val excluded =
            when (employee.standing) {
                CheckOffStanding.LEFT_EMPLOYER -> CheckoffExclusion.LEFT_EMPLOYER
                CheckOffStanding.NOT_ACTIVE -> CheckoffExclusion.NOT_ACTIVE
                CheckOffStanding.EMPLOYED -> null
            }
        if (excluded != null) return listOf(CheckoffLine(employee.memberId, null, excluded))
        val expected =
            obligations
                .openOf(ObligationQuery(cycle.organisationId, employee.memberId, request.asOf))
                .mapNotNull(::expectationOf)
        return if (expected.isNotEmpty() && employee.payrollNumber == null) {
            listOf(CheckoffLine(employee.memberId, null, CheckoffExclusion.NO_PAYROLL_NUMBER))
        } else {
            expected.map { CheckoffLine(employee.memberId, it, null) }
        }
    }

    /** Never more than the obligation takes in the month, or the rest would only be held. */
    private fun expectationOf(open: OpenObligation): CheckoffExpectation? {
        val obligation = open.obligation
        val expected = obligation.expected
        val amount = obligation.acceptsInMonth?.min(expected) ?: expected
        return CheckoffExpectation(
            type = open.type,
            reference = obligation.reference,
            amount = amount,
            overdue = obligation.due.min(amount),
        ).takeIf { amount.signum() > 0 }
    }

    /** One line for the person, whatever they pay for. */
    private fun fileLineOf(
        employee: CheckOffEmployee,
        lines: List<CheckoffLine>,
    ): CheckoffFileLine? {
        val amount =
            lines.mapNotNull { it.expectation?.amount }.fold(BigDecimal.ZERO, BigDecimal::add)
        return employee.payrollNumber
            ?.takeIf { amount.signum() > 0 }
            ?.let { CheckoffFileLine(it, employee.name, amount) }
    }

    private companion object {
        const val PAGE = 500

        /** As many as the file the employer sends back may name. */
        const val MAX_PEOPLE = StatementLines.MAX_LINES
    }
}

/**
 * Builds the schedule of a cycle (#575), run by a job inside the tenant's data scope. It checks no
 * permission: the request did, and the job is its one caller. It writes no money anywhere.
 */
@Service
class CheckoffScheduleBuilding(
    private val cycles: CheckoffStore,
    private val planner: CheckoffPlanner,
    private val payroll: CheckOffPayroll,
    private val profiles: FileProfileStore,
    private val documents: DocumentStore,
) {
    /**
     * Builds schedule number [run] of the cycle if it still waits for it, so running it twice
     * changes nothing.
     */
    @Transactional
    fun run(
        organisationId: UUID,
        cycleId: UUID,
        run: Int,
    ) {
        val seen = cycles.find(organisationId, cycleId)?.takeIf { it.waitsFor(run) } ?: return
        val request = checkNotNull(seen.request)
        val plan = planner.plan(seen, request)
        val content = plan?.takeIf { it.fileLines.isNotEmpty() }?.let { write(seen, request, it) }
        val failure =
            when {
                plan == null -> CheckoffFailure.TOO_MANY_MEMBERS
                plan.fileLines.isEmpty() -> CheckoffFailure.NOTHING_EXPECTED
                content == null -> CheckoffFailure.NOT_ENCODABLE
                content.size > MAX_BYTES -> CheckoffFailure.TOO_MANY_MEMBERS
                else -> null
            }
        // The document store comes before any row lock, so the cycle is read again under its lock.
        val stored =
            if (failure == null) store(organisationId, checkNotNull(content), request) else null
        content?.fill(0)
        val cycle = checkNotNull(cycles.find(organisationId, cycleId, forUpdate = true))
        check(cycle.rowVersion == seen.rowVersion) { "The cycle changed while it was built." }
        if (failure != null) {
            // Who is left out, and why, may be the very reason that nobody could be asked.
            val excluded = plan?.lines.orEmpty().filter { it.exclusion != null }
            cycles.markFailed(cycle, failure, excluded)
        } else {
            cycles.markScheduled(
                cycle,
                BuiltCheckoffSchedule(checkNotNull(stored), checkNotNull(plan).lines),
            )
        }
    }

    private fun CheckoffCycle.waitsFor(run: Int): Boolean =
        status == CheckoffCycleStatus.BUILDING && request?.run == run

    private fun write(
        cycle: CheckoffCycle,
        request: CheckoffRequest,
        plan: CheckoffPlan,
    ): ByteArray? {
        val profile = checkNotNull(profiles.find(cycle.organisationId, request.fileProfileId))
        val employer = checkNotNull(payroll.employer(cycle.organisationId, cycle.employerId))
        return CheckoffFileWriter.write(
            layout = checkNotNull(profile.layout) { "A schedule profile has a layout." },
            heading =
                CheckoffFileHeading(
                    employerCode = employer.checkOffCode ?: employer.code,
                    period = cycle.period,
                    currencyCode = cycle.currencyCode,
                ),
            lines = plan.fileLines,
        )
    }

    private fun store(
        organisationId: UUID,
        content: ByteArray,
        request: CheckoffRequest,
    ): UUID =
        documents.store(
            organisationId,
            content,
            DocumentContentType.DATA_FILE.mediaType,
            request.requestedBy,
            setOf(DocumentContentType.DATA_FILE),
        )

    private companion object {
        val MAX_BYTES = DocumentContentType.DATA_FILE.maximumSizeBytes
    }
}

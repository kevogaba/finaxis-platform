package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.application.checkoff.CheckOffEmployee
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.member.application.checkoff.CheckOffPayrollQuery
import com.finaxis.platform.member.application.checkoff.CheckOffStanding
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.domain.CheckoffMatching
import com.finaxis.platform.payments.domain.CheckoffPeriods
import com.finaxis.platform.payments.domain.CheckoffRemittanceReader
import com.finaxis.platform.payments.domain.CheckoffRemittanceReading
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.CheckoffStaff
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Finds the members an employer calls by their payroll numbers. */
@Component
class CheckoffStaffLookup(
    private val payroll: CheckOffPayroll,
    private val tenants: PaymentTenantLookup,
) {
    /**
     * Whoever works for the employer of [cycle] at the end of its month, or ever did, by payroll
     * number. A number that was given to somebody else since is of who has it then.
     */
    fun of(cycle: CheckoffCycle): Map<String, CheckoffStaff> {
        val on = staffDateOf(cycle)
        val query =
            CheckOffPayrollQuery(cycle.organisationId, cycle.employerId, on, leftSince = EVER)
        val staff = HashMap<String, CheckOffEmployee>()
        var after: UUID? = null
        do {
            val page = payroll.employees(query, after, PAGE)
            page.forEach { person ->
                val number = person.payrollNumber ?: return@forEach
                staff.merge(number, person) { known, other ->
                    minOf(known, other, compareBy { CLOSEST.indexOf(it.standing) })
                }
            }
            after = page.lastOrNull()?.memberId
        } while (page.size == PAGE)
        return staff.mapValues { (_, person) ->
            CheckoffStaff(person.memberId, person.standing == CheckOffStanding.LEFT_EMPLOYER)
        }
    }

    /** The last day of the month, or today while it is not over: who left in it is told apart. */
    private fun staffDateOf(cycle: CheckoffCycle): LocalDate {
        val lastDay = CheckoffPeriods.lastDayOf(cycle.period)
        return tenants.currentBusinessDate(cycle.organisationId)?.let { minOf(it, lastDay) }
            ?: lastDay
    }

    private companion object {
        const val PAGE = 500

        /** Whose a number is when several had it: who works there now comes first. */
        val CLOSEST =
            listOf(
                CheckOffStanding.EMPLOYED,
                CheckOffStanding.NOT_ACTIVE,
                CheckOffStanding.LEFT_EMPLOYER,
            )
        val EVER: LocalDate = LocalDate.of(1900, 1, 1)
    }
}

/** Reads the stored file of a remittance, which is kept until the remittance is dropped. */
@Component
class CheckoffRemittanceFileReader(
    private val profiles: FileProfileStore,
    private val documents: DocumentStore,
) {
    /** What the file says, the same each time: neither it nor its layout ever changes. */
    fun read(
        remittance: CheckoffRemittance,
        currencyCode: String,
    ): CheckoffRemittanceReading {
        val organisation = remittance.organisationId
        val profile = checkNotNull(profiles.find(organisation, remittance.fileProfileId))
        val content = documents.read(organisation, remittance.storedObjectId).content
        return try {
            CheckoffRemittanceReader.read(
                content,
                checkNotNull(profile.layout) { "A remittance profile has a layout." },
                currencyCode,
            )
        } finally {
            content.fill(0)
        }
    }
}

/**
 * Reads what an employer deducted and compares it with what it was asked to (#581, ADR 0067 M15),
 * run by a job inside the tenant's data scope. It checks no permission: the upload did, and the
 * job is its one caller. It moves no money. A refused file is destroyed at once.
 *
 * Locks: the cycle, then the remittance.
 */
@Service
class CheckoffRemittanceReading(
    private val cycles: CheckoffStore,
    private val remittances: CheckoffRemittanceStore,
    private val staff: CheckoffStaffLookup,
    private val files: CheckoffRemittanceFileReader,
    private val documents: DocumentStore,
) {
    /** Reads the remittance if it still waits for it, so running it twice changes nothing. */
    @Transactional
    fun run(
        organisationId: UUID,
        remittanceId: UUID,
    ) {
        val seen = remittances.find(organisationId, remittanceId) ?: return
        val cycle = checkNotNull(cycles.find(organisationId, seen.cycleId, forUpdate = true))
        val remittance =
            checkNotNull(remittances.find(organisationId, remittanceId, forUpdate = true))
        if (remittance.status != CheckoffRemittanceStatus.UPLOADED) return
        val reading = files.read(remittance, cycle.currencyCode)
        if (reading.findings.isEmpty()) {
            val matches =
                CheckoffMatching.match(
                    reading.lines,
                    staff.of(cycle),
                    remittances.expectedIn(cycle),
                )
            remittances.markRead(remittance, matches)
        } else {
            documents.requestPurge(
                organisationId,
                remittance.storedObjectId,
                checkNotNull(remittance.uploadedBy),
            )
            remittances.markRefused(remittance, reading.findings)
        }
    }
}

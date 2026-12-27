package com.finaxis.platform.lifecycle.application.dayend

import com.finaxis.platform.common.dayend.DayEndCheck
import com.finaxis.platform.common.dayend.DayEndChecks
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.lifecycle.domain.EndOfDayOverrideStatus
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Another module's checks of the day: none unless a test says so. */
internal class FakeDayEndChecks : DayEndChecks {
    var found = emptyList<DayEndCheck>()

    override fun of(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<DayEndCheck> = found
}

/** The tenant's switch of the second person: on unless a test turns it off. */
internal class FakeEndOfDaySwitch : MakerCheckerSwitches {
    var on = true

    override fun requiresSecondPerson(
        organisationId: UUID,
        switch: MakerCheckerSwitch,
    ): Boolean = on
}

/** The overrides a test authorised, and which a day ended under. Only the gate's calls are kept. */
internal class FakeEndOfDayOverrides : EndOfDayOverrideStore {
    private val authorised = mutableListOf<EndOfDayOverride>()
    val used = mutableListOf<UUID>()

    /** Plants an authorised override of [businessDate] that covers [checks]. */
    fun authorise(
        organisationId: UUID,
        businessDate: LocalDate,
        checks: List<String>,
        by: UUID = uuidV7(),
    ): UUID {
        val now = OffsetDateTime.now()
        val override =
            EndOfDayOverride(
                id = uuidV7(),
                organisationId = organisationId,
                businessDate = businessDate,
                failedChecks = checks,
                status = EndOfDayOverrideStatus.APPROVED,
                requestReason = "The branch lost power",
                proposedBy = uuidV7(),
                proposedAt = now,
                decidedBy = by,
                decidedAt = now,
                decisionReason = null,
                selfApproved = false,
                usedAt = null,
            )
        authorised += override
        return override.id
    }

    override fun lockAuthorised(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<EndOfDayOverride> =
        authorised.filter {
            it.organisationId == organisationId && it.businessDate == businessDate
        }

    override fun markUsed(
        override: EndOfDayOverride,
        usedBy: UUID,
    ) {
        used += override.id
        authorised.replaceAll {
            if (it.id == override.id) it.copy(status = EndOfDayOverrideStatus.USED) else it
        }
    }

    override fun insert(override: NewEndOfDayOverride) = error("not used")

    override fun lockById(
        organisationId: UUID,
        id: UUID,
    ) = error("not used")

    override fun findById(
        organisationId: UUID,
        id: UUID,
    ) = error("not used")

    override fun decide(
        override: EndOfDayOverride,
        status: EndOfDayOverrideStatus,
        decidedBy: UUID,
        reason: String?,
    ) = error("not used")

    override fun list(
        organisationId: UUID,
        status: EndOfDayOverrideStatus?,
        page: Int,
        size: Int,
    ) = error("not used")
}

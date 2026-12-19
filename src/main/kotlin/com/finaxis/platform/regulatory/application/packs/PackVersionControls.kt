package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The separation-of-duties, permission and input controls of the pack-version acts (#509,
 * decisions C, D, E, F and I). Every refusal of an identity rule (the system actor, the author,
 * the checker) is recorded `DENIED` through [PackVersionAudit] before it is thrown, carrying the
 * refusal's code and nothing else. A refusal of an input (a reason, a summary, the size of a
 * version, a date) is thrown without a row, as the plan's refusal table states.
 *
 * The permission check goes first and needs no lookup, so an unknown id answers the named 403 to a
 * caller without the code. A system actor passes the permission port (see
 * [RegulatoryPermissionGuard]) and is refused by [requirePerson] here.
 */
@Component
class PackVersionControls(
    private val permissions: RegulatoryPermissionGuard,
    private val audit: PackVersionAudit,
    private val marketDates: MarketBusinessDates,
    private val clock: Clock,
) {
    /** The instant an act is recorded at, read from the application clock. */
    fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    /** Requires [actorId] to hold [code] in the platform organisation (decision C). */
    fun requirePermission(
        actorId: UUID,
        code: String,
    ) {
        permissions.requirePlatformPermission(actorId, code)
    }

    /**
     * Refuses a system actor: a person makes and checks rules (decision C). Recorded `DENIED`.
     */
    fun requirePerson(
        actorId: UUID,
        packId: UUID,
        versionId: UUID?,
        transition: RegulatoryPackVersionTransition,
    ) {
        if (SystemActor.isSystemActor(actorId)) {
            refuse(actorId, packId, versionId, transition, RegulatoryPackVersionErrors.systemActor)
        }
    }

    /** Refuses an actor other than [version]'s author (decision D). Recorded `DENIED`. */
    fun requireAuthor(
        actorId: UUID,
        version: RegulatoryPackVersion,
        transition: RegulatoryPackVersionTransition,
    ) {
        if (version.proposedBy != actorId) {
            refuse(actorId, version, transition, RegulatoryPackVersionErrors.notAuthor)
        }
    }

    /**
     * Refuses the author, then the submitter, of [version] as its checker (decision D, author
     * first). Recorded `DENIED`.
     */
    fun requireChecker(
        actorId: UUID,
        version: RegulatoryPackVersion,
        transition: RegulatoryPackVersionTransition,
    ) {
        if (version.proposedBy == actorId) {
            refuse(actorId, version, transition, RegulatoryPackVersionErrors.checkerIsAuthor)
        }
        if (version.submittedBy == actorId) {
            refuse(actorId, version, transition, RegulatoryPackVersionErrors.checkerIsSubmitter)
        }
    }

    /**
     * Requires [digest], recomputed from the stored content, to be the version's recorded content
     * digest (decision H). A mismatch is refused and audited `DENIED`: the content changed since it
     * was submitted, which the checker must see.
     */
    fun requireDigest(
        actorId: UUID,
        version: RegulatoryPackVersion,
        digest: String,
        transition: RegulatoryPackVersionTransition,
    ) {
        if (version.contentDigest != digest) {
            refuse(actorId, version, transition, RegulatoryPackVersionErrors.contentMismatch)
        }
    }

    /**
     * Returns [reason] when it is present and at most [PackVersionLimits.MAX_REASON] code points
     * (decision E). Not audited: a reason is an input, not an identity rule.
     */
    fun requireReason(reason: String?): String {
        if (reason.isNullOrBlank()) throw RegulatoryPackVersionErrors.reasonRequired
        if (reason.codePointCount(0, reason.length) > PackVersionLimits.MAX_REASON) {
            throw RegulatoryPackVersionErrors.reasonTooLong
        }
        return reason
    }

    /**
     * Requires a change summary that is present and at most [PackVersionLimits.MAX_SUMMARY] code
     * points (decision E).
     */
    fun requireSummary(summary: String) {
        val invalid =
            summary.isBlank() ||
                summary.codePointCount(0, summary.length) > PackVersionLimits.MAX_SUMMARY
        if (invalid) throw RegulatoryPackVersionErrors.changeSummaryInvalid
    }

    /** Requires at most [PackVersionLimits.MAX_PARAMETERS] parameters (decision F). */
    fun requireParameterCount(count: Int) {
        if (count > PackVersionLimits.MAX_PARAMETERS) {
            throw RegulatoryPackVersionErrors.tooManyParameters
        }
    }

    /**
     * Today for the pack [packId] (decision I, narrowed by #512 decision P): the later of the UTC
     * date and the greatest business date of the tenants bound to the pack.
     */
    fun currentDate(packId: UUID): LocalDate =
        PackVersionCurrentDate.of(
            LocalDate.now(clock.withZone(ZoneOffset.UTC)),
            marketDates.greatestBusinessDateOfBound(packId),
        )

    /** Requires [effectiveFrom] to be after today for the pack [packId] (decision I). */
    fun requireFuture(
        effectiveFrom: LocalDate,
        packId: UUID,
    ) {
        if (!effectiveFrom.isAfter(currentDate(packId))) {
            throw RegulatoryPackVersionErrors.effectiveFromNotFuture
        }
    }

    private fun refuse(
        actorId: UUID,
        version: RegulatoryPackVersion,
        transition: RegulatoryPackVersionTransition,
        failure: ApplicationException,
    ): Nothing {
        refuse(actorId, version.packId, version.id, transition, failure)
    }

    private fun refuse(
        actorId: UUID,
        packId: UUID,
        versionId: UUID?,
        transition: RegulatoryPackVersionTransition,
        failure: ApplicationException,
    ): Nothing {
        audit.denied(actorId, packId, versionId, transition, failure.code)
        throw failure
    }
}

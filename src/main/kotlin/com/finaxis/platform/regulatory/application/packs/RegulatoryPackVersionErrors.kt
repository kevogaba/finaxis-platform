package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException

/**
 * The named refusals of the pack version lifecycle (#509, ADR 0060 decision Q). Each code is
 * stable so a client can act on it. Every detail is fixed text: no value, citation, reason or
 * digest is ever named (ADR 0060 decision N). Each refusal is a property that builds its
 * exception, so a service throws `RegulatoryPackVersionErrors.notAuthor`; a property, not a
 * function, keeps this object within detekt's function budget. Each access builds a new exception:
 * never hold one in a shared constant, since a thrown exception carries its own stack trace.
 */
object RegulatoryPackVersionErrors {
    /** The pack id names no pack. */
    const val PACK_NOT_FOUND = "regulatory.pack_not_found"

    /**
     * The pack is retired, so no version may be proposed, amended, submitted or approved. A
     * pending version can still be returned or rejected, so it has a legal exit, and a draft can
     * still be withdrawn (ADR 0060 W1; a withdrawn or rejected version changes no rule in force).
     */
    const val PACK_RETIRED = "regulatory.pack_retired"

    /** The version id names no version of the pack. */
    const val PACK_VERSION_NOT_FOUND = "regulatory.pack_version_not_found"

    /** The version's status does not allow the requested transition. */
    const val TRANSITION_NOT_ALLOWED = "regulatory.pack_version_transition_not_allowed"

    /** The version changed since it was read. */
    const val STALE = "regulatory.pack_version_stale"

    /** The pack already has a version in preparation (the open-version rule). */
    const val IN_PREPARATION = "regulatory.pack_version_in_preparation"

    /** The version number is already taken for the pack. */
    const val NUMBER_TAKEN = "regulatory.pack_version_number_taken"

    /** The version's effective dates overlap another version of the pack. */
    const val DATES_OVERLAP = "regulatory.pack_version_dates_overlap"

    /** Closing the predecessor would leave a gap in the pack's dates. */
    const val NOT_CONTIGUOUS = "regulatory.pack_version_not_contiguous"

    /** The recomputed content digest differs from the one recorded at submission. */
    const val CONTENT_MISMATCH = "regulatory.pack_version_content_mismatch"

    /** The effective date is not after the pack's latest approved version. */
    const val STARTS_BEFORE_PREDECESSOR = "regulatory.pack_version_starts_before_predecessor"

    /** The effective date is not after the current date. */
    const val EFFECTIVE_FROM_NOT_FUTURE = "regulatory.pack_version_effective_from_not_future"

    /** The version carries more parameters than [PackVersionLimits.MAX_PARAMETERS]. */
    const val TOO_MANY_PARAMETERS = "regulatory.pack_version_too_many_parameters"

    /** The change summary is blank or longer than [PackVersionLimits.MAX_SUMMARY]. */
    const val CHANGE_SUMMARY_INVALID = "regulatory.pack_version_change_summary_invalid"

    /** A reason is required and was blank. */
    const val REASON_REQUIRED = "regulatory.pack_version_reason_required"

    /** A reason is longer than [PackVersionLimits.MAX_REASON]. */
    const val REASON_TOO_LONG = "regulatory.pack_version_reason_too_long"

    /** A system actor tried to make or check a version. */
    const val SYSTEM_ACTOR = "regulatory.pack_version_system_actor"

    /** Someone other than the version's author tried to act on it as its author. */
    const val NOT_AUTHOR = "regulatory.pack_version_not_author"

    /** The version's author tried to check it. */
    const val CHECKER_IS_AUTHOR = "regulatory.pack_version_checker_is_author"

    /** The version's submitter tried to check it. */
    const val CHECKER_IS_SUBMITTER = "regulatory.pack_version_checker_is_submitter"

    /** The pack does not exist in this platform. */
    val packNotFound: ResourceNotFoundException
        get() = ResourceNotFoundException(PACK_NOT_FOUND, "The regulatory pack was not found.")

    /** The pack is retired. */
    val packRetired: ConflictException
        get() = ConflictException(PACK_RETIRED, "The regulatory pack is retired.")

    /** The version does not exist. */
    val versionNotFound: ResourceNotFoundException
        get() = ResourceNotFoundException(PACK_VERSION_NOT_FOUND, "The pack version was not found.")

    /** The transition is not legal from the version's status. */
    val transitionNotAllowed: ConflictException
        get() =
            ConflictException(
                TRANSITION_NOT_ALLOWED,
                "The pack version cannot make that transition from its current status.",
            )

    /** The version changed since it was read. */
    val stale: ConflictException
        get() =
            ConflictException(
                STALE,
                "The pack version changed since it was read. Reload it and try again.",
            )

    /** The pack already has a version in preparation. */
    val inPreparation: ConflictException
        get() =
            ConflictException(
                IN_PREPARATION,
                "The pack already has a version in preparation.",
            )

    /** The version number is taken. */
    val numberTaken: ConflictException
        get() = ConflictException(NUMBER_TAKEN, "That version number is already taken.")

    /** The effective dates overlap another version. */
    val datesOverlap: ConflictException
        get() =
            ConflictException(
                DATES_OVERLAP,
                "The version's dates overlap another version of the pack.",
            )

    /** Closing the predecessor would leave a gap. */
    val notContiguous: ConflictException
        get() =
            ConflictException(
                NOT_CONTIGUOUS,
                "The predecessor version would leave a gap in the pack's dates.",
            )

    /** The content changed since submission. */
    val contentMismatch: ConflictException
        get() =
            ConflictException(
                CONTENT_MISMATCH,
                "The version's content no longer matches the digest recorded at submission.",
            )

    /** The effective date is before the latest approved version starts. */
    val startsBeforePredecessor: InvalidOperationException
        get() =
            InvalidOperationException(
                STARTS_BEFORE_PREDECESSOR,
                "The version must take effect after the pack's latest approved version.",
            )

    /**
     * The domain refusal a lifecycle function's refusal stands for (review F2): the Q2 date is the
     * same 422 the service's own check raises, a predecessor that moved is a 409 `stale`, and any
     * other refused transition is the 409 the state machine names. Built, never shared.
     */
    fun forFunctionRefusal(refusal: PackVersionFunctionRefusal): ApplicationException =
        when (refusal) {
            PackVersionFunctionRefusal.EFFECTIVE_FROM_NOT_FUTURE -> effectiveFromNotFuture
            PackVersionFunctionRefusal.PREDECESSOR_STARTS_NOT_BEFORE -> startsBeforePredecessor
            PackVersionFunctionRefusal.PREDECESSOR_CHANGED -> stale
            PackVersionFunctionRefusal.REFUSED -> transitionNotAllowed
        }

    /** The effective date is not in the future. */
    val effectiveFromNotFuture: InvalidOperationException
        get() =
            InvalidOperationException(
                EFFECTIVE_FROM_NOT_FUTURE,
                "The version must take effect after the current date.",
            )

    /** Too many parameters. */
    val tooManyParameters: InvalidOperationException
        get() =
            InvalidOperationException(
                TOO_MANY_PARAMETERS,
                "The version holds more parameters than the limit allows.",
            )

    /** The change summary is invalid. */
    val changeSummaryInvalid: InvalidOperationException
        get() =
            InvalidOperationException(
                CHANGE_SUMMARY_INVALID,
                "The change summary must be present and at most " +
                    "${PackVersionLimits.MAX_SUMMARY} characters.",
            )

    /** A reason is required. */
    val reasonRequired: InvalidOperationException
        get() = InvalidOperationException(REASON_REQUIRED, "A reason is required.")

    /** A reason is too long. */
    val reasonTooLong: InvalidOperationException
        get() =
            InvalidOperationException(
                REASON_TOO_LONG,
                "The reason is longer than " +
                    "${PackVersionLimits.MAX_REASON} characters.",
            )

    /** A system actor cannot make or check a version. */
    val systemActor: ForbiddenOperationException
        get() =
            ForbiddenOperationException(
                SYSTEM_ACTOR,
                "A system actor cannot make or check a regulatory pack version.",
            )

    /** Only the author may act on the version as its author. */
    val notAuthor: ForbiddenOperationException
        get() = ForbiddenOperationException(NOT_AUTHOR, "Only the version's author may do this.")

    /** The author cannot check the version. */
    val checkerIsAuthor: ForbiddenOperationException
        get() =
            ForbiddenOperationException(
                CHECKER_IS_AUTHOR,
                "The version's author cannot check it.",
            )

    /** The submitter cannot check the version. */
    val checkerIsSubmitter: ForbiddenOperationException
        get() =
            ForbiddenOperationException(
                CHECKER_IS_SUBMITTER,
                "The version's submitter cannot check it.",
            )
}

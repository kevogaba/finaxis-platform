package com.finaxis.platform.regulatory.application.packs

/**
 * The database constraints a pack-version write can break under a concurrent request (#509
 * decision K). Each names the rule the service's own pre-check states, so a race that gets past
 * the pre-check is answered with a 409 rather than a 500.
 */
enum class PackVersionConstraint {
    /** `uq_regulatory_pack_version_number`: the version number is already taken for the pack. */
    NUMBER_TAKEN,

    /** `uq_regulatory_pack_version_open`: the pack already has a version in preparation. */
    OPEN_VERSION_EXISTS,

    /** `ex_regulatory_pack_version_no_overlap`: an approved window of the pack overlaps. */
    DATES_OVERLAP,
}

/**
 * A pack-version write refused by [constraint] (#509 decision K). The transaction is aborted, so
 * the caller writes nothing after it; the cause is the driver exception, whose message is never
 * shown.
 */
class PackVersionConstraintViolation(
    val constraint: PackVersionConstraint,
    cause: Throwable,
) : RuntimeException("A regulatory pack version constraint was violated: $constraint.", cause)

/**
 * The refusals a lifecycle function (`regulatory_lifecycle.*`, V68) raises as SQLSTATE `42501`,
 * named by what they mean to the service (review F2). The function's message is never shown.
 */
enum class PackVersionFunctionRefusal {
    /** The version does not start after today, or after a bound tenant's business date. */
    EFFECTIVE_FROM_NOT_FUTURE,

    /** The predecessor does not start strictly before the version. */
    PREDECESSOR_STARTS_NOT_BEFORE,

    /** The named predecessor is no longer the pack's open approved version (a concurrent act). */
    PREDECESSOR_CHANGED,

    /** Any other refused transition or field the lifecycle never writes. */
    REFUSED,
}

/**
 * A lifecycle function refused a write with SQLSTATE `42501` (V68); [refusal] names what it meant.
 * The transaction is aborted, so the caller writes nothing after it.
 */
class PackVersionFunctionRefused(
    val refusal: PackVersionFunctionRefusal,
    cause: Throwable,
) : RuntimeException("A regulatory pack version lifecycle function refused: $refusal.", cause)

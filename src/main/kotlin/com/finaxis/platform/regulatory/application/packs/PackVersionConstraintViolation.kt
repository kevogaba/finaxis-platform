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

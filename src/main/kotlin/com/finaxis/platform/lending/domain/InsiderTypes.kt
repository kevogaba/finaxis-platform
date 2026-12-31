package com.finaxis.platform.lending.domain

/** Why a member is an insider of the society (ADR 0069 N3). */
enum class InsiderCapacity {
    /** They sit on the board. */
    BOARD,

    /** They sit on a committee. */
    COMMITTEE,

    /** They manage the society or a part of it. */
    MANAGER,

    /** They work for it. */
    EMPLOYEE,

    /** They are related to a member who is one of the above. */
    RELATED,
}

/** How a related insider is related to the other member. */
enum class InsiderRelationship {
    /** Husband or wife. */
    SPOUSE,

    /** Son or daughter. */
    CHILD,

    /** Father or mother. */
    PARENT,

    /** Brother or sister. */
    SIBLING,

    /** They do business together. */
    BUSINESS,

    /** Another relation, and what stays once the data of an erased member is removed. */
    OTHER,
}

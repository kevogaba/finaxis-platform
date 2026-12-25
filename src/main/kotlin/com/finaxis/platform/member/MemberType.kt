package com.finaxis.platform.member

/** The kinds of member (ADR 0062 "Catalogue"). The by-laws decide which are captured. */
enum class MemberType {
    /** One person. */
    INDIVIDUAL,

    /** Two or more people holding one membership. */
    JOINT,

    /** A group. */
    GROUP,

    /** A legal entity. */
    CORPORATE,
}

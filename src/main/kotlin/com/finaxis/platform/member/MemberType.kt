package com.finaxis.platform.member

/** The kinds of member (ADR 0062 "Catalogue"). Only [INDIVIDUAL] is captured until #541. */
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

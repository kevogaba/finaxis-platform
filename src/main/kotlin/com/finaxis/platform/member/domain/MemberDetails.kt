package com.finaxis.platform.member.domain

/** A person's gender as recorded at capture. */
enum class Gender {
    /** Female. */
    FEMALE,

    /** Male. */
    MALE,

    /** Another gender. */
    OTHER,

    /** Not disclosed. */
    UNDISCLOSED,
}

/** A person's marital status as recorded at capture. */
enum class MaritalStatus {
    /** Single. */
    SINGLE,

    /** Married. */
    MARRIED,

    /** Divorced. */
    DIVORCED,

    /** Widowed. */
    WIDOWED,

    /** Separated. */
    SEPARATED,

    /** Not disclosed. */
    UNDISCLOSED,
}

/** The two address kinds a member may hold, one current of each. */
enum class AddressType {
    /** Where they live. */
    PHYSICAL,

    /** Where post reaches them. */
    POSTAL,
}

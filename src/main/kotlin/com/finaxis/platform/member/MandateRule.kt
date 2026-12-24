package com.finaxis.platform.member

/** How many signatories of a joint, group or company member sign for it (ADR 0062). */
enum class MandateRule(
    private val minimum: Int,
) {
    /** Any one signatory. */
    ANY_ONE(1),

    /** Any two signatories. */
    ANY_TWO(2),

    /** Every signatory who can sign. */
    ALL(1),
    ;

    /**
     * The fewest signatories who can sign with which a member of [memberType] may act under this
     * rule. A joint member is its holders, so it has at least two of them.
     */
    fun requiredSignatories(memberType: MemberType): Int =
        if (memberType == MemberType.JOINT) maxOf(minimum, JOINT_HOLDERS) else minimum

    private companion object {
        const val JOINT_HOLDERS = 2
    }
}

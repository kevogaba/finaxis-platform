package com.finaxis.platform.member.domain

/**
 * Whether a signatory in this state still signs. One who is suspended, leaving or gone does not
 * count towards a mandate; a dormant one does.
 */
val MemberStatus.countsTowardsMandate: Boolean
    get() = this == MemberStatus.ACTIVE || this == MemberStatus.DORMANT

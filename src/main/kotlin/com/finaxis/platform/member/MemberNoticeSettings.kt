package com.finaxis.platform.member

import java.util.UUID

/** Which notices a tenant sends its members, implemented where settings live. */
fun interface MemberNoticeSettings {
    /** Whether a changed phone number is announced to the old one (decision 40). */
    fun noticesContactChange(organisationId: UUID): Boolean
}

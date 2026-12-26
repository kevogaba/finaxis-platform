package com.finaxis.platform.member

import java.util.UUID

/** What a tenant asks of an exit, implemented where settings live. */
fun interface MemberExitSettings {
    /** Whether a voluntary exit completes only with the member's signed request (decision 45). */
    fun requiresSignedRequest(organisationId: UUID): Boolean
}

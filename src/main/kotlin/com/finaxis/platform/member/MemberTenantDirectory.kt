package com.finaxis.platform.member

import java.util.UUID

/** Which tenants the member register's own daily work runs for. `lifecycle` implements it. */
fun interface MemberTenantDirectory {
    /** Every tenant in operation: suspended and closed ones send their members nothing. */
    fun activeOrganisationIds(): List<UUID>
}

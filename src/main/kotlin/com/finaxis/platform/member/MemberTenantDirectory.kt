package com.finaxis.platform.member

import java.util.UUID

/**
 * Which tenants the daily work about members runs for, the register's own and a product's.
 * `lifecycle` implements it.
 */
fun interface MemberTenantDirectory {
    /** Every tenant in operation: suspended and closed ones send their members nothing. */
    fun activeOrganisationIds(): List<UUID>
}

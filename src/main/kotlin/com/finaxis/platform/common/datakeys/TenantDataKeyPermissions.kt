package com.finaxis.platform.common.datakeys

/**
 * The permission codes of tenant data keys, seeded by `V61` (#505, ADR 0060 Q9). Both are
 * `PLATFORM` scope and held by `PLATFORM_SUPER_ADMIN` only.
 */
object TenantDataKeyPermissions {
    /** Reads a tenant's key versions and their status, never key material. */
    const val VIEW = "tenant_data_key.view"

    /** Rotates a key, destroys a retired version and re-wraps keys under the current KEK. */
    const val ROTATE = "tenant_data_key.rotate"
}

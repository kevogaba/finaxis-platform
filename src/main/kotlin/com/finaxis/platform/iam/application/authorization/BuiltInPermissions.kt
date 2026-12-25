package com.finaxis.platform.iam.application.authorization

/**
 * The permission codes every `ACTIVE` membership holds without a role or a grant, because without
 * them a member cannot sign in: choosing an organisation, choosing an assigned branch and reading
 * their own profile (ADR 0065).
 *
 * No role, and no direct `DENY`, takes them away. A person is kept out of an organisation by
 * suspending or revoking their membership.
 */
object BuiltInPermissions {
    /** The built-in codes, held tenant-wide. */
    val CODES: Set<String> =
        setOf("auth.select_organisation", "auth.select_branch", "iam.profile.read")
}

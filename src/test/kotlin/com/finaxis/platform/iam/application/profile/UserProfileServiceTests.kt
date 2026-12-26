package com.finaxis.platform.iam.application.profile

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.authorization.AccessDeniedException
import com.finaxis.platform.iam.application.authorization.BuiltInPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.port.outbound.PermissionEffectAssignment
import com.finaxis.platform.iam.application.port.outbound.PermissionResolutionQueries
import com.finaxis.platform.iam.application.port.outbound.PermissionScope
import com.finaxis.platform.iam.application.port.outbound.ProfileBranch
import com.finaxis.platform.iam.application.port.outbound.ProfileMembership
import com.finaxis.platform.iam.application.port.outbound.ProfileOrganisation
import com.finaxis.platform.iam.application.port.outbound.ProfileRole
import com.finaxis.platform.iam.application.port.outbound.UserProfileLookup
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.OrganisationStatus
import com.finaxis.platform.iam.domain.PermissionEffect
import com.finaxis.platform.iam.domain.RoleStatus
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class UserProfileServiceTests {
    @Test
    fun `profile assembles selected branch roles and sorted permissions`() {
        val organisationId = uuidV7()
        val membershipId = uuidV7()
        val selectedBranchId = uuidV7()
        val otherBranchId = uuidV7()
        val principal =
            principal(
                organisationId = organisationId,
                membershipId = membershipId,
                branchId = selectedBranchId,
                permissions = setOf("logistics.shipment.approve", "iam.profile.read"),
            )
        val lookup =
            FakeUserProfileLookup(
                organisation =
                    ProfileOrganisation(
                        organisationId,
                        "FINAXIS",
                        "Finaxis",
                        OrganisationStatus.ACTIVE,
                        "KE",
                    ),
                membership = ProfileMembership(membershipId, MembershipStatus.ACTIVE),
                branches =
                    listOf(
                        ProfileBranch(selectedBranchId, "HQ", "Head Office", "ACTIVE"),
                        ProfileBranch(otherBranchId, "OPS", "Operations", "ACTIVE"),
                    ),
                roles =
                    listOf(
                        ProfileRole(
                            uuidV7(),
                            "local-admin",
                            "Local Administrator",
                            RoleStatus.ACTIVE,
                        ),
                    ),
            )

        val profile = UserProfileService(lookup, FakeProfilePermissionQueries()).profile(principal)

        assertEquals(organisationId, profile.organisation.id)
        assertEquals(membershipId, profile.membership.id)
        assertEquals(selectedBranchId, profile.selectedBranch?.id)
        assertEquals(listOf("iam.profile.read", "logistics.shipment.approve"), profile.permissions)
        assertEquals(listOf("HQ", "OPS"), profile.branches.map { it.code })
        assertEquals(listOf("local-admin"), profile.roles.map { it.code })
    }

    @Test
    fun `profile lists each branch and role once and only the active ones`() {
        val organisationId = uuidV7()
        val membershipId = uuidV7()
        val hq = ProfileBranch(uuidV7(), "HQ", "Head Office", "ACTIVE")
        val suspended = ProfileBranch(uuidV7(), "OLD", "Old Branch", "SUSPENDED")
        val closed = ProfileBranch(uuidV7(), "GONE", "Closed Branch", "CLOSED")
        val admin = ProfileRole(uuidV7(), "admin", "Administrator", RoleStatus.ACTIVE)
        val disabled = ProfileRole(uuidV7(), "old", "Old Role", RoleStatus.DISABLED)
        val principal =
            principal(
                organisationId = organisationId,
                membershipId = membershipId,
                branchId = hq.id,
            )
        val lookup =
            FakeUserProfileLookup(
                organisation = ProfileOrganisation(organisationId),
                membership = ProfileMembership(membershipId),
                branches = listOf(hq, suspended, hq, closed),
                roles = listOf(admin, disabled, admin),
            )

        val profile = UserProfileService(lookup, FakeProfilePermissionQueries()).profile(principal)

        assertEquals(listOf(hq), profile.branches)
        assertEquals(hq, profile.selectedBranch)
        assertEquals(listOf(admin), profile.roles)
    }

    @Test
    fun `profile service itself also refuses a pinned branch that is not active`() {
        val suspended = ProfileBranch(uuidV7(), "OLD", "Old Branch", "SUSPENDED")
        val principal = principal(branchId = suspended.id)
        val lookup =
            FakeUserProfileLookup(
                organisation = ProfileOrganisation(principal.organisationId),
                membership = ProfileMembership(principal.membershipId),
                branches = listOf(suspended),
            )

        assertThrows<AccessDeniedException> {
            UserProfileService(lookup, FakeProfilePermissionQueries()).profile(principal)
        }
    }

    @Test
    fun `profile rejects missing selected organisation`() {
        val principal = principal()
        val lookup = FakeUserProfileLookup(membership = ProfileMembership(principal.membershipId))

        assertThrows<AccessDeniedException> {
            UserProfileService(lookup, FakeProfilePermissionQueries()).profile(principal)
        }
    }

    @Test
    fun `profile rejects missing selected membership`() {
        val principal = principal()
        val lookup =
            FakeUserProfileLookup(
                organisation = ProfileOrganisation(principal.organisationId),
            )

        assertThrows<AccessDeniedException> {
            UserProfileService(lookup, FakeProfilePermissionQueries()).profile(principal)
        }
    }

    @Test
    fun `profile rejects branch outside assigned branches`() {
        val principal = principal(branchId = uuidV7())
        val lookup =
            FakeUserProfileLookup(
                organisation = ProfileOrganisation(principal.organisationId),
                membership = ProfileMembership(principal.membershipId),
                branches = listOf(ProfileBranch(uuidV7(), "OPS", "Operations", "ACTIVE")),
            )

        assertThrows<AccessDeniedException> {
            UserProfileService(lookup, FakeProfilePermissionQueries()).profile(principal)
        }
    }

    @Test
    fun `a tenant grant is reported once as TENANT and a branch-only grant as BRANCH`() {
        val branchA = uuidV7()
        val branchB = uuidV7()
        val queries =
            FakeProfilePermissionQueries(
                grants =
                    listOf(
                        PermissionScope(
                            "b.view",
                            PermissionScope.Scope.BRANCH,
                            listOf(branchA, branchB),
                        ),
                        PermissionScope("a.view", PermissionScope.Scope.TENANT),
                        PermissionScope("a.view", PermissionScope.Scope.BRANCH, listOf(branchA)),
                    ),
            )

        val scopes = scopesOf(queries)

        assertEquals(
            withBuiltIn(
                PermissionScope("a.view", PermissionScope.Scope.TENANT),
                PermissionScope("b.view", PermissionScope.Scope.BRANCH, listOf(branchA, branchB)),
            ),
            scopes,
        )
    }

    @Test
    fun `a direct DENY removes the code from every scope and a direct ALLOW is tenant wide`() {
        val branch = uuidV7()
        val queries =
            FakeProfilePermissionQueries(
                grants =
                    listOf(
                        PermissionScope("denied.tenant", PermissionScope.Scope.TENANT),
                        PermissionScope(
                            "denied.branch",
                            PermissionScope.Scope.BRANCH,
                            listOf(branch),
                        ),
                        PermissionScope("widened", PermissionScope.Scope.BRANCH, listOf(branch)),
                    ),
                effects =
                    listOf(
                        PermissionEffectAssignment("denied.tenant", PermissionEffect.DENY),
                        PermissionEffectAssignment("denied.branch", PermissionEffect.DENY),
                        PermissionEffectAssignment("widened", PermissionEffect.ALLOW),
                        PermissionEffectAssignment("direct.only", PermissionEffect.ALLOW),
                        PermissionEffectAssignment("both", PermissionEffect.ALLOW),
                        PermissionEffectAssignment("both", PermissionEffect.DENY),
                    ),
            )

        assertEquals(
            withBuiltIn(
                PermissionScope("direct.only", PermissionScope.Scope.TENANT),
                PermissionScope("widened", PermissionScope.Scope.TENANT),
            ),
            scopesOf(queries),
        )
    }

    @Test
    fun `an active membership with no grant reports the built-in codes as TENANT`() {
        assertEquals(
            listOf("auth.select_branch", "auth.select_organisation", "iam.profile.read")
                .map { PermissionScope(it, PermissionScope.Scope.TENANT) },
            scopesOf(FakeProfilePermissionQueries()),
        )
    }

    @Test
    fun `a built-in code stays TENANT whatever a branch grant or a direct DENY says`() {
        val queries =
            FakeProfilePermissionQueries(
                grants =
                    listOf(
                        PermissionScope(
                            "iam.profile.read",
                            PermissionScope.Scope.BRANCH,
                            listOf(uuidV7()),
                        ),
                    ),
                effects =
                    BuiltInPermissions.CODES.map {
                        PermissionEffectAssignment(it, PermissionEffect.DENY)
                    },
            )

        assertEquals(withBuiltIn(), scopesOf(queries))
    }

    @Test
    fun `a membership that is not active reports no scopes`() {
        val queries =
            FakeProfilePermissionQueries(
                grants = listOf(PermissionScope("a.view", PermissionScope.Scope.TENANT)),
            )

        assertEquals(emptyList(), scopesOf(queries, MembershipStatus.SUSPENDED))
    }

    /** [scopes] with the built-in codes every active membership holds, sorted by code. */
    private fun withBuiltIn(vararg scopes: PermissionScope): List<PermissionScope> {
        val builtIn =
            BuiltInPermissions.CODES.map { PermissionScope(it, PermissionScope.Scope.TENANT) }
        return (scopes.toList() + builtIn).sortedBy { it.code }
    }

    private fun scopesOf(
        queries: PermissionResolutionQueries,
        status: MembershipStatus = MembershipStatus.ACTIVE,
    ): List<PermissionScope> {
        val principal = principal(permissions = setOf("z.flat"))
        val lookup =
            FakeUserProfileLookup(
                organisation = ProfileOrganisation(principal.organisationId),
                membership = ProfileMembership(principal.membershipId, status),
            )
        val profile = UserProfileService(lookup, queries).profile(principal)
        assertEquals(listOf("z.flat"), profile.permissions)
        return profile.permissionScopes
    }

    private fun principal(
        organisationId: UUID = uuidV7(),
        membershipId: UUID = uuidV7(),
        branchId: UUID? = null,
        permissions: Set<String> = emptySet(),
    ): AppPrincipal =
        AppPrincipal(
            userId = uuidV7(),
            keycloakSubject = "subject",
            organisationId = organisationId,
            membershipId = membershipId,
            branchId = branchId,
            email = "user@example.com",
            fullName = "Example User",
            permissions = permissions,
        )
}

private class FakeUserProfileLookup(
    private val organisation: ProfileOrganisation? = null,
    private val membership: ProfileMembership? = null,
    private val branches: List<ProfileBranch> = emptyList(),
    private val roles: List<ProfileRole> = emptyList(),
) : UserProfileLookup {
    override fun organisation(organisationId: UUID): ProfileOrganisation? = organisation

    override fun membership(membershipId: UUID): ProfileMembership? = membership

    override fun assignedBranches(membershipId: UUID): List<ProfileBranch> = branches

    override fun assignedRoles(membershipId: UUID): List<ProfileRole> = roles
}

private fun ProfileOrganisation(id: UUID): ProfileOrganisation =
    ProfileOrganisation(id, "FINAXIS", "Finaxis", OrganisationStatus.ACTIVE, "KE")

private fun ProfileMembership(id: UUID): ProfileMembership =
    ProfileMembership(id, MembershipStatus.ACTIVE)

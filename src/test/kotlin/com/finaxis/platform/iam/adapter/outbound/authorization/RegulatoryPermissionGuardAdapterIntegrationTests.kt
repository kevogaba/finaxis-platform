package com.finaxis.platform.iam.adapter.outbound.authorization

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The regulatory permission port answered by identity (#509, decision B): a mutation code is
 * checked with the view the catalogue pairs with it, at platform scope, and a missing view is
 * named in the refusal.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPermissionGuardAdapterIntegrationTests(
    private val adapter: RegulatoryPermissionGuardAdapter,
    organisations: OrganisationProvisioningService,
    private val dsl: DSLContext,
) {
    private val fixture = TenantAdminOrganisationFixture(organisations, dsl)

    @Test
    fun `a mutation granted with its view passes`() {
        val operator = seedUser("pack-proposer")
        fixture.grantPlatformPermissionsWithViews(operator, PROPOSE)

        withRequestContext { adapter.requirePlatformPermission(operator, PROPOSE) }
    }

    @Test
    fun `a mutation granted without its view is refused naming the view`() {
        val operator = seedUser("pack-exact")
        fixture.grantPlatformPermissionsExactly(operator, PROPOSE)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                withRequestContext { adapter.requirePlatformPermission(operator, PROPOSE) }
            }

        assertTrue(refusal.message.orEmpty().contains(PACK_VIEW), refusal.message)
    }

    @Test
    fun `an actor with no grant is refused naming the mutation`() {
        val operator = seedUser("pack-none")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                withRequestContext { adapter.requirePlatformPermission(operator, APPROVE) }
            }

        assertTrue(refusal.message.orEmpty().contains(APPROVE), refusal.message)
    }

    @Test
    fun `the system actor passes the port without a grant, so a service must refuse it itself`() {
        withRequestContext { adapter.requirePlatformPermission(SystemActor.ID, PROPOSE) }
    }

    @Test
    fun `a tenant holder of the profile view passes in its own tenant`() {
        val member = seedUser("profile-reader")
        val organisation =
            fixture.createActiveOrganisationWithMember("profile-own", member, PROFILE_VIEW)

        withRequestContext { adapter.requireTenantPermission(member, organisation, PROFILE_VIEW) }
    }

    @Test
    fun `a holder in another tenant is refused naming the profile view`() {
        val member = seedUser("profile-stranger")
        fixture.createActiveOrganisationWithMember("profile-held", member, PROFILE_VIEW)
        val other =
            fixture.createActiveOrganisationWithMember("profile-other", member, "branch.view")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                withRequestContext {
                    adapter.requireTenantPermission(member, other, PROFILE_VIEW)
                }
            }

        assertTrue(refusal.message.orEmpty().contains(PROFILE_VIEW), refusal.message)
    }

    /** An active user with no platform grant at all (the operator helper grants super admin). */
    private fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@regulatory.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private companion object {
        const val PACK_VIEW = "regulatory_pack.view"
        const val PROPOSE = "regulatory_pack.propose"
        const val APPROVE = "regulatory_pack.approve"
        const val PROFILE_VIEW = "regulatory_policy.view"
    }
}

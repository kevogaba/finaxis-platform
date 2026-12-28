package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import java.util.UUID

/** What the change tests share: an admitted member and the calls on their changes. */
open class MemberChangeApiTestSupport(
    mockMvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : MemberPrivacyApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
    protected inner class Admitted(
        val tenant: Tenant,
        val branch: UUID,
        val member: UUID,
    ) {
        val maker get() = tenant.maker
        val checker = holder(MemberPermissions.CHANGE_APPROVE)

        fun holder(vararg codes: String): AppPrincipalAuthenticationToken {
            val user = seedUser("change-holder")
            fixture.grantTenantPermissionsWithViews(
                tenant.id,
                user,
                MemberPermissions.VIEW,
                *codes,
            )
            return token(tenant.id, user, codes.toSet() + MemberPermissions.VIEW)
        }
    }

    /** An ACTIVE member with a phone (row version 1) and a next of kin (row version 2). */
    protected fun admittedMember(): Admitted {
        val tenant = tenant()
        val branch = branch(tenant.id)
        val id = captureId(tenant.maker, Form(branch).capture())
        identify(tenant.maker, id).expect(200)
        relate(tenant.maker, id)
        admitted(id, "M-${id.toString().takeLast(8)}", "ACTIVE", null)
        return Admitted(tenant, branch, id)
    }

    /** An ACTIVE member turned into a group; a group's capture needs by-laws. */
    protected fun group(admitted: Admitted): UUID {
        val id = captureId(admitted.maker, Form(admitted.branch).capture())
        admitted(id, "G-${id.toString().takeLast(8)}", "ACTIVE", null)
        dsl
            .update(MEMBER)
            .set(MEMBER.MEMBER_TYPE, "GROUP")
            .where(MEMBER.ID.eq(id))
            .execute()
        return id
    }

    protected fun signatories(vararg signing: Pair<UUID, String>) =
        mapOf(
            "mandate_rule" to "ANY_ONE",
            "signatories" to
                signing.map {
                    mapOf(
                        "member_id" to it.first,
                        "role" to it.second,
                    )
                },
        )

    protected fun ofTenant(admitted: Admitted) =
        MEMBER_REVISION.ORGANISATION_ID.eq(admitted.tenant.id)

    protected fun path(admitted: Admitted) = "${ApiPaths.MEMBERS}/${admitted.member}"

    protected fun changes(admitted: Admitted) = "${path(admitted)}/changes"

    protected fun propose(
        admitted: Admitted,
        vararg sections: Pair<String, Any?>,
        member: UUID = admitted.member,
        rowVersion: Long = 2,
    ): ResultActionsDsl =
        send(
            admitted.maker,
            "${ApiPaths.MEMBERS}/$member/changes",
            json("row_version" to rowVersion, *sections),
        )

    protected fun detail(
        admitted: Admitted,
        change: String,
        token: AppPrincipalAuthenticationToken = admitted.maker,
    ): ResultActionsDsl = get(token, "${changes(admitted)}/$change")

    protected fun act(
        token: AppPrincipalAuthenticationToken,
        admitted: Admitted,
        change: String,
        verb: String,
        rowVersion: Long,
    ): ResultActionsDsl =
        send(token, "${changes(admitted)}/$change/$verb", json("row_version" to rowVersion))
}

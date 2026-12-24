package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.LocalDate
import java.util.UUID

/** The registry, employers and employments the employer suites share. */
open class EmployerApiTestSupport(
    mockMvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
    protected data class Registry(
        val id: UUID,
        val maker: AppPrincipalAuthenticationToken,
        val checker: AppPrincipalAuthenticationToken,
    )

    /** A tenant whose maker and checker both hold every code this suite needs. */
    protected fun registry(): Registry {
        val tenant = tenant()
        val checker = seedUser("employer-checker")
        val codes =
            arrayOf(MemberPermissions.EMPLOYER_MANAGE, MemberPermissions.EMPLOYER_APPROVE)
        fixture.grantTenantPermissionsWithViews(tenant.id, tenant.maker.userId(), *codes)
        fixture.grantTenantPermissionsWithViews(
            tenant.id,
            checker,
            MemberPermissions.CAPTURE,
            *codes,
        )
        // The route gates read the token's authorities; the services read the grants.
        val authorities =
            codes.toSet() + MemberPermissions.CAPTURE + MemberPermissions.VIEW
        val maker = token(tenant.id, tenant.maker.userId(), authorities)
        return Registry(tenant.id, maker, token(tenant.id, checker, authorities))
    }

    protected fun AppPrincipalAuthenticationToken.userId(): UUID = principal.userId

    protected fun admit(
        member: UUID,
        number: String,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, "ACTIVE")
            .set(MEMBER.MEMBER_NUMBER, number)
            .set(MEMBER.ADMITTED_ON, LocalDate.of(2024, 1, 1))
            .where(MEMBER.ID.eq(member))
            .execute()
    }

    protected fun approved(
        tenant: Registry,
        code: String,
        name: String,
        checkOffCode: String?,
    ): UUID {
        val id = create(tenant.maker, code, name, checkOffCode).expect(201).id()
        decide(tenant.checker, id, "approve", 0).expect(200)
        return id
    }

    protected fun create(
        principal: AppPrincipalAuthenticationToken,
        code: String,
        name: String,
        checkOffCode: String?,
    ): ResultActionsDsl =
        send(
            principal,
            ApiPaths.EMPLOYERS,
            json("code" to code, "name" to name, "check_off_code" to checkOffCode),
        )

    protected fun change(
        principal: AppPrincipalAuthenticationToken,
        id: UUID,
        rowVersion: Long,
        name: String,
        checkOffCode: String?,
    ): ResultActionsDsl =
        mockMvc.put("${ApiPaths.EMPLOYERS}/$id") {
            with(authentication(principal))
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content =
                json(
                    "row_version" to rowVersion,
                    "name" to name,
                    "check_off_code" to checkOffCode,
                )
        }

    protected fun status(
        principal: AppPrincipalAuthenticationToken,
        id: UUID,
        verb: String,
        rowVersion: Long,
    ): ResultActionsDsl =
        send(principal, "${ApiPaths.EMPLOYERS}/$id/$verb", json("row_version" to rowVersion))

    protected fun decide(
        principal: AppPrincipalAuthenticationToken,
        id: UUID,
        verb: String,
        rowVersion: Long,
        reason: String? = null,
    ): ResultActionsDsl {
        val body =
            if (verb == "reject") {
                json("row_version" to rowVersion, "reason" to reason)
            } else {
                json("row_version" to rowVersion)
            }
        return send(principal, "${ApiPaths.EMPLOYERS}/$id/$verb", body)
    }

    protected fun send(
        principal: AppPrincipalAuthenticationToken,
        path: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            with(authentication(principal))
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    protected fun json(vararg fields: Pair<String, Any?>): String =
        apiJsonCodec.mapper.writeValueAsString(mapOf(*fields))

    protected fun list(
        principal: AppPrincipalAuthenticationToken,
        vararg query: Pair<String, String>,
    ): ResultActionsDsl =
        mockMvc.get(ApiPaths.EMPLOYERS) {
            with(authentication(principal))
            query.forEach { (name, value) -> param(name, value) }
        }

    protected fun read(
        principal: AppPrincipalAuthenticationToken,
        id: UUID,
    ): ResultActionsDsl =
        mockMvc.get("${ApiPaths.EMPLOYERS}/$id") { with(authentication(principal)) }

    protected fun employment(
        employer: UUID,
        payroll: String?,
        from: String,
        to: String? = null,
    ): Map<String, Any?> =
        mapOf(
            "employer_id" to employer,
            "payroll_number" to payroll,
            "from_date" to from,
            "to_date" to to,
        )

    protected fun employments(
        rowVersion: Long,
        vararg items: Map<String, Any?>,
    ): String = json("row_version" to rowVersion, "employments" to items.toList())

    protected fun replace(
        principal: AppPrincipalAuthenticationToken,
        member: UUID,
        body: String,
    ): ResultActionsDsl =
        mockMvc.put("${ApiPaths.MEMBERS}/$member/employments") {
            with(authentication(principal))
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    protected fun readEmployments(
        principal: AppPrincipalAuthenticationToken,
        member: UUID,
    ): ResultActionsDsl =
        mockMvc.get("${ApiPaths.MEMBERS}/$member/employments") {
            with(authentication(principal))
        }

    protected fun rows(member: UUID) =
        dsl
            .selectFrom(MEMBER_EMPLOYMENT)
            .where(MEMBER_EMPLOYMENT.MEMBER_ID.eq(member))
            .orderBy(MEMBER_EMPLOYMENT.ID)
            .fetch()

    protected fun audits(organisation: UUID): List<Pair<String, String>> =
        dsl
            .select(AUDIT_EVENT.ACTION, AUDIT_EVENT.OUTCOME)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
            .fetch { checkNotNull(it.value1()) to checkNotNull(it.value2()) }

    protected fun tools.jackson.databind.JsonNode.id(): UUID = UUID.fromString(text("id"))
}

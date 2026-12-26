package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/** The acts and reads of an exit, shared by its route tests (#547). */
open class MemberExitApiTestSupport(
    private val mvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : MemberApplicationApiTestSupport(mvc, dsl, apiJsonCodec, organisationProvisioningService) {
    protected fun admitted(
        society: Society,
        nationalId: String = "19900131AB",
        phone: String = society.rules.phone,
    ): UUID {
        val member = approved(society, nationalId, phone)
        act(society.approver, member, "admit").expect(200)
        return member
    }

    /** As the settings routes, or an approved request of ADR 0066, leave it. */
    protected fun setting(
        organisation: UUID,
        key: String,
        value: String,
    ) {
        dsl
            .insertInto(ORGANISATION_SETTING)
            .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
            .set(ORGANISATION_SETTING.SETTING_KEY, key)
            .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"$value\""))
            .set(ORGANISATION_SETTING.VALUE_TYPE, "BOOLEAN")
            .set(ORGANISATION_SETTING.EFFECTIVE_FROM, OffsetDateTime.now())
            .set(ORGANISATION_SETTING.CREATED_AT, OffsetDateTime.now())
            .set(ORGANISATION_SETTING.UPDATED_AT, OffsetDateTime.now())
            .execute()
    }

    protected fun ask(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        kind: String,
        extra: String = "",
        version: Long = version(member),
    ): ResultActionsDsl =
        mvc.post("${ApiPaths.MEMBERS}/$member/exits") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"kind":"$kind","row_version":$version$extra}"""
            with(authentication(token))
        }

    protected fun upload(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        exit: String,
        type: String,
    ): ResultActionsDsl =
        mvc.post(
            "${ApiPaths.MEMBERS}/$member/exits/$exit/documents/$type" +
                "?row_version=${exitVersion(exit)}",
        ) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_PDF
            content = "%PDF-1.7 ${uuidV7()}".toByteArray()
            with(authentication(token))
        }

    protected fun step(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        exit: String,
        route: String,
        reason: String? = null,
    ): ResultActionsDsl =
        act(token, member, "exits/$exit/$route", reason, Attempt(exitVersion(exit)))

    protected fun exitVersion(exit: String): Long =
        checkNotNull(
            dsl.fetchValue(MEMBER_EXIT.ROW_VERSION, MEMBER_EXIT.ID.eq(UUID.fromString(exit))),
        )

    protected fun list(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
    ): List<JsonNode> = read(token, "$member/exits").required("items").toList()

    protected fun missing(
        society: Society,
        member: UUID,
    ): List<String> =
        list(society.officer, member)
            .first()
            .required("missing_evidence")
            .toList()
            .map { it.asString() }

    protected fun queue(
        token: AppPrincipalAuthenticationToken,
        query: String = "",
    ): List<JsonNode> =
        get(token, "${ApiPaths.MEMBER_EXITS}$query")
            .expect(200)
            .required("items")
            .toList()

    protected fun assertCode(
        code: String,
        result: ResultActionsDsl,
        status: Int,
    ) = assertEquals(code, result.expect(status).text("code"))
}

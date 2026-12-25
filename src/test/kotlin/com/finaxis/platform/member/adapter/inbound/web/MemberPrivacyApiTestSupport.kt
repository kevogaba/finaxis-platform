package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DATA_SUBJECT_REQUEST
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_REASON
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertNotNull

/** The requests, records and dates the privacy and erasure tests share. */
open class MemberPrivacyApiTestSupport(
    mockMvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : EmployerApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
    @Autowired protected lateinit var settings: OrganisationSettingsStore

    @Autowired protected lateinit var businessDates: MemberBusinessDateLookup

    @Autowired protected lateinit var transactions: TransactionTemplate

    protected fun officer(organisation: UUID): AppPrincipalAuthenticationToken {
        val user = seedUser("privacy-officer")
        val codes =
            arrayOf(
                MemberPermissions.CONSENT_RECORD,
                MemberPermissions.REQUEST_MANAGE,
                MemberPermissions.REQUEST_APPROVE,
            )
        fixture.grantTenantPermissionsWithViews(organisation, user, *codes)
        return token(
            organisation,
            user,
            codes.toSet() + MemberPermissions.VIEW + MemberPermissions.REQUEST_VIEW,
        )
    }

    protected fun today(organisation: UUID): LocalDate =
        assertNotNull(businessDates.currentBusinessDate(organisation))

    protected fun approve(
        token: AppPrincipalAuthenticationToken,
        request: String,
        confirmation: String = NAME,
    ) = post(token, "$request/approve-erasure", json("confirmation" to confirmation))

    /** What the approver would read off the request. */
    protected fun confirmationFor(request: String): String =
        dsl
            .select(MEMBER.MEMBER_NUMBER, MEMBER.DISPLAY_NAME)
            .from(DATA_SUBJECT_REQUEST)
            .join(MEMBER)
            .on(MEMBER.ID.eq(DATA_SUBJECT_REQUEST.MEMBER_ID))
            .where(DATA_SUBJECT_REQUEST.ID.eq(UUID.fromString(request)))
            .fetchSingle()
            .let { it.value1() ?: checkNotNull(it.value2()) }

    /** A signatory row, without the by-laws a group's capture needs. */
    protected fun signs(
        organisation: UUID,
        member: UUID,
        signatory: UUID,
    ) {
        dsl
            .insertInto(MEMBER_SIGNATORY)
            .set(MEMBER_SIGNATORY.ORGANISATION_ID, organisation)
            .set(MEMBER_SIGNATORY.MEMBER_ID, member)
            .set(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID, signatory)
            .set(MEMBER_SIGNATORY.ROLE, "Chairperson")
            .set(MEMBER_SIGNATORY.CREATED_AT, OffsetDateTime.now())
            .set(MEMBER_SIGNATORY.UPDATED_AT, OffsetDateTime.now())
            .execute()
    }

    protected fun consent(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        purpose: String,
        granted: Boolean,
        channel: String? = null,
    ): ResultActionsDsl {
        val named = channel?.let { """"channel":"$it",""" }.orEmpty()
        return send(
            token,
            "${ApiPaths.MEMBERS}/$member/consents",
            """{"purpose":"$purpose",$named"granted":$granted,"method":"IN_PERSON",
                    "wording_version":"v1.2"}""",
        )
    }

    protected fun open(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        kind: String,
        receivedOn: LocalDate? = null,
        dueOn: LocalDate? = null,
    ): ResultActionsDsl {
        val dates =
            listOfNotNull(
                receivedOn?.let { ""","received_on":"${it.format(DATE)}"""" },
                dueOn?.let { ""","due_on":"${it.format(DATE)}"""" },
            ).joinToString("")
        return send(
            token,
            ApiPaths.DATA_SUBJECT_REQUESTS,
            """{"member_id":"$member","kind":"$kind"$dates}""",
        )
    }

    protected fun post(
        token: AppPrincipalAuthenticationToken,
        path: String,
        content: String = "{}",
    ) = send(token, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$path", content)

    protected fun get(
        token: AppPrincipalAuthenticationToken,
        path: String,
    ): ResultActionsDsl = mockMvc.get(path) { with(authentication(token)) }

    protected fun amend(
        token: AppPrincipalAuthenticationToken,
        path: String,
        content: String,
    ): ResultActionsDsl =
        mockMvc.put("${ApiPaths.MEMBERS}/$path") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            this.content = content
            with(authentication(token))
        }

    protected fun identify(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        rowVersion: Long = 0,
        phone: String = PHONE,
    ): ResultActionsDsl =
        amend(
            token,
            "$member/identifiers",
            """{"row_version":$rowVersion,"identifiers":[
                    {"identifier_type":"PHONE","value":"$phone"}]}""",
        )

    protected fun relate(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
    ) {
        amend(
            token,
            "$member/related-parties",
            """{"row_version":1,"related_parties":[{"relation_kind":"NEXT_OF_KIN",
                    "full_name":"Neema Kin","relationship":"Sister","contact":"0712000222"}]}""",
        ).expect(200)
    }

    protected fun member(id: UUID) = dsl.selectFrom(MEMBER).where(MEMBER.ID.eq(id)).fetchSingle()

    /** Writes an admitted or exited state directly: no route exits a member yet (#547). */
    protected fun admitted(
        id: UUID,
        number: String,
        status: String,
        exitedOn: LocalDate?,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, status)
            .set(MEMBER.MEMBER_NUMBER, number)
            .set(MEMBER.ADMITTED_ON, LocalDate.parse("2000-01-01"))
            .set(MEMBER.EXITED_ON, exitedOn)
            .where(MEMBER.ID.eq(id))
            .execute()
    }

    protected fun reject(
        organisation: UUID,
        id: UUID,
        on: LocalDate,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, "REJECTED")
            .where(MEMBER.ID.eq(id))
            .execute()
        val at = OffsetDateTime.parse("${on}T09:00:00Z")
        val logged = uuidV7()
        dsl
            .insertInto(MEMBER_TRANSITION_LOG)
            .set(MEMBER_TRANSITION_LOG.ID, logged)
            .set(MEMBER_TRANSITION_LOG.ORGANISATION_ID, organisation)
            .set(MEMBER_TRANSITION_LOG.ENTITY_ID, id)
            .set(MEMBER_TRANSITION_LOG.TRANSITION_NAME, "REJECT")
            .set(MEMBER_TRANSITION_LOG.STATUS_FROM, "UNDER_REVIEW")
            .set(MEMBER_TRANSITION_LOG.STATUS_TO, "REJECTED")
            .set(MEMBER_TRANSITION_LOG.CREATED_AT, at)
            .set(MEMBER_TRANSITION_LOG.UPDATED_AT, at)
            .execute()
        dsl
            .insertInto(MEMBER_TRANSITION_REASON)
            .set(MEMBER_TRANSITION_REASON.ORGANISATION_ID, organisation)
            .set(MEMBER_TRANSITION_REASON.MEMBER_ID, id)
            .set(MEMBER_TRANSITION_REASON.MEMBER_TRANSITION_LOG_ID, logged)
            .set(MEMBER_TRANSITION_REASON.REASON, REJECTION)
            .set(MEMBER_TRANSITION_REASON.CREATED_AT, at)
            .set(MEMBER_TRANSITION_REASON.UPDATED_AT, at)
            .execute()
    }

    protected fun retain(
        tenant: Tenant,
        years: String,
    ) {
        transactions.executeWithoutResult {
            settings.updateSettings(
                tenant.id,
                mapOf("member_exited_retention_years" to years),
                uuidV7(),
            )
        }
    }

    protected fun audits(
        organisation: UUID,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID.eq(organisation).and(AUDIT_EVENT.ACTION.eq(action)),
        )

    protected companion object {
        const val PHONE = "+255712000555"
        const val NEW_PHONE = "+255712000777"
        const val NAME = "Zawadi Neema Mollel"
        const val WAIT = 30L
        const val REJECTION = "Zawadi gave a false payslip"
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}

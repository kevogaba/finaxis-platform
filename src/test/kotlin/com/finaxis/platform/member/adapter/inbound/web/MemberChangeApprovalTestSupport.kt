package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.IDENTITY_VERIFICATION
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** An admitted member, and the steps of proposing and approving a change to them. */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
open class MemberChangeApprovalTestSupport(
    mockMvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : MemberApplicationApiTestSupport(
        mockMvc,
        dsl,
        apiJsonCodec,
        organisationProvisioningService,
    ) {
    @Autowired private lateinit var recipients: RecipientDirectory

    protected inner class Case(
        val society: Society,
        val member: UUID,
        val maker: AppPrincipalAuthenticationToken = society.maker,
    ) {
        val tenant get() = society.tenant.id
        val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
    }

    /** An ACTIVE individual with a national ID, a phone and an ID scan, all live. */
    protected fun admittedMember(
        society: Society = society(),
        nationalId: String = OLD_ID,
        phone: String = OLD_PHONE,
        taxId: String = "A$nationalId",
        beforeSubmission: (UUID) -> Unit = {},
    ): Case {
        val member = draft(society)
        details(society, member)
        identifiers(
            society,
            member,
            "NATIONAL_ID" to nationalId,
            "PHONE" to phone,
            "TAX_ID" to taxId,
        )
        nextOfKin(society, member)
        society.rules.documents.forEach { document(society, member, it) }
        consentToProcessing(society, member)
        beforeSubmission(member)
        submit(society, member).expect(200)
        admitted(member, "M-${member.toString().takeLast(8)}", "ACTIVE", null)
        return Case(society, member)
    }

    protected fun assertNewNumbersLive(case: Case) {
        val held =
            dsl
                .selectFrom(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(case.member))
                .fetch()
        val current = held.filter { it.supersededAt == null }
        assertEquals(3, current.size)
        assertTrue(current.all { it.isLive == true })
        assertTrue(held.filter { it.supersededAt != null }.none { it.isLive == true })
        val number = current.single { it.identifierType == "NATIONAL_ID" }
        assertEquals("VERIFIED", number.verificationStatus)
        val evidence =
            dsl
                .selectFrom(IDENTITY_VERIFICATION)
                .where(IDENTITY_VERIFICATION.MEMBER_IDENTIFIER_ID.eq(number.id))
                .fetchSingle()
        assertEquals("MANUAL", evidence.source)
        assertEquals("NATIONAL_ID_CARD", evidence.documentSeen)
        assertEquals(case.checker.userId(), evidence.verifiedBy)
    }

    protected fun assertDocumentsPromoted(
        old: UUID,
        vararg promoted: UUID,
    ) {
        assertEquals("SUPERSEDED", documentStatus(old))
        promoted.forEach { assertEquals("CURRENT", documentStatus(it)) }
    }

    protected fun assertNoticeToOldPhone(
        case: Case,
        oldPhone: UUID,
    ) {
        val dispatch =
            dsl
                .selectFrom(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(case.tenant))
                .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq(MemberEvents.CONTACT_CHANGED))
                .fetchSingle()
        assertEquals(oldPhone, dispatch.subjectId)
        val recipient =
            assertNotNull(
                recipients.resolve(
                    RecipientQuery(
                        case.tenant,
                        RecipientKind.MEMBER,
                        case.member,
                        MemberEvents.CONTACT_CHANGED,
                        oldPhone,
                    ),
                ),
            )
        assertEquals(OLD_PHONE, recipient.phoneNumber)
    }

    /** The change log says that an identifier's value changed, and holds it masked. */
    protected fun assertIdentifierValueMasked(case: Case) {
        val rows =
            dsl
                .select(CONFIGURATION_CHANGE.VALUE_MASKED)
                .from(CONFIGURATION_CHANGE)
                .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(case.tenant))
                .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq("member_identifier"))
                .and(CONFIGURATION_CHANGE.COLUMN_AFFECTED.eq("value_enc"))
                .and(CONFIGURATION_CHANGE.APPROVED_BY.eq(case.checker.userId()))
                .fetch(CONFIGURATION_CHANGE.VALUE_MASKED)
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it == true })
    }

    protected fun assertNoTypedValueWritten(case: Case) {
        val written =
            dsl
                .fetch(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(case.tenant))
                .formatJSON() +
                dsl
                    .fetch(
                        CONFIGURATION_CHANGE,
                        CONFIGURATION_CHANGE.ORGANISATION_ID.eq(case.tenant),
                    ).formatJSON() +
                dsl
                    .fetch(MEMBER_REVISION, MEMBER_REVISION.ORGANISATION_ID.eq(case.tenant))
                    .toString()
        listOf(NEW_ID, NEW_PHONE, OLD_ID, OLD_PHONE, "19991231ZZ", "Zawadi", "Mollel")
            .forEach { assertFalse(it in written, it) }
    }

    /** Proposes [section], has its approval refused, withdraws it and returns the code. */
    protected fun refused(
        case: Case,
        section: Pair<String, Any?>,
        vararg files: String,
    ): String {
        val change = propose(case, section, "documents" to files.isNotEmpty())
        var version = 0L
        files.forEach { version = upload(case, change, it, version).second }
        val result = approveChange(case.checker, case, change, version).expect(422)
        send(
            case.maker,
            "${path(case)}/changes/$change/withdraw",
            json("row_version" to version),
        ).expect(200)
        return result.text("code")
    }

    protected fun businessDate(
        case: Case,
        date: LocalDate,
    ) {
        database.ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(case.tenant))
            .execute()
    }

    protected fun registry(society: Society): Registry {
        val codes =
            arrayOf(MemberPermissions.EMPLOYER_MANAGE, MemberPermissions.EMPLOYER_APPROVE)
        val users = List(2) { seedUser("employer-hand") }
        val authorities =
            codes.toSet() + MemberPermissions.CAPTURE + MemberPermissions.VIEW
        val tokens =
            users.map {
                fixture.grantTenantPermissionsWithViews(
                    society.tenant.id,
                    it,
                    MemberPermissions.CAPTURE,
                    *codes,
                )
                token(society.tenant.id, it, authorities)
            }
        return Registry(society.tenant.id, tokens[0], tokens[1])
    }

    protected fun society(
        case: Case,
        vararg codes: String,
    ) = case.society.holder(*codes)

    protected fun path(case: Case) = "${ApiPaths.MEMBERS}/${case.member}"

    protected fun propose(
        case: Case,
        vararg sections: Pair<String, Any?>,
    ): String =
        send(
            case.maker,
            "${path(case)}/changes",
            json("row_version" to version(case.member), *sections),
        ).expect(201).text("id")

    protected fun approveChange(
        token: AppPrincipalAuthenticationToken,
        case: Case,
        change: String,
        rowVersion: Long,
        vararg typed: Pair<String, String>,
    ): ResultActionsDsl =
        send(
            token,
            "${path(case)}/changes/$change/approve",
            json(
                "row_version" to rowVersion,
                "confirmations" to
                    typed.map { (type, value) ->
                        mapOf("identifier_type" to type, "value" to value)
                    },
            ),
        )

    /** Returns the document id and the change's new version. */
    protected fun upload(
        case: Case,
        change: String,
        type: String,
        rowVersion: Long,
        replaces: UUID? = null,
    ): Pair<UUID, Long> {
        val named = replaces?.let { "&replaces=$it" }.orEmpty()
        val body: JsonNode =
            mockMvc
                .post(
                    "${path(case)}/changes/$change/documents/$type" +
                        "?row_version=$rowVersion$named",
                ) {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_PDF
                    content = "%PDF-1.7 approval".toByteArray()
                    with(authentication(case.maker))
                }.expect(201)
        return UUID.fromString(body.text("document_id")) to
            body.required("row_version").asLong()
    }

    protected fun identifierList(
        nationalId: String,
        phone: String,
    ) = listOf(
        mapOf("identifier_type" to "NATIONAL_ID", "value" to nationalId),
        mapOf("identifier_type" to "PHONE", "value" to phone),
        // Kept as admitted, so it is not typed again.
        mapOf("identifier_type" to "TAX_ID", "value" to "A$OLD_ID"),
    )

    protected fun identifierId(
        case: Case,
        type: String,
    ): UUID =
        checkNotNull(
            dsl
                .select(MEMBER_IDENTIFIER.ID)
                .from(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(case.member))
                .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq(type))
                .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull)
                .fetchOne(MEMBER_IDENTIFIER.ID),
        )

    protected fun currentDocument(
        case: Case,
        type: String,
    ): UUID =
        checkNotNull(
            dsl
                .select(MEMBER_DOCUMENT.ID)
                .from(MEMBER_DOCUMENT)
                .where(MEMBER_DOCUMENT.MEMBER_ID.eq(case.member))
                .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.eq(type))
                .and(MEMBER_DOCUMENT.STATUS.eq("CURRENT"))
                .fetchOne(MEMBER_DOCUMENT.ID),
        )

    protected fun documentStatus(id: UUID): String? =
        dsl
            .select(MEMBER_DOCUMENT.STATUS)
            .from(MEMBER_DOCUMENT)
            .where(MEMBER_DOCUMENT.ID.eq(id))
            .fetchOne(MEMBER_DOCUMENT.STATUS)

    protected fun revisionStatus(change: String): String? =
        dsl
            .select(MEMBER_REVISION.STATUS)
            .from(MEMBER_REVISION)
            .where(MEMBER_REVISION.ID.eq(UUID.fromString(change)))
            .fetchOne(MEMBER_REVISION.STATUS)

    protected fun denied(
        case: Case,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(case.tenant)
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
        )

    protected fun person(
        first: String,
        born: String = "31-01-1990",
    ) = mapOf(
        "first_name" to first,
        "last_name" to "Mollel",
        "date_of_birth" to born,
        "occupation" to "Farmer",
        "gender" to "FEMALE",
        "marital_status" to "SINGLE",
    )

    protected fun address(locality: String) =
        mapOf(
            "address_type" to "PHYSICAL",
            "line1" to "Plot 17",
            "locality" to locality,
            "country_code" to "KE",
        )

    protected fun kin(name: String) =
        mapOf(
            "relation_kind" to "NEXT_OF_KIN",
            "full_name" to name,
            "relationship" to "Sister",
        )

    protected fun nominee(
        name: String,
        share: String,
    ) = mapOf(
        "relation_kind" to "NOMINEE",
        "full_name" to name,
        "relationship" to "Brother",
        "contact" to "0712000999",
        "allocation_percent" to share,
        "date_of_birth" to "01-01-1980",
    )

    protected companion object {
        const val OLD_ID = "19900131AB"
        const val NEW_ID = "19950505XY"
        const val OLD_PHONE = "+255712000111"
        const val NEW_PHONE = "+255712000777"
    }
}

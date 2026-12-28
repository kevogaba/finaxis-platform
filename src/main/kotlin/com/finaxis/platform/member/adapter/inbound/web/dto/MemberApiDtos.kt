package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberDraft
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSummary
import com.finaxis.platform.member.application.query.MemberSearchCriteria
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.Gender
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MaritalStatus
import com.finaxis.platform.member.domain.MemberStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PastOrPresent
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val NOT_BLANK = "(?s).*\\S.*"
private const val ALPHA_2 = "^[A-Z]{2}$"
private const val LANGUAGE = "^[a-z]{2}$"
private const val NAME = 100
private const val LINE = 200
private const val POSTAL_CODE = 20
private const val IDENTIFIER_VALUE = 254
private const val ERASED_NOTE =
    "When the member's personal data was erased; the name reads [erased] from then on."

/** The states a stored reason explains; in any other it is a past one. */
private val REASONED_STATES =
    setOf(MemberStatus.DRAFT, MemberStatus.REJECTED, MemberStatus.WITHDRAWN)

/** A person's details as a client states them. */
data class MemberPersonRequest(
    @field:NotBlank
    @field:Size(max = NAME)
    val firstName: String?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val middleName: String?,
    @field:NotBlank
    @field:Size(max = NAME)
    val lastName: String?,
    @field:PastOrPresent
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-1990", type = "string")
    val dateOfBirth: LocalDate?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val placeOfBirth: String?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val occupation: String?,
    val gender: Gender?,
    val maritalStatus: MaritalStatus?,
    @field:Pattern(regexp = ALPHA_2)
    val nationality: String?,
) {
    /** The command form; validation has run. */
    fun toPerson() =
        MemberPerson(
            firstName = checkNotNull(firstName),
            middleName = middleName,
            lastName = checkNotNull(lastName),
            dateOfBirth = dateOfBirth,
            placeOfBirth = placeOfBirth,
            occupation = occupation,
            gender = gender,
            maritalStatus = maritalStatus,
            nationality = nationality,
        )
}

/** One address as a client states it. */
data class MemberAddressRequest(
    @field:NotNull
    val addressType: AddressType?,
    @field:NotBlank
    @field:Size(max = LINE)
    val line1: String?,
    @field:Size(max = LINE)
    @field:Pattern(regexp = NOT_BLANK)
    val line2: String?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val locality: String?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val region: String?,
    @field:Size(max = POSTAL_CODE)
    @field:Pattern(regexp = NOT_BLANK)
    val postalCode: String?,
    @field:NotNull
    @field:Pattern(regexp = ALPHA_2)
    val countryCode: String?,
) {
    /** The command form; validation has run. */
    fun toAddress() =
        MemberAddress(
            type = checkNotNull(addressType),
            line1 = checkNotNull(line1),
            line2 = line2,
            locality = locality,
            region = region,
            postalCode = postalCode,
            countryCode = checkNotNull(countryCode),
        )
}

/** Request payload for capturing a draft member. */
data class CaptureMemberRequest(
    @field:NotNull
    val memberType: MemberType?,
    @field:NotNull
    val homeBranchId: UUID?,
    @field:Pattern(regexp = LANGUAGE)
    @field:Schema(description = "ISO 639-1; `en` when omitted.")
    val preferredLanguage: String?,
    @field:Valid
    @field:Schema(description = "Stated for an INDIVIDUAL only.")
    val person: MemberPersonRequest?,
    @field:Size(max = 2)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val addresses: List<@Valid MemberAddressRequest>?,
    @field:Size(max = LINE)
    @field:Pattern(regexp = NOT_BLANK)
    @field:Schema(description = "The name of a JOINT, GROUP or CORPORATE member.")
    val name: String? = null,
) {
    /** The command form; validation has run. */
    fun toDraft() =
        MemberDraft(
            homeBranchId = checkNotNull(homeBranchId),
            preferredLanguage = preferredLanguage,
            person = person?.toPerson(),
            addresses = addresses.orEmpty().map { it.toAddress() },
            name = name,
        )
}

/** Request payload replacing a draft member; omitted optional values are cleared. */
data class AmendMemberRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    val homeBranchId: UUID?,
    @field:Pattern(regexp = LANGUAGE)
    @field:Schema(description = "ISO 639-1; `en` when omitted.")
    val preferredLanguage: String?,
    @field:Valid
    @field:Schema(description = "Stated for an INDIVIDUAL only.")
    val person: MemberPersonRequest?,
    @field:Size(max = 2)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val addresses: List<@Valid MemberAddressRequest>?,
    @field:Size(max = LINE)
    @field:Pattern(regexp = NOT_BLANK)
    @field:Schema(description = "The name of a JOINT, GROUP or CORPORATE member.")
    val name: String? = null,
) {
    /** The command form; validation has run. */
    fun toDraft() =
        MemberDraft(
            homeBranchId = checkNotNull(homeBranchId),
            preferredLanguage = preferredLanguage,
            person = person?.toPerson(),
            addresses = addresses.orEmpty().map { it.toAddress() },
            name = name,
        )
}

/**
 * The answer of a member mutation: no personal data, since the idempotency store keeps response
 * bodies (ADR 0062 P11).
 */
data class MemberMutationResponse(
    val id: UUID,
    val status: MemberStatus,
    val rowVersion: Long,
)

/** A member as the list shows them. */
data class MemberSummaryResponse(
    val id: UUID,
    val memberNumber: String?,
    val memberType: MemberType,
    val status: MemberStatus,
    val homeBranchId: UUID,
    val homeBranchCode: String,
    val homeBranchName: String,
    val displayName: String,
    val rowVersion: Long,
    val submittedAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
    @field:Schema(description = ERASED_NOTE)
    val erasedAt: OffsetDateTime?,
)

/** A whole identifier to search for. Personal data; the string form is redacted. */
data class MemberSearchIdentifierRequest(
    @field:NotNull
    val identifierType: IdentifierType?,
    @field:NotBlank
    @field:Size(max = IDENTIFIER_VALUE)
    val value: String?,
) {
    override fun toString(): String =
        "MemberSearchIdentifierRequest(type=$identifierType, [redacted])"
}

/** A register search: exactly one criterion, and the page. The string form is redacted. */
data class SearchMembersRequest(
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    @field:Schema(description = "A whole member number.")
    val memberNumber: String?,
    @field:Size(max = LINE)
    @field:Schema(description = "Part of a name: at least 3 characters after trimming.")
    val name: String?,
    @field:Valid
    val identifier: MemberSearchIdentifierRequest?,
    @field:Schema(description = "0 when omitted.", defaultValue = "0")
    val page: Int?,
    @field:Schema(description = "25 when omitted, at most 100.", defaultValue = "25")
    val size: Int?,
    @field:Schema(description = "Narrows the matches; not a criterion of its own.")
    val memberType: MemberType? = null,
) {
    /** The query form; validation has run. */
    fun toCriteria() =
        MemberSearchCriteria(
            memberNumber = memberNumber,
            name = name,
            identifier =
                identifier?.let {
                    MemberIdentifierInput(
                        checkNotNull(it.identifierType),
                        checkNotNull(it.value),
                        expiresOn = null,
                    )
                },
            memberType = memberType,
        )

    override fun toString(): String = "SearchMembersRequest([redacted])"
}

/** A person's details, including the date of birth. */
data class MemberPersonResponse(
    val firstName: String,
    val middleName: String?,
    val lastName: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-1990", type = "string")
    val dateOfBirth: LocalDate?,
    val placeOfBirth: String?,
    val occupation: String?,
    val gender: Gender?,
    val maritalStatus: MaritalStatus?,
    val nationality: String?,
)

/** One current address. */
data class MemberAddressResponse(
    val addressType: AddressType,
    val line1: String,
    val line2: String?,
    val locality: String?,
    val region: String?,
    val postalCode: String?,
    val countryCode: String,
)

/** One member in full. */
data class MemberResponse(
    val id: UUID,
    val memberNumber: String?,
    val memberType: MemberType,
    val status: MemberStatus,
    val homeBranchId: UUID,
    val homeBranchCode: String,
    val homeBranchName: String,
    val displayName: String,
    val preferredLanguage: String,
    val person: MemberPersonResponse?,
    val addresses: List<MemberAddressResponse>,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
    val rowVersion: Long,
    val createdBy: UUID?,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    @field:Schema(description = "Who last approved, rejected or returned it since submission.")
    val decidedBy: UUID?,
    @field:Schema(description = "Of a returned draft, a rejected or withdrawn application.")
    val statusReason: String?,
    @field:Schema(description = "The change waiting for a second person, if any.")
    val pendingChangeId: UUID?,
    @field:Schema(description = "The status change waiting for a second person, if any.")
    val pendingStatusRequestId: UUID?,
    @field:Schema(description = "The exit neither completed nor withdrawn, if any.")
    val openExitId: UUID?,
    @field:Schema(description = "The import that brought the member in; null for an applicant.")
    val importBatchId: UUID?,
    @field:Schema(description = ERASED_NOTE)
    val erasedAt: OffsetDateTime?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "The business date of admission.")
    val admittedOn: LocalDate?,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberResponse> {
    override fun personIds() = listOf(createdBy, submittedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** The mutation answer of this member. */
fun MemberRecord.toMutationResponse() = MemberMutationResponse(id, status, rowVersion)

/** The list row of this member, as a list or search read it. */
fun MemberSummary.toResponse() =
    MemberSummaryResponse(
        id,
        memberNumber,
        memberType,
        status,
        homeBranchId,
        checkNotNull(homeBranchCode),
        checkNotNull(homeBranchName),
        displayName,
        rowVersion,
        submittedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC),
        erasedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    )

/** The detail of this member. */
fun MemberRecord.toResponse() =
    MemberResponse(
        id = id,
        memberNumber = memberNumber,
        memberType = memberType,
        status = status,
        homeBranchId = homeBranchId,
        homeBranchCode = checkNotNull(homeBranchCode),
        homeBranchName = checkNotNull(homeBranchName),
        displayName = displayName,
        preferredLanguage = preferredLanguage,
        person = person?.toResponse(),
        addresses = addresses.map { it.address.toResponse() },
        createdAt = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC),
        updatedAt = OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC),
        rowVersion = rowVersion,
        createdBy = createdBy,
        submittedBy = submittedBy,
        submittedAt = submittedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decidedBy = decidedBy,
        statusReason = statusReason.takeIf { status in REASONED_STATES },
        pendingChangeId = pendingChangeId,
        pendingStatusRequestId = pendingStatusRequestId,
        openExitId = openExitId,
        importBatchId = importBatchId,
        erasedAt = erasedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        admittedOn = admittedOn,
    )

/** A person's details as served. */
internal fun MemberPerson.toResponse() =
    MemberPersonResponse(
        firstName,
        middleName,
        lastName,
        dateOfBirth,
        placeOfBirth,
        occupation,
        gender,
        maritalStatus,
        nationality,
    )

/** An address as served. */
internal fun MemberAddress.toResponse() =
    MemberAddressResponse(type, line1, line2, locality, region, postalCode, countryCode)

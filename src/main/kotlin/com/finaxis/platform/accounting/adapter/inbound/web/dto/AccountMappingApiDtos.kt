package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.util.Optional
import java.util.UUID

/** `chk_gl_account_mapping_set_code`: upper-case letters, digits, `.`, `_` or `-`. */
private const val MAPPING_SET_CODE_PATTERN = "^[A-Z0-9][A-Z0-9_.-]{0,63}$"

/** The most mappings a set may hold: one per account role. */
const val ACCOUNT_MAPPING_MAX_MAPPINGS = 18

/** `chk_gl_account_mapping_set_name`: at most 200 characters. */
const val ACCOUNT_MAPPING_SET_NAME_MAX_LENGTH = 200

/** `chk_gl_account_mapping_set_description`: at most 1000 characters. */
const val ACCOUNT_MAPPING_SET_DESCRIPTION_MAX_LENGTH = 1000

/** One role of a set and the account it resolves to. The role is a closed enumeration. */
data class AccountMappingRequest(
    @field:NotNull
    @field:Schema(example = "PRINCIPAL", description = "One of the 18 account roles.")
    val accountRole: AccountRole? = null,
    @field:NotNull
    val accountId: UUID? = null,
)

/**
 * Request payload that proposes a mapping set. [mappings] names each role at most once; the
 * service refuses a duplicate role, an account that cannot take its role and a code another live
 * set holds.
 */
data class CreateAccountMappingSetRequest(
    @field:NotBlank
    @field:Pattern(regexp = MAPPING_SET_CODE_PATTERN)
    @field:Schema(example = "KE-CASH-STANDARD")
    val code: String? = null,
    @field:NotBlank
    @field:Size(max = ACCOUNT_MAPPING_SET_NAME_MAX_LENGTH)
    val name: String? = null,
    @field:Size(max = ACCOUNT_MAPPING_SET_DESCRIPTION_MAX_LENGTH)
    val description: String? = null,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:NotNull
    @field:Size(min = 1, max = ACCOUNT_MAPPING_MAX_MAPPINGS)
    val mappings: List<@Valid AccountMappingRequest>? = null,
)

/**
 * Request payload for amending a `DRAFT` set. [rowVersion] is the row version the author read.
 * An absent field is left unchanged; `description` tells absent from an explicit JSON `null`,
 * which clears it ([Optional] is the carrier), and [mappings] replaces the whole set of mappings.
 * An explicit `null` for any other field is a 400, never a silent "keep".
 */
data class AmendAccountMappingSetRequest(
    @field:NotNull
    @field:PositiveOrZero
    @field:Schema(description = "The set's row_version as the author read it.")
    val rowVersion: Long? = null,
    @param:JsonSetter(nulls = Nulls.FAIL)
    @field:Size(min = 1, max = ACCOUNT_MAPPING_SET_NAME_MAX_LENGTH)
    val name: String? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        description = "Absent leaves the description alone; an explicit null clears it.",
    )
    val description: Optional<String>? = null,
    @param:JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    @field:Size(min = 1, max = ACCOUNT_MAPPING_MAX_MAPPINGS)
    val mappings: List<@Valid AccountMappingRequest>? = null,
) {
    /** True when the body names nothing to amend besides [rowVersion]. */
    fun isEmpty(): Boolean = name == null && description == null && mappings == null
}

/**
 * Request payload of a return, a cancellation or a retirement. The reason is optional on the
 * wire because the service owns which acts require one, records a missing one as a `DENIED`
 * audit row and bounds its length.
 */
data class AccountMappingReasonRequest(
    val reason: String? = null,
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

/** Public representation of one account-mapping set, without its mappings. */
data class AccountMappingSetResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val description: String?,
    val status: AccountMappingSetStatus,
    val statusReason: String?,
    val createdBy: UUID,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val retiredBy: UUID?,
    val retiredAt: OffsetDateTime?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Public representation of one role of a set and the account it resolves to. */
data class AccountMappingResponse(
    val accountRole: AccountRole,
    val accountId: UUID,
    val accountCode: String,
    @field:Schema(description = "The account's present name.")
    val accountName: String,
)

/** Projects a set onto its public representation. */
fun AccountMappingSet.toResponse(people: Map<UUID, ActorRef>? = null): AccountMappingSetResponse =
    AccountMappingSetResponse(
        id = id,
        code = code,
        name = name,
        description = description,
        status = status,
        statusReason = statusReason,
        createdBy = createdBy,
        submittedBy = submittedBy,
        submittedAt = submittedAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        retiredBy = retiredBy,
        retiredAt = retiredAt,
        rowVersion = rowVersion,
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun AccountMappingSet.personIds() = listOf(createdBy, submittedBy, decidedBy, retiredBy)

/** Projects a mapping onto its public representation. */
fun AccountMapping.toResponse(accounts: Map<UUID, GlAccountName>): AccountMappingResponse =
    AccountMappingResponse(
        accountRole = role,
        accountId = glAccountId,
        accountCode = accounts.getValue(glAccountId).code,
        accountName = accounts.getValue(glAccountId).name,
    )

/** Projects the request's mappings onto the domain's; a missing field fails the bean check. */
fun List<AccountMappingRequest>.toMappings(): List<AccountMapping> =
    map {
        AccountMapping(
            role = requireNotNull(it.accountRole),
            glAccountId = requireNotNull(it.accountId),
        )
    }

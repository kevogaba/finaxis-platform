package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonInclude
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.lifecycle.application.DecisionRemark
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapFailureCode
import com.finaxis.platform.lifecycle.application.InitialAdministratorDraft
import com.finaxis.platform.lifecycle.application.Reason
import com.finaxis.platform.lifecycle.application.query.AdministratorDraftView
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import java.util.UUID

/** The shape of a regulatory pack code, `MARKET-REGULATOR-LICENCE` (as `V59` checks it). */
private const val REGULATORY_PACK_CODE_PATTERN =
    "^[A-Z]{2}-[A-Z][A-Z0-9]{1,15}-[A-Z][A-Z0-9]{1,15}$"

/** The longest regulatory pack code: two market letters, two hyphens, two 16-character parts. */
private const val REGULATORY_PACK_CODE_MAX_LENGTH = 36

/** Request payload for drafting a new tenant organisation. */
data class CreateTenantDraftRequest(
    @field:NotBlank
    @field:Pattern(
        regexp = "^[a-z0-9-]{3,32}$",
        message = "Tenant code must be 3-32 lowercase alphanumeric characters or hyphens.",
    )
    @field:Schema(example = "acme-corp")
    val tenantCode: String,
    @field:NotBlank
    @field:Size(min = 2, max = 100)
    @field:Schema(example = "Acme Financial Services")
    val displayName: String,
    @field:Size(max = 100)
    @field:Schema(example = "Acme Financial Services Limited")
    val legalName: String? = null,
    @field:Size(max = 50)
    @field:Schema(example = "REG-123456")
    val registrationNumber: String? = null,
    @field:NotBlank
    @field:Pattern(regexp = "^[A-Z]{2}$", message = "Country code must be 2 uppercase ISO letters.")
    @field:Schema(example = "KE")
    val countryCode: String,
    @field:NotBlank
    @field:Pattern(
        regexp = "^[A-Z]{3}$",
        message = "Currency code must be 3 uppercase ISO letters.",
    )
    @field:Schema(example = "KES")
    val baseCurrencyCode: String,
    @field:NotBlank
    @field:Schema(example = "Africa/Nairobi")
    val timezone: String,
    @field:NotNull
    @field:Valid
    val admin: InitialAdminDto,
    @field:Schema(
        description =
            "Tenant settings to seed, validated against the same catalogue as " +
                "PUT /api/v1/tenant/settings/{key}: an unknown key or a value that fails its " +
                "type rule is rejected with 422. A base_currency entry must equal " +
                "base_currency_code, or the draft is rejected with 422; it is checked and not " +
                "stored, because base_currency_code carries it.",
        example = """{"default_timezone":"Africa/Nairobi"}""",
    )
    val initialSettings: Map<String, String> = emptyMap(),
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = "18-07-2026",
        type = "string",
        description =
            "The business date the tenant opens on. Optional: when absent it is derived from " +
                "the tenant's timezone when the tenant is approved.",
    )
    val businessDate: LocalDate? = null,
    @field:Pattern(
        regexp = REGULATORY_PACK_CODE_PATTERN,
        message = "Regulatory pack code must be MARKET-REGULATOR-LICENCE, e.g. KE-SASRA-NWDT.",
    )
    @field:Size(min = 1, max = REGULATORY_PACK_CODE_MAX_LENGTH)
    @field:Schema(
        example = "KE-SASRA-NWDT",
        nullable = true,
        description =
            "The regulatory pack the tenant binds to (ADR 0060 W2). Optional on create and " +
                "amend, required before submission. Its market must equal country_code and be " +
                "one of this deployment's markets.",
    )
    val regulatoryPackCode: String? = null,
)

/**
 * Request payload for amending an un-submitted tenant draft.
 *
 * Omitting a key means "unchanged" for `legal_name`, `registration_number` and `admin`. A Kotlin
 * caller that leaves one at its default `null` serialises it as an explicit JSON `null`, which
 * clears a legal identity field (and, for `admin`, leaves the administrator unchanged); build the
 * request map-by-map when a key must be truly absent.
 */
data class AmendTenantDraftRequest(
    @field:NotBlank
    @field:Pattern(regexp = "^[a-z0-9-]{3,32}$")
    @field:Schema(example = "acme-corp")
    val tenantCode: String,
    @field:NotBlank
    @field:Size(min = 2, max = 100)
    @field:Schema(example = "Acme Financial Services")
    val displayName: String,
    // The length limits (100 and 50) are checked in PlatformTenantController: Kotlin emits no JVM
    // type annotations without -Xemit-jvm-type-annotations, so a @Size on the Optional's value is
    // invisible to Bean Validation.
    @field:Schema(
        type = "string",
        nullable = true,
        maxLength = 100,
        description =
            "Absent leaves the legal name unchanged; an explicit null clears it; a string sets " +
                "it (at most 100 characters).",
        example = "Acme Financial Services Limited",
    )
    val legalName: Optional<String>? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        maxLength = 50,
        description =
            "Absent leaves the registration number unchanged; an explicit null clears it; a " +
                "string sets it (at most 50 characters).",
        example = "REG-123456",
    )
    val registrationNumber: Optional<String>? = null,
    @field:NotBlank
    @field:Pattern(regexp = "^[A-Z]{2}$", message = "Country code must be 2 uppercase ISO letters.")
    @field:Schema(example = "KE")
    val countryCode: String,
    @field:NotBlank
    @field:Pattern(
        regexp = "^[A-Z]{3}$",
        message = "Currency code must be 3 uppercase ISO letters.",
    )
    @field:Schema(example = "KES")
    val baseCurrencyCode: String,
    @field:NotBlank
    @field:Schema(example = "Africa/Nairobi")
    val timezone: String,
    @field:Valid
    @field:Schema(
        description =
            "Absent leaves the administrator draft unchanged. When sent it replaces the draft in " +
                "full, and send_application_invite must be stated.",
    )
    val admin: AmendInitialAdminDto? = null,
    val initialSettings: Map<String, String> = emptyMap(),
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = "18-07-2026",
        type = "string",
        description =
            "Sets the business date the tenant opens on. Absent leaves it as it is, and a " +
                "tenant with none gets one derived from its timezone at approval, so changing " +
                "the timezone needs no business date.",
    )
    val businessDate: LocalDate? = null,
    @field:Pattern(
        regexp = REGULATORY_PACK_CODE_PATTERN,
        message = "Regulatory pack code must be MARKET-REGULATOR-LICENCE, e.g. KE-SASRA-NWDT.",
    )
    @field:Size(min = 1, max = REGULATORY_PACK_CODE_MAX_LENGTH)
    @field:Schema(
        example = "KE-SASRA-NWDT",
        nullable = true,
        description =
            "The regulatory pack the draft names (ADR 0060 W2). Optional on create and " +
                "amend, required before submission. Its market must equal country_code and be " +
                "one of this deployment's markets. On amend, absent or null leaves it " +
                "unchanged; only the person who named it may change it.",
    )
    val regulatoryPackCode: String? = null,
)

/**
 * Administrator draft details on amend. The same fields as [InitialAdminDto], but
 * `send_application_invite` has no default: an amend that replaces the administrator must say
 * whether to send the invite, so an omitted key cannot reset a stored `true` to `false`.
 */
data class AmendInitialAdminDto(
    @field:NotBlank
    @field:Email
    @field:Schema(example = "admin@acme.test")
    val email: String,
    @field:NotBlank
    @field:Pattern(regexp = "^[a-zA-Z0-9._-]{3,50}$")
    @field:Schema(example = "admin")
    val username: String,
    @field:NotBlank
    @field:Size(min = 2, max = 100)
    @field:Schema(example = "Initial Administrator")
    val displayName: String,
    @field:NotBlank
    @field:Pattern(regexp = "^\\+[1-9]\\d{1,14}$", message = "Phone must be in E.164 format.")
    @field:Schema(example = "+254700000000")
    val phoneE164: String? = null,
    @field:NotNull
    @field:Schema(example = "true")
    val sendApplicationInvite: Boolean? = null,
) {
    /** Maps the validated administrator; `@NotNull` guarantees the invite flag is present. */
    internal fun toDomain(): InitialAdministratorDraft =
        InitialAdministratorDraft(
            email = email,
            username = username,
            displayName = displayName,
            phoneE164 = phoneE164,
            sendApplicationInvite = requireNotNull(sendApplicationInvite),
        )
}

/** Initial administrator draft details. */
data class InitialAdminDto(
    @field:NotBlank
    @field:Email
    @field:Schema(example = "admin@acme.test")
    val email: String,
    @field:NotBlank
    @field:Pattern(regexp = "^[a-zA-Z0-9._-]{3,50}$")
    @field:Schema(example = "admin")
    val username: String,
    @field:NotBlank
    @field:Size(min = 2, max = 100)
    @field:Schema(example = "Initial Administrator")
    val displayName: String,
    @field:NotBlank
    @field:Pattern(regexp = "^\\+[1-9]\\d{1,14}$", message = "Phone must be in E.164 format.")
    @field:Schema(example = "+254700000000")
    val phoneE164: String? = null,
    val sendApplicationInvite: Boolean = false,
) {
    internal fun toDomain(): InitialAdministratorDraft =
        InitialAdministratorDraft(
            email = email,
            username = username,
            displayName = displayName,
            phoneE164 = phoneE164,
            sendApplicationInvite = sendApplicationInvite,
        )
}

/** Request payload for rejecting a submitted tenant draft. */
data class RejectTenantRequest(
    @field:NotBlank
    @field:Size(min = Reason.MIN_LENGTH, max = Reason.MAX_LENGTH)
    @field:Schema(example = "Incomplete registration documents.")
    val reason: String,
)

/** Request payload for suspending an active tenant. */
data class SuspendTenantRequest(
    @field:NotBlank
    @field:Size(min = Reason.MIN_LENGTH, max = Reason.MAX_LENGTH)
    @field:Schema(example = "Regulatory compliance review.")
    val reason: String,
)

/** Request payload for returning a pending tenant to draft for changes. */
data class ReturnTenantRequest(
    @field:NotBlank
    @field:Size(min = Reason.MIN_LENGTH, max = Reason.MAX_LENGTH)
    @field:Schema(example = "Registration number has a typo.")
    val reason: String,
)

/** Optional decision remark for approving a submitted tenant. */
data class ApproveTenantRequest(
    @field:Size(max = DecisionRemark.MAX_LENGTH)
    @field:Schema(example = "KYC pack reviewed.")
    val reason: String? = null,
)

/** Request payload for reactivating a suspended tenant. */
data class ReactivateTenantRequest(
    @field:Size(max = DecisionRemark.MAX_LENGTH)
    @field:Schema(example = "Compliance review completed successfully.")
    val reason: String? = null,
)

/** Request payload for metadata-only deprovisioning of a tenant. */
data class DeprovisionTenantRequest(
    @field:NotBlank
    @field:Size(min = Reason.MIN_LENGTH, max = Reason.MAX_LENGTH)
    @field:Schema(example = "Offboarding requested by client.")
    val reason: String,
)

/** Result returned when a tenant draft is created. */
data class TenantDraftResultResponse(
    val organisationId: UUID,
    val status: String,
)

/** Response representing tenant details. */
data class TenantDetailResponse(
    val id: UUID,
    val tenantCode: String,
    val displayName: String,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description = "The tenant's legal name, or `null` when none is recorded. Always present.",
        example = "Acme Financial Services Limited",
    )
    val legalName: String? = null,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "The tenant's registration number, or `null` when none is recorded. Always present.",
        example = "REG-123456",
    )
    val registrationNumber: String? = null,
    val countryCode: String,
    val baseCurrencyCode: String,
    val timezone: String,
    val status: String,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "Why the tenant is in its current status, as recorded by its last transition: a " +
                "checker's reason for returning it to draft, or a decision remark. Always " +
                "present, and `null` when the last transition recorded none.",
        example = "Registration number has a typo.",
    )
    val statusReason: String? = null,
    val bootstrapStatus: String? = null,
    @field:Schema(
        nullable = true,
        description =
            "Why the last initial-administrator bootstrap attempt failed, as a code from a " +
                "closed set: never free text. The raw detail is in the application log and " +
                "the audit trail's exception class, not in any response. `null` when no " +
                "attempt failed.",
        example = "IDENTITY_PROVIDER_FAILED",
    )
    val bootstrapFailureCode: InitialAdministratorBootstrapFailureCode? = null,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        example = "KE-SASRA-NWDT",
        description =
            "The pack in force on the tenant's business date, else (a draft, which has no " +
                "business date) the pack its pending binding names, else `null` (ADR 0060 W2). " +
                "A pending change of a bound tenant is not shown. Always present.",
    )
    val regulatoryPackCode: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "The initial administrator as drafted, in full, so an amend form can be " +
                "pre-filled: the same fields `admin` takes. Personal data: shown only on the " +
                "platform route, only while the tenant is a `DRAFT`, and only to a caller " +
                "holding `tenant.update_draft`; `null` otherwise, and always for a tenant " +
                "caller.",
    )
    val admin: AdministratorDraftResponse? = null,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "Who requested the tenant. Shown to platform callers only; `null` for a " +
                "tenant caller.",
    )
    val requestedBy: ActorRefResponse?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "Who submitted the tenant for approval. Shown to platform callers only; " +
                "`null` for a tenant caller or when never submitted.",
    )
    val submittedBy: ActorRefResponse?,
)

/** The initial administrator a tenant draft holds, mirroring the `admin` request block. */
data class AdministratorDraftResponse(
    @field:Schema(example = "admin@acme.test")
    val email: String,
    @field:Schema(example = "admin")
    val username: String,
    @field:Schema(example = "Initial Administrator")
    val displayName: String,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(nullable = true, example = "+254700000000")
    val phoneE164: String?,
    @field:Schema(example = "true")
    val sendApplicationInvite: Boolean,
)

/** Maps the stored administrator draft to its response. */
internal fun AdministratorDraftView.toAdminResponse() =
    AdministratorDraftResponse(email, username, displayName, phoneE164, sendApplicationInvite)

/** Compact response representing a tenant in list queries. */
data class TenantSummaryResponse(
    val id: UUID,
    val tenantCode: String,
    val displayName: String,
    val countryCode: String,
    val status: String,
    val createdAt: Instant,
    val baseCurrencyCode: String,
    val timezone: String,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "The initial-administrator bootstrap status, or `null` when the tenant has no " +
                "bootstrap record.",
    )
    val bootstrapStatus: String?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "The tenant's ACTIVE branches. `null` when the caller does not hold branch.view " +
                "tenant-wide.",
    )
    val activeBranchCount: Int?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "The tenant's ACTIVE memberships. `null` when the caller does not hold user.view " +
                "tenant-wide.",
    )
    val activeUserCount: Int?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "Who requested the tenant. Shown to platform callers only; `null` for a " +
                "tenant caller.",
    )
    val requestedBy: ActorRefResponse?,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(
        nullable = true,
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "Who submitted the tenant for approval. Shown to platform callers only; " +
                "`null` for a tenant caller or when never submitted.",
    )
    val submittedBy: ActorRefResponse?,
)

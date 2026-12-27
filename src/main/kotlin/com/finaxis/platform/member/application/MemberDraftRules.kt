package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.util.UUID

/** What the register accepts of a draft, beyond the shape the request already has. */
@Component
class MemberDraftRules(
    private val branches: MemberBranchLookup,
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
    private val types: MemberTypeRules,
) {
    /**
     * Refuses a kind of member the by-laws do not admit. With no by-laws in force, or no business
     * date to read them at, an individual is still captured and any other kind is not.
     */
    fun requireAdmittedType(
        organisationId: UUID,
        type: MemberType,
    ) {
        val businessDate =
            businessDates.currentBusinessDate(organisationId)
                ?: if (type == MemberType.INDIVIDUAL) return else missingBusinessDate()
        try {
            types.requireAllowed(organisationId, type, businessDate)
        } catch (refusal: ConflictException) {
            if (type != MemberType.INDIVIDUAL ||
                refusal.code != SocietyPolicyErrors.VERSION_MISSING
            ) {
                throw refusal
            }
        }
    }

    /** Refuses unless [branchId] is an `ACTIVE` branch of the tenant. */
    fun requireActiveBranch(
        organisationId: UUID,
        branchId: UUID,
    ) {
        if (!isActiveBranch(organisationId, branchId)) {
            throw InvalidOperationException(
                code = MemberErrors.HOME_BRANCH_NOT_ACTIVE,
                safeDetail = "The home branch must be an active branch of the organisation.",
            )
        }
    }

    /** Whether [branchId] is an `ACTIVE` branch of the tenant. */
    fun isActiveBranch(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean = branches.isActive(organisationId, branchId) == true

    /** Whether the tenant's market offers [language] today; the default one always is. */
    fun offersLanguage(
        organisationId: UUID,
        language: String,
    ): Boolean {
        if (language == DEFAULT_LANGUAGE) return true
        val businessDate =
            businessDates.currentBusinessDate(organisationId) ?: missingBusinessDate()
        return language in policy.forTenant(organisationId, businessDate).supportedLanguages()
    }

    /**
     * The values to write for [draft], refusing what the register does not accept.
     * [heldLanguage] is the language an admitted member already holds: it is not checked again, so
     * a change of something else is not refused because a later pack dropped it.
     */
    fun detailsOf(
        organisationId: UUID,
        memberType: MemberType,
        draft: MemberDraft,
        heldLanguage: String? = null,
    ): MemberDetails {
        if (draft.addresses
                .map { it.type }
                .toSet()
                .size != draft.addresses.size
        ) {
            throw InvalidOperationException(
                code = MemberErrors.DUPLICATE_ADDRESS_TYPE,
                safeDetail = "A member holds at most one address of each type.",
            )
        }
        val displayName = displayNameOf(memberType, draft)
        if (displayName.codePointCount(0, displayName.length) > MAX_DISPLAY_NAME) {
            throw InvalidOperationException(
                code = MemberErrors.DISPLAY_NAME_TOO_LONG,
                safeDetail = "The name is longer than $MAX_DISPLAY_NAME characters.",
            )
        }
        return MemberDetails(
            homeBranchId = draft.homeBranchId,
            displayName = displayName,
            preferredLanguage =
                draft.preferredLanguage
                    ?.also {
                        if (it != heldLanguage) requireSupported(organisationId, it)
                    }
                    ?: DEFAULT_LANGUAGE,
            person = draft.person,
            addresses = draft.addresses,
        )
    }

    /** An individual states a person and no name; any other kind a name and no person. */
    private fun displayNameOf(
        memberType: MemberType,
        draft: MemberDraft,
    ): String {
        val person = draft.person
        return if (memberType == MemberType.INDIVIDUAL && person != null && draft.name == null) {
            listOfNotNull(person.firstName, person.middleName, person.lastName).joinToString(" ")
        } else {
            draft.name
                ?.takeIf { memberType != MemberType.INDIVIDUAL && person == null }
                ?.let(::requireText)
                ?: throw InvalidOperationException(
                    code = MemberErrors.DETAILS_NOT_FOR_TYPE,
                    safeDetail =
                        "An individual states a person; a joint, group or company member a name.",
                )
        }
    }

    private fun requireText(name: String): String =
        FreeText.trim(name).ifEmpty {
            throw InvalidOperationException(
                code = MemberErrors.TEXT_BLANK,
                safeDetail = "The name is blank.",
            )
        }

    private fun requireSupported(
        organisationId: UUID,
        language: String,
    ) {
        if (!offersLanguage(organisationId, language)) {
            throw InvalidOperationException(
                code = MemberErrors.LANGUAGE_NOT_SUPPORTED,
                safeDetail = "The preferred language is not supported in this market.",
            )
        }
    }

    private fun missingBusinessDate(): Nothing =
        throw ConflictException(
            code = MemberErrors.BUSINESS_DATE_MISSING,
            safeDetail = "The organisation has no business date.",
        )

    private companion object {
        const val DEFAULT_LANGUAGE = "en"
        const val MAX_DISPLAY_NAME = 200
    }
}

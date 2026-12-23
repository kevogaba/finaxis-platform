package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.util.UUID

/** What the register accepts of a draft, beyond the shape the request already has. */
@Component
class MemberDraftRules(
    private val branches: MemberBranchLookup,
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
) {
    /** Refuses unless [branchId] is an `ACTIVE` branch of the tenant. */
    fun requireActiveBranch(
        organisationId: UUID,
        branchId: UUID,
    ) {
        if (branches.isActive(organisationId, branchId) != true) {
            throw InvalidOperationException(
                code = MemberErrors.HOME_BRANCH_NOT_ACTIVE,
                safeDetail = "The home branch must be an active branch of the organisation.",
            )
        }
    }

    /** The values to write for [draft], refusing what the register does not accept. */
    fun detailsOf(
        organisationId: UUID,
        draft: MemberDraft,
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
        val person = draft.person
        val displayName =
            listOfNotNull(person.firstName, person.middleName, person.lastName).joinToString(" ")
        if (displayName.codePointCount(0, displayName.length) > MAX_DISPLAY_NAME) {
            throw InvalidOperationException(
                code = MemberErrors.DISPLAY_NAME_TOO_LONG,
                safeDetail = "The names together are longer than $MAX_DISPLAY_NAME characters.",
            )
        }
        return MemberDetails(
            homeBranchId = draft.homeBranchId,
            displayName = displayName,
            preferredLanguage =
                draft.preferredLanguage
                    ?.also { if (it != DEFAULT_LANGUAGE) requireSupported(organisationId, it) }
                    ?: DEFAULT_LANGUAGE,
            person = person,
            addresses = draft.addresses,
        )
    }

    private fun requireSupported(
        organisationId: UUID,
        language: String,
    ) {
        val businessDate =
            businessDates.currentBusinessDate(organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        if (language !in policy.forTenant(organisationId, businessDate).supportedLanguages()) {
            throw InvalidOperationException(
                code = MemberErrors.LANGUAGE_NOT_SUPPORTED,
                safeDetail = "The preferred language is not supported in this market.",
            )
        }
    }

    private companion object {
        const val DEFAULT_LANGUAGE = "en"
        const val MAX_DISPLAY_NAME = 200
    }
}

package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.datakeys.TenantBlindIndex
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.domain.IdentifierNormalisation
import com.finaxis.platform.member.domain.IdentifierRuleViolation
import com.finaxis.platform.member.domain.IdentifierShape
import com.finaxis.platform.member.domain.identifierRuleViolation
import org.springframework.stereotype.Component
import java.time.LocalDate

/** What the register accepts of a member's identifiers, and the form it keeps them in. */
@Component
class MemberIdentifierRules(
    private val blindIndex: TenantBlindIndex,
    private val countries: MemberCountryLookup,
) {
    /**
     * The normalised and indexed form of [inputs] for [member]. A refusal names the identifier
     * type and never the value.
     */
    fun prepare(
        member: MemberRecord,
        inputs: List<MemberIdentifierInput>,
    ): List<NewMemberIdentifier> {
        identifierRuleViolation(
            member.memberType,
            inputs.map { IdentifierShape(it.type, it.expiresOn) },
        )?.let { throw refusal(it) }
        val organisationId = member.organisationId
        return inputs.map { input ->
            val value =
                IdentifierNormalisation
                    .of(input.type, input.value) { countries.countryCode(organisationId) }
                    ?.takeIf { input.expiresOn == null || input.expiresOn in EXPIRY_DATES }
                    ?: throw InvalidOperationException(
                        code = MemberErrors.IDENTIFIER_INVALID,
                        safeDetail = "The ${input.type} identifier is not valid.",
                    )
            NewMemberIdentifier(
                type = input.type,
                value = value,
                blindIndex = blindIndex.mac(organisationId, input.type.blindIndexContext, value),
                expiresOn = input.expiresOn,
            )
        }
    }

    private fun refusal(violation: IdentifierRuleViolation) =
        when (violation) {
            IdentifierRuleViolation.DUPLICATE_TYPE -> {
                InvalidOperationException(
                    code = MemberErrors.IDENTIFIER_TYPE_REPEATED,
                    safeDetail = "A member holds at most one identifier of each type.",
                )
            }

            IdentifierRuleViolation.TYPE_NOT_ALLOWED -> {
                InvalidOperationException(
                    code = MemberErrors.IDENTIFIER_TYPE_NOT_ALLOWED,
                    safeDetail = "This kind of member does not hold that identifier type.",
                )
            }

            IdentifierRuleViolation.EXPIRY_NOT_ALLOWED -> {
                InvalidOperationException(
                    code = MemberErrors.IDENTIFIER_EXPIRY_NOT_ALLOWED,
                    safeDetail = "Only a national ID or a passport has an expiry date.",
                )
            }
        }

    private companion object {
        val EXPIRY_DATES = LocalDate.of(1, 1, 1)..LocalDate.of(9999, 12, 31)
    }
}

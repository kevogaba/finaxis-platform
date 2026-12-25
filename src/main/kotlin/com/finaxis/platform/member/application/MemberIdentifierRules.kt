package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.datakeys.TenantBlindIndex
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.IdentifierNormalisation
import com.finaxis.platform.member.domain.IdentifierRuleViolation
import com.finaxis.platform.member.domain.IdentifierShape
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.identifierRuleViolation
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** What the register accepts of a member's identifiers, and the form it keeps them in. */
@Component
class MemberIdentifierRules(
    private val blindIndex: TenantBlindIndex,
    private val countries: MemberCountryLookup,
) {
    /**
     * The normalised and indexed form of [inputs] for [member]. A refusal names the entry's
     * position and never the value.
     */
    fun prepare(
        member: MemberRecord,
        inputs: List<MemberIdentifierInput>,
    ): List<NewMemberIdentifier> {
        identifierRuleViolation(
            member.memberType,
            inputs.map { IdentifierShape(it.type, it.expiresOn) },
        )?.let { throw refusal(it, entry(offending(it, member.memberType, inputs))) }
        val organisationId = member.organisationId
        return inputs.mapIndexed { position, input ->
            val value =
                normalised(organisationId, input.type, input.value, entry(position))
                    .takeIf { input.expiresOn == null || input.expiresOn in EXPIRY_DATES }
                    ?: throw invalid(input.type, entry(position))
            NewMemberIdentifier(
                type = input.type,
                value = value,
                blindIndex = blindIndex.mac(organisationId, input.type.blindIndexContext, value),
                expiresOn = input.expiresOn,
            )
        }
    }

    /**
     * The blind index under which [raw], normalised as [prepare] does, would be stored, or `null`
     * when the tenant has no index key yet. It writes nothing.
     */
    fun searchIndex(
        organisationId: UUID,
        type: IdentifierType,
        raw: String,
    ): ByteArray? =
        blindIndex.macIfKeyed(
            organisationId,
            type.blindIndexContext,
            normalised(organisationId, type, raw),
        )

    private fun normalised(
        organisationId: UUID,
        type: IdentifierType,
        raw: String,
        field: String? = null,
    ): String =
        IdentifierNormalisation.of(type, raw) { countries.countryCode(organisationId) }
            ?: throw invalid(type, field)

    private fun invalid(
        type: IdentifierType,
        field: String?,
    ) = InvalidOperationException(
        code = MemberErrors.IDENTIFIER_INVALID,
        safeDetail = "The $type identifier is not valid.",
        field = field,
    )

    private fun entry(position: Int) = "identifiers[$position]"

    /** The position of the first of [inputs] that breaks [violation]. */
    private fun offending(
        violation: IdentifierRuleViolation,
        memberType: MemberType,
        inputs: List<MemberIdentifierInput>,
    ): Int {
        val seen = mutableSetOf<IdentifierType>()
        return inputs.indexOfFirst {
            when (violation) {
                IdentifierRuleViolation.DUPLICATE_TYPE -> {
                    !seen.add(it.type)
                }

                IdentifierRuleViolation.TYPE_NOT_ALLOWED -> {
                    !it.type.allowedFor(memberType)
                }

                IdentifierRuleViolation.EXPIRY_NOT_ALLOWED -> {
                    it.expiresOn != null && !it.type.mayExpire
                }
            }
        }
    }

    private fun refusal(
        violation: IdentifierRuleViolation,
        field: String,
    ) = when (violation) {
        IdentifierRuleViolation.DUPLICATE_TYPE -> {
            InvalidOperationException(
                code = MemberErrors.IDENTIFIER_TYPE_REPEATED,
                safeDetail = "A member holds at most one identifier of each type.",
                field = field,
            )
        }

        IdentifierRuleViolation.TYPE_NOT_ALLOWED -> {
            InvalidOperationException(
                code = MemberErrors.IDENTIFIER_TYPE_NOT_ALLOWED,
                safeDetail = "This kind of member does not hold that identifier type.",
                field = field,
            )
        }

        IdentifierRuleViolation.EXPIRY_NOT_ALLOWED -> {
            InvalidOperationException(
                code = MemberErrors.IDENTIFIER_EXPIRY_NOT_ALLOWED,
                safeDetail = "Only a national ID or a passport has an expiry date.",
                field = field,
            )
        }
    }

    private companion object {
        val EXPIRY_DATES = LocalDate.of(1, 1, 1)..LocalDate.of(9999, 12, 31)
    }
}

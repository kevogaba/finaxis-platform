package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.IdentifierPlan
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberRelatedPartyCompleteness
import com.finaxis.platform.member.application.MemberSignatoryCompleteness
import com.finaxis.platform.member.application.missingEntityIdentifiers
import com.finaxis.platform.member.application.refusal
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.HeldDocument
import com.finaxis.platform.member.domain.HeldIdentifier
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.PersonFacts
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.RequirementSection
import com.finaxis.platform.member.domain.expiredDocumentProblems
import com.finaxis.platform.member.domain.expiredIdentifierProblems
import com.finaxis.platform.member.domain.identityProblems
import com.finaxis.platform.member.domain.personalProblems
import com.finaxis.platform.member.domain.taxProblems
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** What completeness rules read of a change's signatories: those it adds. */
private fun ChangePlans.addedSignatories(): Set<UUID> =
    signatories
        ?.added
        ?.map { it.signatoryMemberId }
        ?.toSet()
        .orEmpty()

/**
 * The evidence a change must carry, and the rules a submitted application is held to, applied to
 * what the member holds once the change is written, for the sections it touches only (ADR 0062
 * P12, decision 37).
 */
@Component
class MemberChangeChecks(
    private val identifiers: MemberIdentifierStore,
    private val relatedParties: MemberRelatedPartyCompleteness,
    private val signatories: MemberSignatoryCompleteness,
    private val policy: RegulatoryPolicy,
) {
    /**
     * The [files] proposed with the change must be in date and include what each change needs: a
     * scan of a new identity document, a registration certificate, a signed mandate, or the
     * member's signed request for a change of nominee, beneficiary or phone.
     */
    fun requireEvidence(
        plans: ChangePlans,
        files: List<MemberDocument>,
        businessDate: LocalDate,
    ) {
        refuseFirst(evidenceProblems(plans.toProve(), files, businessDate))
    }

    /** Refuses the first rule the written [member] breaks in a section of [payload]. */
    fun requireComplete(
        member: MemberRecord,
        payload: MemberChangePayload,
        plans: ChangePlans,
        businessDate: LocalDate,
    ) {
        requirePersonal(member, payload, businessDate)
        plans.identifiers?.let { requireIdentifiers(member, it, businessDate) }
        if (payload.relatedParties != null) refuseFirst(relatedParties.problems(member))
        if (payload.signatories != null) {
            signatories.requireForChange(member, plans.addedSignatories())
        }
    }

    private fun requirePersonal(
        member: MemberRecord,
        payload: MemberChangePayload,
        businessDate: LocalDate,
    ) {
        if (member.memberType != MemberType.INDIVIDUAL) return
        val addresses = member.addresses.map { it.address }
        refuseFirst(personalSectionProblems(payload, member.person, addresses, businessDate))
    }

    /**
     * The pack's identity, tax and entity numbers must still be held; an expiry date is judged
     * only on the numbers this change writes, so an old one does not block a new phone.
     */
    private fun requireIdentifiers(
        member: MemberRecord,
        plan: IdentifierPlan,
        businessDate: LocalDate,
    ) {
        refuseFirst(
            expiredIdentifierProblems(
                plan.added.map { HeldIdentifier(it.type, it.expiresOn) },
                businessDate,
            ),
        )
        val held =
            identifiers.currentIndexes(member.organisationId, member.id).map {
                HeldIdentifier(it.type, it.expiresOn)
            }
        refuseFirst(
            requiredNumberProblems(member.memberType, held) {
                policy.forTenant(member.organisationId, businessDate)
            },
        )
    }

    private fun refuseFirst(problems: List<ApplicationProblem>) {
        problems.firstOrNull()?.let { throw it.refusal() }
    }

    /** Refuses an approval of a change that declared files and carries none. */
    fun requireSomething(
        payload: MemberChangePayload,
        files: List<MemberDocument>,
    ) {
        if (payload == MemberChangePayload() && files.isEmpty()) {
            throw InvalidOperationException(
                code = MemberErrors.CHANGE_EMPTY,
                safeDetail = "The change holds nothing to apply.",
            )
        }
    }
}

/** What a change writes or removes that a file must prove. */
internal data class ChangeToProve(
    /** The types of the numbers it adds. */
    val numbers: Set<IdentifierType>,
    /** Whether it states signatories or a mandate rule. */
    val mandate: Boolean,
    /** Whether it touches a phone number, a nominee or a beneficiary. */
    val memberAsks: Boolean,
)

private val PAYEES = setOf(RelationKind.NOMINEE, RelationKind.BENEFICIARY)

private fun ChangePlans.toProve(): ChangeToProve {
    val phone =
        identifiers?.let { plan ->
            plan.added.any { it.type == IdentifierType.PHONE } ||
                plan.ended.any { it.type == IdentifierType.PHONE }
        }
    val payee =
        relatedParties?.let { plan ->
            (plan.added + plan.ended.map { it.party }).any { it.kind in PAYEES }
        }
    return ChangeToProve(
        numbers =
            identifiers
                ?.added
                ?.map { it.type }
                .orEmpty()
                .toSet(),
        mandate = signatories != null,
        memberAsks = phone == true || payee == true,
    )
}

/** What the stated values must prove, read from the values alone. */
internal fun MemberChangePayload.toProve(): ChangeToProve {
    val phone =
        identifiers?.let { change ->
            fun List<IdentifierValues>.phones() = filter { it.type == IdentifierType.PHONE }
            change.before.phones() != change.after.phones()
        }
    val payee =
        relatedParties?.let { change ->
            fun List<RelatedParty>.payees() =
                filter { it.kind in PAYEES }.groupingBy { it }.eachCount()
            change.before.payees() != change.after.payees()
        }
    return ChangeToProve(
        numbers = addedIdentifiers().map { it.type }.toSet(),
        mandate = signatories != null,
        memberAsks = phone == true || payee == true,
    )
}

/** The numbers this payload adds: those the member did not hold with the same expiry date. */
internal fun MemberChangePayload.addedIdentifiers(): List<IdentifierValues> =
    identifiers?.let { it.after - it.before.toSet() }.orEmpty()

/** The [files] that are out of date, then the kinds [toProve] needs that are not among them. */
internal fun evidenceProblems(
    toProve: ChangeToProve,
    files: List<MemberDocument>,
    businessDate: LocalDate,
): List<ApplicationProblem> {
    val numbers = toProve.numbers
    val needed =
        listOfNotNull(
            MemberDocumentType.ID_SCAN.takeIf {
                IdentifierType.NATIONAL_ID in numbers || IdentifierType.PASSPORT in numbers
            },
            MemberDocumentType.REGISTRATION_CERTIFICATE.takeIf {
                IdentifierType.REGISTRATION_NUMBER in numbers
            },
            MemberDocumentType.MANDATE.takeIf { toProve.mandate },
            MemberDocumentType.SIGNED_FORM.takeIf { toProve.memberAsks },
        )
    val held = files.map { it.type }.toSet()
    return expiredDocumentProblems(
        files.map { HeldDocument(it.type, it.expiresOn, false) },
        businessDate,
    ) +
        needed.filterNot { it in held }.map {
            ApplicationProblem(ApplicationRequirement.DOCUMENT, it.name)
        }
}

/** The personal rules an individual's [person] and [addresses] break in the sections stated. */
internal fun personalSectionProblems(
    payload: MemberChangePayload,
    person: MemberPerson?,
    addresses: List<MemberAddress>,
    businessDate: LocalDate,
): List<ApplicationProblem> {
    val touched =
        setOfNotNull(
            RequirementSection.PERSONAL_DETAILS.takeIf { payload.identity != null },
            RequirementSection.ADDRESS.takeIf { payload.addresses != null },
        )
    if (touched.isEmpty()) return emptyList()
    val facts =
        PersonFacts(
            dateOfBirth = person?.dateOfBirth,
            hasPhysicalAddress = addresses.any { it.type == AddressType.PHYSICAL },
            hasGender = person?.gender != null,
            hasMaritalStatus = person?.maritalStatus != null,
            hasOccupation = !person?.occupation.isNullOrBlank(),
        )
    return personalProblems(facts, businessDate).filter { it.requirement.section in touched }
}

/**
 * The numbers the [pack] requires of a member of [memberType] that [held] lacks. A joint member
 * needs none, and the pack is not read for one.
 */
internal fun requiredNumberProblems(
    memberType: MemberType,
    held: List<HeldIdentifier>,
    pack: () -> PolicySnapshot,
): List<ApplicationProblem> {
    if (memberType != MemberType.INDIVIDUAL) {
        return missingEntityIdentifiers(memberType, { held.map { it.type }.toSet() }) {
            pack().identity.entityRequiredIdentifiers()
        }
    }
    val identity = pack().identity
    val accepted =
        identity
            .memberIdentityDocument()
            .map { IdentifierType.valueOf(it.name) }
            .toSet()
    return identityProblems(held, accepted) +
        taxProblems(held, identity.memberTaxIdentifierRequired())
}

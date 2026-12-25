package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.IdentifierPlan
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberRelatedPartyCompleteness
import com.finaxis.platform.member.application.MemberSignatoryCompleteness
import com.finaxis.platform.member.application.RelatedPartyPlan
import com.finaxis.platform.member.application.refusal
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.HeldDocument
import com.finaxis.platform.member.domain.HeldIdentifier
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.PersonFacts
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.RequirementSection
import com.finaxis.platform.member.domain.expiredDocumentProblems
import com.finaxis.platform.member.domain.expiredIdentifierProblems
import com.finaxis.platform.member.domain.identityProblems
import com.finaxis.platform.member.domain.personalProblems
import com.finaxis.platform.member.domain.taxProblems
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
        refuseFirst(
            expiredDocumentProblems(
                files.map { HeldDocument(it.type, it.expiresOn, false) },
                businessDate,
            ),
        )
        val written =
            plans.identifiers
                ?.added
                ?.map { it.type }
                .orEmpty()
                .toSet()
        val needed =
            listOfNotNull(
                MemberDocumentType.ID_SCAN.takeIf {
                    IdentifierType.NATIONAL_ID in written || IdentifierType.PASSPORT in written
                },
                MemberDocumentType.REGISTRATION_CERTIFICATE.takeIf {
                    IdentifierType.REGISTRATION_NUMBER in written
                },
                MemberDocumentType.MANDATE.takeIf { plans.signatories != null },
                MemberDocumentType.SIGNED_FORM.takeIf {
                    changesPhone(plans.identifiers) || changesPayee(plans.relatedParties)
                },
            )
        val held = files.map { it.type }.toSet()
        refuseFirst(
            needed.filterNot { it in held }.map {
                ApplicationProblem(ApplicationRequirement.DOCUMENT, it.name)
            },
        )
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
        val touched =
            setOfNotNull(
                RequirementSection.PERSONAL_DETAILS.takeIf { payload.identity != null },
                RequirementSection.ADDRESS.takeIf { payload.addresses != null },
            )
        if (touched.isEmpty()) return
        val facts =
            PersonFacts(
                dateOfBirth = member.person?.dateOfBirth,
                hasPhysicalAddress =
                    member.addresses.any { it.address.type == AddressType.PHYSICAL },
                hasGender = member.person?.gender != null,
                hasMaritalStatus = member.person?.maritalStatus != null,
                hasOccupation = !member.person?.occupation.isNullOrBlank(),
            )
        refuseFirst(
            personalProblems(facts, businessDate).filter { it.requirement.section in touched },
        )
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
        val pack = { policy.forTenant(member.organisationId, businessDate).identity }
        if (member.memberType != MemberType.INDIVIDUAL) {
            refuseFirst(
                signatories.entityIdentifierProblems(member) {
                    pack().entityRequiredIdentifiers()
                },
            )
            return
        }
        val held =
            identifiers.currentIndexes(member.organisationId, member.id).map {
                HeldIdentifier(it.type, it.expiresOn)
            }
        val identity = pack()
        val accepted =
            identity
                .memberIdentityDocument()
                .map { IdentifierType.valueOf(it.name) }
                .toSet()
        refuseFirst(
            identityProblems(held, accepted) +
                taxProblems(held, identity.memberTaxIdentifierRequired()),
        )
    }

    private fun changesPhone(plan: IdentifierPlan?): Boolean =
        plan != null &&
            (
                plan.added.any { it.type == IdentifierType.PHONE } ||
                    plan.ended.any { it.type == IdentifierType.PHONE }
            )

    private fun changesPayee(plan: RelatedPartyPlan?): Boolean =
        plan != null &&
            (plan.added + plan.ended.map { it.party }).any {
                it.kind == RelationKind.NOMINEE || it.kind == RelationKind.BENEFICIARY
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

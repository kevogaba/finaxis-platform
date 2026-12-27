package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberConsents
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.HeldDocument
import com.finaxis.platform.member.domain.HeldIdentifier
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.PersonFacts
import com.finaxis.platform.member.domain.evidencesIdentity
import com.finaxis.platform.member.domain.expiredDocumentProblems
import com.finaxis.platform.member.domain.expiredIdentifierProblems
import com.finaxis.platform.member.domain.identityProblems
import com.finaxis.platform.member.domain.missingDocumentProblems
import com.finaxis.platform.member.domain.paymentProblems
import com.finaxis.platform.member.domain.personalProblems
import com.finaxis.platform.member.domain.requiredDocuments
import com.finaxis.platform.member.domain.taxProblems
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import org.springframework.stereotype.Component
import java.time.LocalDate

/** One check of an application: what it finds unmet. It may refuse when a source is unreadable. */
typealias ApplicationCheck = () -> List<ApplicationProblem>

/**
 * What an application is judged against. [pack] and [bylaws] are read once, so every check and the
 * record of the act speak of the same versions; each is null when it cannot be read.
 */
data class ApplicationContext(
    val member: MemberRecord,
    val businessDate: LocalDate,
    val pack: PolicySnapshot?,
    val bylaws: SocietyPolicySnapshot?,
    /** Whether the signatories are held until the transaction ends. */
    val lockSignatories: Boolean,
)

/** The records of a member that the checks read. */
@Component
class MemberHoldings(
    val identifiers: MemberIdentifierStore,
    val documents: MemberDocumentStore,
    val consents: MemberConsents,
)

/**
 * Everything an application must meet to be submitted, as checks in submission order (ADR 0062
 * W2). Submission runs them until the first one finds something; the readiness read runs them all.
 * A check that needs a pack or by-law value is left out when [ApplicationContext] holds none. The
 * one submission refusal no check predicts is an identity number another member holds.
 */
@Component
class MemberApplicationRequirements(
    private val branches: MemberBranchLookup,
    private val signatories: MemberSignatoryCompleteness,
    private val relatedParties: MemberRelatedPartyCompleteness,
    private val held: MemberHoldings,
    private val fees: MemberEntranceFee,
) {
    /** The checks of [context], in the order submission refuses in. */
    fun checks(context: ApplicationContext): List<ApplicationCheck> =
        membershipChecks(context) +
            personChecks(context) +
            identifierChecks(context) +
            documentChecks(context) +
            listOf(
                { relatedParties.problems(context.member) },
                { consentProblems(context.member) },
            )

    /**
     * What a KYC review asks of an admitted [member] on [businessDate] under [pack] (#546): the
     * identifiers and documents submission asks, and nothing else of the application. The
     * permission to join is left out: it was a condition of admission.
     */
    fun refreshChecks(
        member: MemberRecord,
        businessDate: LocalDate,
        pack: PolicySnapshot,
    ): List<ApplicationCheck> {
        val context =
            ApplicationContext(member, businessDate, pack, bylaws = null, lockSignatories = false)
        return entityChecks(context) + identifierChecks(context) +
            documentChecks(context, refreshing = true)
    }

    private fun membershipChecks(context: ApplicationContext): List<ApplicationCheck> {
        val member = context.member
        return listOfNotNull(
            { branchProblems(member) },
            context.bylaws?.let { bylaws -> { signatories.typeProblems(member, bylaws) } },
            { signatories.signatoryProblems(member, context.lockSignatories) },
        ) + entityChecks(context)
    }

    private fun entityChecks(context: ApplicationContext): List<ApplicationCheck> =
        listOfNotNull(
            context.pack?.let { pack ->
                {
                    signatories.entityIdentifierProblems(context.member) {
                        pack.identity.entityRequiredIdentifiers()
                    }
                }
            },
        )

    private fun personChecks(context: ApplicationContext): List<ApplicationCheck> {
        val member = context.member
        if (member.memberType != MemberType.INDIVIDUAL) return emptyList()
        return listOf({ personalProblems(personFacts(member), context.businessDate) })
    }

    private fun identifierChecks(context: ApplicationContext): List<ApplicationCheck> {
        val member = context.member
        val heldIdentifiers: () -> List<HeldIdentifier> = {
            held.identifiers.currentIndexes(member.organisationId, member.id).map {
                HeldIdentifier(it.type, it.expiresOn)
            }
        }
        val individual = member.memberType == MemberType.INDIVIDUAL
        val pack = context.pack.takeIf { individual }
        return listOfNotNull(
            pack?.let {
                {
                    identityProblems(
                        heldIdentifiers(),
                        it.identity
                            .memberIdentityDocument()
                            .map { type -> IdentifierType.valueOf(type.name) }
                            .toSet(),
                    )
                }
            },
            pack?.let {
                {
                    taxProblems(
                        heldIdentifiers(),
                        it.identity.memberTaxIdentifierRequired(),
                    )
                }
            },
            { expiredIdentifierProblems(heldIdentifiers(), context.businessDate) },
        )
    }

    private fun documentChecks(
        context: ApplicationContext,
        refreshing: Boolean = false,
    ): List<ApplicationCheck> {
        val member = context.member
        val heldDocuments: () -> List<HeldDocument> = {
            held.documents.current(member.organisationId, member.id).map {
                HeldDocument(it.type, it.expiresOn, it.paymentReference != null)
            }
        }
        val required = requiredDocumentsCheck(context, refreshing, heldDocuments)
        return listOfNotNull(
            required,
            {
                // Only an expired identity document stops a review, as in standing: a receipt,
                // photo or signature proves nothing about who the member is.
                val expirable = heldDocuments().filter { !refreshing || it.type.evidencesIdentity }
                expiredDocumentProblems(expirable, context.businessDate)
            },
            context.bylaws?.let { bylaws ->
                {
                    val due = bylaws.entranceFee.amount.signum() > 0
                    // A fee paid through receipts is proven by the money held at admission.
                    val proofDue = due && !fees.paidThroughReceipts(member.organisationId)
                    paymentProblems(heldDocuments(), proofDue)
                }
            },
        )
    }

    private fun requiredDocumentsCheck(
        context: ApplicationContext,
        refreshing: Boolean,
        heldDocuments: () -> List<HeldDocument>,
    ): ApplicationCheck? {
        val type = context.member.memberType
        val pack = context.pack
        if (pack == null && type != MemberType.JOINT) return null
        return {
            val required =
                requiredDocuments(
                    type,
                    individual = {
                        checkNotNull(pack)
                            .identity
                            .individualRequiredDocuments()
                            .map { MemberDocumentType.valueOf(it.name) }
                            .toSet()
                    },
                    entity = {
                        checkNotNull(pack)
                            .identity
                            .entityRequiredDocuments()
                            .map { MemberDocumentType.valueOf(it.name) }
                            .toSet()
                    },
                )
            val admissionOnly =
                if (refreshing) setOf(MemberDocumentType.ADMISSION_PERMISSION) else emptySet()
            missingDocumentProblems(heldDocuments(), required - admissionOnly)
        }
    }

    private fun branchProblems(member: MemberRecord): List<ApplicationProblem> =
        if (branches.isActive(member.organisationId, member.homeBranchId) == true) {
            emptyList()
        } else {
            listOf(ApplicationProblem(ApplicationRequirement.HOME_BRANCH_ACTIVE))
        }

    private fun personFacts(member: MemberRecord) =
        PersonFacts(
            dateOfBirth = member.person?.dateOfBirth,
            hasPhysicalAddress = member.addresses.any { it.address.type == AddressType.PHYSICAL },
            hasGender = member.person?.gender != null,
            hasMaritalStatus = member.person?.maritalStatus != null,
            hasOccupation = !member.person?.occupation.isNullOrBlank(),
        )

    private fun consentProblems(member: MemberRecord): List<ApplicationProblem> =
        if (held.consents.allows(
                member.organisationId,
                member.id,
                ConsentPurpose.PROCESSING,
                null,
            )
        ) {
            emptyList()
        } else {
            listOf(ApplicationProblem(ApplicationRequirement.PROCESSING_CONSENT))
        }
}

/**
 * The refusal submission answers an unmet requirement with; it names the type the requirement is
 * about, as the violation's field, and no value.
 */
fun ApplicationProblem.refusal(): InvalidOperationException =
    InvalidOperationException(
        code = requirement.code,
        safeDetail =
            item?.let { "${requirement.detail} Missing or expired: $it." } ?: requirement.detail,
        field = item,
    )

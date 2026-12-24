package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import java.time.LocalDate

/** Where on an application an unmet requirement is put right. */
enum class RequirementSection {
    BRANCH,
    BY_LAWS,
    SIGNATORIES,
    PERSONAL_DETAILS,
    ADDRESS,
    IDENTIFIERS,
    DOCUMENTS,
    RELATED_PARTIES,
    CONSENT,
}

/**
 * Every requirement an application can fail, with the stable refusal code submission answers
 * with and a detail that names no value of the member (ADR 0062 W2). Submission refuses with the
 * first one unmet and the readiness read lists them all, so the two never disagree.
 */
enum class ApplicationRequirement(
    val code: String,
    val section: RequirementSection,
    val detail: String,
) {
    HOME_BRANCH_ACTIVE(
        "member.home_branch_not_active",
        RequirementSection.BRANCH,
        "The home branch must be an active branch of the organisation.",
    ),
    MEMBER_TYPE_ALLOWED(
        "member.member_type_not_allowed",
        RequirementSection.BY_LAWS,
        "The by-laws do not admit this kind of member.",
    ),
    MANDATE_RULE(
        "member.mandate_rule_missing",
        RequirementSection.SIGNATORIES,
        "No mandate rule is set.",
    ),
    SIGNATORIES_ACTIVE(
        "member.signatory_not_active",
        RequirementSection.SIGNATORIES,
        "Each signatory must be an active member.",
    ),
    SIGNATORIES_SUFFICIENT(
        "member.signatories_insufficient",
        RequirementSection.SIGNATORIES,
        "There are too few signatories for the mandate rule.",
    ),
    ENTITY_IDENTIFIERS(
        "member.entity_identifiers_missing",
        RequirementSection.IDENTIFIERS,
        "A group or company needs its registration and tax numbers.",
    ),
    DATE_OF_BIRTH(
        "member.date_of_birth_required",
        RequirementSection.PERSONAL_DETAILS,
        "A date of birth is required.",
    ),
    ADULT(
        "member.under_age",
        RequirementSection.PERSONAL_DETAILS,
        "The applicant must be 18 or older on the business date.",
    ),
    GENDER(
        "member.gender_required",
        RequirementSection.PERSONAL_DETAILS,
        "Gender is required.",
    ),
    MARITAL_STATUS(
        "member.marital_status_required",
        RequirementSection.PERSONAL_DETAILS,
        "Marital status is required.",
    ),
    OCCUPATION(
        "member.occupation_required",
        RequirementSection.PERSONAL_DETAILS,
        "Occupation is required.",
    ),
    PHYSICAL_ADDRESS(
        "member.address_required",
        RequirementSection.ADDRESS,
        "A physical address is required.",
    ),
    IDENTITY_IDENTIFIER(
        "member.identity_identifier_required",
        RequirementSection.IDENTIFIERS,
        "An identity number of an accepted type is required.",
    ),
    TAX_IDENTIFIER(
        "member.tax_identifier_required",
        RequirementSection.IDENTIFIERS,
        "A tax identification number is required.",
    ),
    IDENTIFIER_IN_DATE(
        "member.identifier_expired",
        RequirementSection.IDENTIFIERS,
        "An identifier has expired.",
    ),
    DOCUMENT(
        "member.document_required",
        RequirementSection.DOCUMENTS,
        "A required document is missing.",
    ),
    DOCUMENT_IN_DATE(
        "member.document_expired",
        RequirementSection.DOCUMENTS,
        "A document has expired.",
    ),
    PAYMENT_PROOF(
        "member.payment_proof_required",
        RequirementSection.DOCUMENTS,
        "Proof of payment of the entrance fee is required.",
    ),
    PAYMENT_REFERENCE(
        "member.payment_reference_required",
        RequirementSection.DOCUMENTS,
        "The proof of payment needs its payment reference.",
    ),
    NEXT_OF_KIN(
        "member.next_of_kin_required",
        RequirementSection.RELATED_PARTIES,
        "A next of kin is required.",
    ),
    ALLOCATION_COMPLETE(
        "member.allocation_incomplete",
        RequirementSection.RELATED_PARTIES,
        "The nominees' shares must total exactly 100.00.",
    ),
    PROCESSING_CONSENT(
        "member.consent_required",
        RequirementSection.CONSENT,
        "Consent to process the applicant's data is required.",
    ),
}

/**
 * One unmet [requirement]. [item] names what is missing (a document or identifier type), never a
 * value.
 */
data class ApplicationProblem(
    val requirement: ApplicationRequirement,
    val item: String? = null,
)

/** The personal facts the rules read; presence only, but for the date of birth. */
data class PersonFacts(
    val dateOfBirth: LocalDate?,
    val hasPhysicalAddress: Boolean,
    val hasGender: Boolean,
    val hasMaritalStatus: Boolean,
    val hasOccupation: Boolean,
) {
    override fun toString(): String = "PersonFacts([redacted])"
}

/** An identifier the member holds, without its value. */
data class HeldIdentifier(
    val type: IdentifierType,
    val expiresOn: LocalDate?,
)

/** A current document the member holds. */
data class HeldDocument(
    val type: MemberDocumentType,
    val expiresOn: LocalDate?,
    val hasPaymentReference: Boolean,
)

private const val ADULT_AGE = 18L

/** A thing is expired from the day after its expiry date. */
fun isExpired(
    expiresOn: LocalDate?,
    on: LocalDate,
): Boolean = expiresOn != null && expiresOn < on

/** What an individual's details lack on [businessDate] (decisions 8 and 24). */
fun personalProblems(
    person: PersonFacts,
    businessDate: LocalDate,
): List<ApplicationProblem> =
    listOfNotNull(
        ApplicationRequirement.DATE_OF_BIRTH.takeIf { person.dateOfBirth == null },
        ApplicationRequirement.ADULT.takeIf {
            person.dateOfBirth?.plusYears(ADULT_AGE)?.isAfter(businessDate) == true
        },
        ApplicationRequirement.PHYSICAL_ADDRESS.takeIf { !person.hasPhysicalAddress },
        ApplicationRequirement.GENDER.takeIf { !person.hasGender },
        ApplicationRequirement.MARITAL_STATUS.takeIf { !person.hasMaritalStatus },
        ApplicationRequirement.OCCUPATION.takeIf { !person.hasOccupation },
    ).map(::ApplicationProblem)

/** One identifier of an accepted identity type, when the pack states [accepted] ones. */
fun identityProblems(
    held: List<HeldIdentifier>,
    accepted: Set<IdentifierType>,
): List<ApplicationProblem> =
    if (held.any { it.type in accepted }) {
        emptyList()
    } else {
        listOf(
            ApplicationProblem(
                ApplicationRequirement.IDENTITY_IDENTIFIER,
                accepted.sorted().joinToString("|") { it.name },
            ),
        )
    }

/** A tax number, when the pack requires one. */
fun taxProblems(
    held: List<HeldIdentifier>,
    required: Boolean,
): List<ApplicationProblem> =
    if (!required || held.any { it.type == IdentifierType.TAX_ID }) {
        emptyList()
    } else {
        listOf(ApplicationProblem(ApplicationRequirement.TAX_IDENTIFIER))
    }

/** Every held identifier that has expired on [on]. */
fun expiredIdentifierProblems(
    held: List<HeldIdentifier>,
    on: LocalDate,
): List<ApplicationProblem> =
    held
        .filter { isExpired(it.expiresOn, on) }
        .map { ApplicationProblem(ApplicationRequirement.IDENTIFIER_IN_DATE, it.type.name) }

/**
 * The documents a [type] member needs: what the pack lists for them, and for a group or company the
 * mandate and registration certificate whatever it lists; a joint member needs the mandate only.
 * The proof of payment is not one of them: it follows the fee, not the pack.
 */
fun requiredDocuments(
    type: MemberType,
    individual: () -> Set<MemberDocumentType>,
    entity: () -> Set<MemberDocumentType>,
): Set<MemberDocumentType> =
    when (type) {
        MemberType.INDIVIDUAL -> {
            individual()
        }

        MemberType.JOINT -> {
            setOf(MemberDocumentType.MANDATE)
        }

        MemberType.GROUP, MemberType.CORPORATE -> {
            entity() + MemberDocumentType.MANDATE + MemberDocumentType.REGISTRATION_CERTIFICATE
        }
    } - MemberDocumentType.PROOF_OF_PAYMENT

/** A missing required document; an expired one is named by [expiredDocumentProblems]. */
fun missingDocumentProblems(
    held: List<HeldDocument>,
    required: Set<MemberDocumentType>,
): List<ApplicationProblem> {
    val present = held.map { it.type }.toSet()
    return (required - present)
        .sorted()
        .map { ApplicationProblem(ApplicationRequirement.DOCUMENT, it.name) }
}

/** Every held document that has expired on [on], once per type. */
fun expiredDocumentProblems(
    held: List<HeldDocument>,
    on: LocalDate,
): List<ApplicationProblem> =
    held
        .filter { isExpired(it.expiresOn, on) }
        .map { it.type }
        .toSortedSet()
        .map { ApplicationProblem(ApplicationRequirement.DOCUMENT_IN_DATE, it.name) }

/**
 * A fee above zero needs a proof of payment with its reference, whatever the pack lists
 * (decision 25).
 */
fun paymentProblems(
    held: List<HeldDocument>,
    feeDue: Boolean,
): List<ApplicationProblem> {
    if (!feeDue) return emptyList()
    val proofs = held.filter { it.type == MemberDocumentType.PROOF_OF_PAYMENT }
    return when {
        proofs.isEmpty() -> {
            listOf(ApplicationProblem(ApplicationRequirement.PAYMENT_PROOF))
        }

        proofs.none { it.hasPaymentReference } -> {
            listOf(ApplicationProblem(ApplicationRequirement.PAYMENT_REFERENCE))
        }

        else -> {
            emptyList()
        }
    }
}

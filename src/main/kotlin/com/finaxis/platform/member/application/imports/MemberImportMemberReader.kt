package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.domain.ConsentMethod
import com.finaxis.platform.member.domain.Gender
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.MaritalStatus
import com.finaxis.platform.member.domain.MemberStatus
import java.time.LocalDate
import java.util.UUID

private const val MAX_NUMBER_TEXT = 40
private const val MAX_NAME = 100
private const val MAX_DISPLAY_NAME = 200
private const val MAX_BRANCH_CODE = 40
private const val ADULT_AGE = 18L
private const val DEFAULT_LANGUAGE = "en"
private val COUNTRY = Regex("[A-Z]{2}")
private val PERSON_COLUMNS =
    listOf(
        "first_name",
        "middle_name",
        "last_name",
        "date_of_birth",
        "gender",
        "marital_status",
        "occupation",
        "place_of_birth",
        "nationality",
    )
private val IMPORTED_STATES = setOf(MemberStatus.ACTIVE, MemberStatus.DORMANT, MemberStatus.EXITED)

/** A branch of the tenant as a file names it. */
data class ImportBranch(
    val id: UUID,
    val active: Boolean,
)

/** What a `MEMBER` line is judged against. */
class MemberLineContext(
    val businessDate: LocalDate,
    val branches: Map<String, ImportBranch>,
    supportedLanguages: () -> Set<String>,
) {
    val supportedLanguages: Set<String> by lazy(supportedLanguages)
}

/** Reads one `MEMBER` line; null when a core field is missing or refused. */
class MemberImportMemberReader(
    private val context: MemberLineContext,
) {
    /** The member of [line], with no identifiers, addresses or other parts yet. */
    fun read(line: ImportLine): ImportedMember? {
        val number = line.member
        val type = requiredConstant<MemberType>(line, "member_type")
        val status = status(line)
        val branch = branch(line)
        val joined = date(line, "joined_on", required = true)
        val exited = exitDate(line, status, joined)
        val exitReason = exitReason(line, status, type)
        val person = if (type == MemberType.INDIVIDUAL) person(line) else null
        val displayName = type?.let { displayName(line, it, person) }
        val language = language(line)
        val mandate = mandate(line, type)
        val consent = consent(line)
        val core = listOf(number, type, status, branch, joined, displayName)
        return if (core.any { it == null }) {
            null
        } else {
            ImportedMember(
                line = line.line,
                memberNumber = checkNotNull(number),
                memberType = checkNotNull(type),
                status = checkNotNull(status),
                homeBranchId = checkNotNull(branch),
                displayName = checkNotNull(displayName),
                joinedOn = checkNotNull(joined),
                exitedOn = exited,
                preferredLanguage = language,
                person = person,
                mandateRule = mandate,
                consent = consent,
                exitReason = exitReason,
            )
        }
    }

    /** The member number of [line], a core field. */
    fun number(line: ImportLine): String? = line.required("member_number", MAX_NUMBER_TEXT)

    private inline fun <reified T : Enum<T>> requiredConstant(
        line: ImportLine,
        column: String,
    ): T? {
        line.required(column, ImportLine.CONSTANT_LENGTH) ?: return null
        return line.constant<T>(column)
    }

    private fun status(line: ImportLine): MemberStatus? {
        val status = requiredConstant<MemberStatus>(line, "status") ?: return null
        return status.takeIf { it in IMPORTED_STATES }
            ?: line.refuse(ImportCode.INVALID_VALUE, "status")
    }

    private fun branch(line: ImportLine): UUID? {
        val code = line.required("home_branch_code", MAX_BRANCH_CODE) ?: return null
        val branch =
            context.branches[code]
                ?: return line.refuse(ImportCode.BRANCH_UNKNOWN, "home_branch_code")
        return if (branch.active) {
            branch.id
        } else {
            line.refuse(ImportCode.BRANCH_NOT_ACTIVE, "home_branch_code")
        }
    }

    /** A date not after the business date. */
    private fun date(
        line: ImportLine,
        column: String,
        required: Boolean = false,
    ): LocalDate? {
        if (required) line.required(column, ImportLine.CONSTANT_LENGTH) ?: return null
        val date = line.date(column) ?: return null
        return date.takeIf { it <= context.businessDate }
            ?: line.refuse(ImportCode.DATE_IN_FUTURE, column)
    }

    private fun exitDate(
        line: ImportLine,
        status: MemberStatus?,
        joined: LocalDate?,
    ): LocalDate? {
        val exited = date(line, "exited_on")
        val stated = line.optional("exited_on", ImportLine.CONSTANT_LENGTH) != null
        when {
            status == MemberStatus.EXITED && !stated -> {
                line.report(ImportCode.EXIT_DATE_REQUIRED, "exited_on")
            }

            status != null && status != MemberStatus.EXITED && stated -> {
                line.report(ImportCode.EXIT_DATE_NOT_ALLOWED, "exited_on")
            }

            exited != null && joined != null && exited < joined -> {
                line.report(ImportCode.EXIT_BEFORE_JOINING, "exited_on")
            }
        }
        return exited.takeIf { status == MemberStatus.EXITED }
    }

    /** Only for a member who left; only an individual is recorded as dead, as at an exit. */
    private fun exitReason(
        line: ImportLine,
        status: MemberStatus?,
        type: MemberType?,
    ): MemberExitKind? {
        val reason = line.constant<MemberExitKind>("exit_reason") ?: return null
        return when {
            status != null && status != MemberStatus.EXITED -> {
                line.refuse(ImportCode.EXIT_REASON_NOT_ALLOWED, "exit_reason")
            }

            reason == MemberExitKind.DECEASED && type != null && type != MemberType.INDIVIDUAL -> {
                line.refuse(ImportCode.NOT_FOR_MEMBER_TYPE, "exit_reason")
            }

            else -> {
                reason
            }
        }
    }

    private fun person(line: ImportLine): MemberPerson? {
        val first = line.required("first_name", MAX_NAME)
        val last = line.required("last_name", MAX_NAME)
        val middle = line.optional("middle_name", MAX_NAME)
        val born = date(line, "date_of_birth")
        if (born != null && born.plusYears(ADULT_AGE) > context.businessDate) {
            line.report(ImportCode.UNDER_AGE, "date_of_birth")
        }
        val gender = line.constant<Gender>("gender")
        val marital = line.constant<MaritalStatus>("marital_status")
        val occupation = line.optional("occupation", MAX_NAME)
        val birthplace = line.optional("place_of_birth", MAX_NAME)
        val nationality = nationality(line)
        return if (first == null || last == null) {
            null
        } else {
            MemberPerson(
                firstName = first,
                middleName = middle,
                lastName = last,
                dateOfBirth = born,
                placeOfBirth = birthplace,
                occupation = occupation,
                gender = gender,
                maritalStatus = marital,
                nationality = nationality,
            )
        }
    }

    private fun nationality(line: ImportLine): String? {
        val text = line.optional("nationality", ImportLine.CONSTANT_LENGTH) ?: return null
        return text.uppercase().takeIf(COUNTRY::matches)
            ?: line.refuse(ImportCode.INVALID_VALUE, "nationality")
    }

    private fun displayName(
        line: ImportLine,
        type: MemberType,
        person: MemberPerson?,
    ): String? {
        val individual = type == MemberType.INDIVIDUAL
        val foreign = if (individual) listOf("name") else PERSON_COLUMNS
        foreign
            .filter { line.optional(it, MAX_DISPLAY_NAME) != null }
            .forEach { line.report(ImportCode.NOT_FOR_MEMBER_TYPE, it) }
        if (!individual) return line.required("name", MAX_DISPLAY_NAME)
        val name =
            person
                ?.let { listOfNotNull(it.firstName, it.middleName, it.lastName) }
                ?.joinToString(" ")
                ?: return null
        return name.takeIf { it.codePointCount(0, it.length) <= MAX_DISPLAY_NAME }
            ?: line.refuse(ImportCode.TEXT_TOO_LONG, "last_name")
    }

    private fun language(line: ImportLine): String {
        val language =
            line.optional("preferred_language", ImportLine.CONSTANT_LENGTH)?.lowercase()
                ?: return DEFAULT_LANGUAGE
        if (language != DEFAULT_LANGUAGE && language !in context.supportedLanguages) {
            line.report(ImportCode.LANGUAGE_NOT_SUPPORTED, "preferred_language")
        }
        return language
    }

    private fun mandate(
        line: ImportLine,
        type: MemberType?,
    ): MandateRule? {
        val rule = line.constant<MandateRule>("mandate_rule") ?: return null
        return rule.takeIf { type != MemberType.INDIVIDUAL }
            ?: line.refuse(ImportCode.NOT_FOR_MEMBER_TYPE, "mandate_rule")
    }

    private fun consent(line: ImportLine): ImportedConsent? {
        val givenOn = date(line, "consent_date")
        val method = line.constant<ConsentMethod>("consent_method")
        return if (givenOn == null || method == null) null else ImportedConsent(givenOn, method)
    }
}

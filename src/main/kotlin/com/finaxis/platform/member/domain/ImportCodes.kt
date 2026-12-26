package com.finaxis.platform.member.domain

/** Whether a finding blocks the import or only flags the member for a KYC review. */
enum class ImportSeverity {
    /** The file cannot be approved. */
    ERROR,

    /** The member is imported and flagged. */
    WARNING,
}

/**
 * Every finding a dry run can report (#549). A report names a line, a column and one of these, and
 * never anything the file holds.
 */
enum class ImportCode(
    val severity: ImportSeverity = ImportSeverity.ERROR,
) {
    FILE_NOT_UTF8,
    FILE_NOT_CSV,
    FILE_HAS_NO_MEMBERS,
    TOO_MANY_MEMBERS,
    TOO_MANY_LINES,
    UNKNOWN_RECORD_TYPE,
    TOO_MANY_COLUMNS,
    REQUIRED,
    INVALID_VALUE,
    TEXT_TOO_LONG,
    MEMBER_NUMBER_REPEATED,
    MEMBER_NUMBER_TAKEN,
    MEMBER_NUMBER_EXHAUSTS_COUNTER,
    MEMBER_NOT_IN_FILE,
    BRANCH_UNKNOWN,
    BRANCH_NOT_ACTIVE,
    LANGUAGE_NOT_SUPPORTED,
    DATE_IN_FUTURE,
    EXIT_DATE_REQUIRED,
    EXIT_DATE_NOT_ALLOWED,
    EXIT_BEFORE_JOINING,
    EXIT_REASON_NOT_ALLOWED,
    UNDER_AGE,
    NOT_FOR_MEMBER_TYPE,
    REPEATED_FOR_MEMBER,
    TOO_MANY_FOR_MEMBER,
    IDENTIFIER_DUPLICATE_IN_FILE,
    IDENTIFIER_ALREADY_HELD,
    ALLOCATION_NOT_ALLOWED,
    ALLOCATION_INVALID,
    ALLOCATION_EXCEEDED,
    INCOMPLETE_PAIR,
    EMPLOYER_UNKNOWN,
    EMPLOYER_NOT_ACTIVE,
    PERIODS_OVERLAP,
    PAYROLL_NUMBER_TAKEN,
    SIGNATORY_NOT_ELIGIBLE,
    MEMBER_NUMBER_FAR_AHEAD(ImportSeverity.WARNING),
    DATE_OF_BIRTH_MISSING(ImportSeverity.WARNING),
    GENDER_MISSING(ImportSeverity.WARNING),
    MARITAL_STATUS_MISSING(ImportSeverity.WARNING),
    OCCUPATION_MISSING(ImportSeverity.WARNING),
    ADDRESS_MISSING(ImportSeverity.WARNING),
    IDENTITY_NUMBER_MISSING(ImportSeverity.WARNING),
    REGISTRATION_NUMBER_MISSING(ImportSeverity.WARNING),
    TAX_NUMBER_MISSING(ImportSeverity.WARNING),
    PHONE_MISSING(ImportSeverity.WARNING),
    IDENTIFIER_EXPIRED(ImportSeverity.WARNING),
    NEXT_OF_KIN_MISSING(ImportSeverity.WARNING),
    ALLOCATION_INCOMPLETE(ImportSeverity.WARNING),
    NOMINEE_INCOMPLETE(ImportSeverity.WARNING),
    GUARDIAN_MISSING(ImportSeverity.WARNING),
    MANDATE_RULE_MISSING(ImportSeverity.WARNING),
    SIGNATORIES_INSUFFICIENT(ImportSeverity.WARNING),
    SIGNATORY_NOT_ACTIVE(ImportSeverity.WARNING),
    CONSENT_MISSING(ImportSeverity.WARNING),
    ;

    /** The code as a report states it. */
    val code: String get() = name.lowercase()
}

/** One finding: on [line] of the file (0 for the file itself), about [column]. */
data class ImportIssue(
    val line: Int,
    val code: ImportCode,
    val column: String? = null,
)

/** The states of an import batch (#549). */
enum class ImportBatchStatus {
    /** Uploaded; the dry run has not finished. */
    VALIDATING,

    /** The dry run found errors. Terminal; the file is destroyed. */
    INVALID,

    /** The dry run passed; waits for a decision. */
    PENDING,

    /** Approved; waits to be applied. */
    APPROVED,

    /** Refused by a checker. Terminal. */
    REJECTED,

    /** Taken back by its author. Terminal. */
    WITHDRAWN,

    /** Its members are in the register. Terminal. */
    APPLIED,

    /** Applying it found new errors. Terminal. */
    FAILED,
    ;

    /** Whether it keeps the society from starting another import. */
    val open: Boolean get() = this == VALIDATING || this == PENDING || this == APPROVED
}

/** The report as a CSV download. Every cell is a number or a name from a closed set. */
object ImportReportCsv {
    private const val HEADER = "line,severity,code,column\r\n"

    /** [issues] in the order given. */
    fun render(issues: List<ImportIssue>): String =
        issues.joinToString(separator = "", prefix = HEADER) {
            "${it.line},${it.code.severity.name},${it.code.code},${it.column.orEmpty()}\r\n"
        }
}

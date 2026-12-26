package com.finaxis.platform.member.domain

/** The kinds of line of an import file, named by each line's first cell (#549). */
enum class ImportRecordType(
    val columns: List<String>,
) {
    MEMBER(
        listOf(
            "member_number",
            "member_type",
            "status",
            "home_branch_code",
            "joined_on",
            "exited_on",
            "first_name",
            "middle_name",
            "last_name",
            "name",
            "date_of_birth",
            "gender",
            "marital_status",
            "occupation",
            "place_of_birth",
            "nationality",
            "preferred_language",
            "mandate_rule",
            "consent_date",
            "consent_method",
            "exit_reason",
        ),
    ),
    IDENTIFIER(listOf("member_number", "identifier_type", "value", "expires_on")),
    ADDRESS(
        listOf(
            "member_number",
            "address_type",
            "line1",
            "line2",
            "locality",
            "region",
            "postal_code",
            "country_code",
        ),
    ),
    RELATED_PARTY(
        listOf(
            "member_number",
            "kind",
            "full_name",
            "relationship",
            "contact",
            "allocation_percent",
            "date_of_birth",
            "guardian_name",
            "guardian_contact",
            "identification_type",
            "identification_number",
        ),
    ),
    EMPLOYMENT(
        listOf("member_number", "employer_code", "payroll_number", "from_date", "to_date"),
    ),
    SIGNATORY(listOf("member_number", "signatory_member_number", "role")),
}

/** The fixed shape and limits of an import file (#549). */
object ImportFormat {
    /** The most members one file states; a larger society sends several files. */
    const val MAX_MEMBERS = 2000

    /** The most lines, comments and blank lines not counted. */
    const val MAX_LINES = 20_000

    /** A line whose first cell starts with this is a note and is ignored. */
    const val COMMENT = "#"

    /** The download: one note per record type naming its columns, in order. */
    fun template(): String =
        ImportRecordType.entries.joinToString(separator = "") { type ->
            "$COMMENT${type.name},${type.columns.joinToString(",")}\r\n"
        }
}

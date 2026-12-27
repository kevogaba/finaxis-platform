package com.finaxis.platform.payments.domain

/** What a file is for; the first and last are read, the others written. */
enum class FileKind {
    /** The transactions of a settlement account, from its bank or provider. */
    STATEMENT,

    /** Payments for a bank or provider to make. */
    PAYOUT_BATCH,

    /** What an employer is asked to deduct from its staff. */
    CHECKOFF_SCHEDULE,

    /** What an employer deducted. */
    CHECKOFF_REMITTANCE,
}

/** How a file is laid out; only `CSV` needs a [FileLayout]. */
enum class FileFormat {
    /** Delimited text, laid out as its profile says. */
    CSV,

    /** ISO 20022 bank-to-customer statement. */
    CAMT_053,

    /** SWIFT customer statement message. */
    MT940,
}

/** Whether a profile may be chosen. */
enum class FileProfileStatus {
    /** May be chosen. */
    ACTIVE,

    /** Kept for the files it read, and never chosen again. */
    RETIRED,
}

/** What parts the fields of a line. */
enum class FileDelimiter(
    /** The character itself. */
    val character: Char,
) {
    /** `,` */
    COMMA(','),

    /** `;` */
    SEMICOLON(';'),

    /** A tab. */
    TAB('\t'),
}

/** The character set of a file. */
enum class FileEncoding(
    /** The name Java knows it by. */
    val charsetName: String,
) {
    /** UTF-8, with or without a byte order mark. */
    UTF_8("UTF-8"),

    /** What Windows spreadsheets write in western languages. */
    WINDOWS_1252("windows-1252"),
}

/** How a statement tells money received from money paid. */
enum class AmountDirection {
    /** One column for each. */
    TWO_COLUMNS,

    /** One amount, negative when paid. */
    SIGNED,

    /** One amount, and a column with a code. */
    CODE,
}

/** What a column holds, whatever its provider calls it. */
enum class ColumnMeaning {
    /** The day the provider booked it. */
    BOOKED_DATE,

    /** The day it has value from. */
    VALUE_DATE,

    /** The provider's own reference in a statement; the payment's own in a payout file. */
    REFERENCE,

    /** The amount. */
    AMOUNT,

    /** The amount, when received. */
    MONEY_IN,

    /** The amount, when paid. */
    MONEY_OUT,

    /** The code of [AmountDirection.CODE]. */
    DIRECTION,

    /** The balance after it. */
    BALANCE,

    /** Whether it took place. */
    STATUS,

    /** The provider's description. */
    DETAILS,

    /** Who paid or was paid. */
    COUNTERPARTY,

    /** What the payer gave as their member number. */
    MEMBER_NUMBER,

    /** The number of the line. */
    SEQUENCE,

    /** The name of who is paid. */
    BENEFICIARY_NAME,

    /** The account or phone number that is paid. */
    ACCOUNT,

    /** The bank of [ACCOUNT]. */
    BANK_CODE,

    /** The bank branch of [ACCOUNT]. */
    BRANCH_CODE,

    /** Why it is paid. */
    PURPOSE,

    /** The employee's number at the employer. */
    PAYROLL_NUMBER,

    /** The employee's name. */
    MEMBER_NAME,

    /** What the employer's system calls the society. */
    EMPLOYER_CODE,

    /** The month deducted. */
    PERIOD,

    /** Why nothing, or less, was deducted. */
    REASON,

    /** The same text on every line, [FileColumn.text]. */
    FIXED_TEXT,
}

/**
 * One column. A file that is read finds it by its [header], or by its [position] from 1 where the
 * file has no header line. A file that is written holds the columns in the order listed.
 */
data class FileColumn(
    val meaning: ColumnMeaning,
    val header: String? = null,
    val position: Int? = null,
    val text: String? = null,
)

/** How a `CSV` file is laid out (ADR 0067 M9); a text field is quoted with a double quote. */
data class FileLayout(
    val columns: List<FileColumn>,
    val delimiter: FileDelimiter = FileDelimiter.COMMA,
    val encoding: FileEncoding = FileEncoding.UTF_8,
    val hasHeader: Boolean = true,
    val skipLines: Int = 0,
    val footerLines: Int = 0,
    val dateFormat: String? = null,
    val decimalSeparator: String = ".",
    val groupSeparator: String? = null,
    val direction: AmountDirection? = null,
    val inCodes: List<String> = emptyList(),
    val outCodes: List<String> = emptyList(),
    val acceptedStatuses: List<String> = emptyList(),
) {
    /** What the columns hold, fixed text once. */
    fun meanings(): Set<ColumnMeaning> = columns.map { it.meaning }.toSet()
}

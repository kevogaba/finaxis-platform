package com.finaxis.platform.payments.application.statement

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementEntry
import com.finaxis.platform.payments.domain.StatementFinding
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchStatus
import com.finaxis.platform.payments.domain.StatementPeriod
import com.finaxis.platform.payments.domain.StatementText
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A statement file as it is recorded once stored. */
data class NewStatementImport(
    val settlementAccountId: UUID,
    val fileProfileId: UUID,
    val storedObjectId: UUID,
    /** SHA-256 of the file, in hexadecimal. */
    val contentDigest: String,
    val period: StatementPeriod,
)

/** What a file that could be read held. */
data class StatementOutcome(
    val lineCount: Int,
    /** How many of its lines no earlier file had. */
    val newLineCount: Int,
    val closingBalance: BigDecimal?,
)

/** A stored statement import (`V115`). */
data class StatementImport(
    val id: UUID,
    val organisationId: UUID,
    val settlementAccountId: UUID,
    /** The currency of the settlement account, which never changes. */
    val currencyCode: String,
    val fileProfileId: UUID,
    val storedObjectId: UUID,
    val period: StatementPeriod,
    val status: StatementImportStatus,
    /** Set once the file was read. */
    val outcome: StatementOutcome?,
    /** Why the file was refused; empty for any other. */
    val findings: List<StatementFinding>,
    val uploadedBy: UUID?,
    val uploadedAt: Instant,
    val rowVersion: Long,
)

/** A stored statement line (`V115`), its text opened. */
data class StatementLine(
    val id: UUID,
    val lineNumber: Int,
    val bookedOn: LocalDate,
    val valueDate: LocalDate,
    val direction: StatementDirection,
    val amount: BigDecimal,
    val reference: String?,
    val text: StatementText,
    val matchStatus: StatementMatchStatus,
)

/** Which imports a list shows; a null shows all. */
data class StatementImportFilter(
    val settlementAccountId: UUID? = null,
    val status: StatementImportStatus? = null,
)

/** Stores the statement imports of a tenant and their lines. */
interface StatementStore {
    /**
     * Records an `UPLOADED` file.
     *
     * @throws org.springframework.dao.DuplicateKeyException when the account has the same file
     *   already, other than refused
     */
    fun insert(
        organisationId: UUID,
        import: NewStatementImport,
        actorId: UUID,
    ): StatementImport

    /** Whether the account has a file of this digest that was not refused. */
    fun isKnown(
        organisationId: UUID,
        settlementAccountId: UUID,
        contentDigest: String,
    ): Boolean

    /** One import of the tenant, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): StatementImport?

    /** A page of the tenant's imports, newest first. */
    fun list(
        organisationId: UUID,
        filter: StatementImportFilter,
        page: Int,
        size: Int,
    ): PaymentPage<StatementImport>

    /**
     * Keeps the [entries] of the locked import that no earlier file of its account had, sealed,
     * and returns how many those are.
     */
    fun insertLines(
        import: StatementImport,
        entries: List<StatementEntry>,
    ): Int

    /** A page of the lines the import brought, in the order of the file. */
    fun lines(
        import: StatementImport,
        matchStatus: StatementMatchStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<StatementLine>

    /** Records that the locked import was read. */
    fun markParsed(
        import: StatementImport,
        outcome: StatementOutcome,
    ): StatementImport

    /** Records why the locked import was refused. */
    fun markRefused(
        import: StatementImport,
        findings: List<StatementFinding>,
    ): StatementImport
}

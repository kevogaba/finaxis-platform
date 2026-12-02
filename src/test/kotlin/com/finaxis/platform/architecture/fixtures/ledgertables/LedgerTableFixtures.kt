package com.finaxis.platform.architecture.fixtures.ledgertables

import com.finaxis.platform.jooq.tables.records.JournalLineRecord
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import org.jooq.DSLContext
import java.util.UUID

/**
 * Non-compliant: writes a ledger row through a jOOQ **record** and names no column of the table.
 * `AccountingLedgerTableAccessRuleTests` must refuse it (SEC-13).
 *
 * Kotlin reaches the table through `TablesKt.getJOURNAL_LINE()`, so the table class itself appears
 * only in that call's descriptor, and the setter it invokes belongs to `JournalLineRecord`. A rule
 * that matches the table class alone sees neither.
 */
class RecordOnlyLedgerWriter(
    private val dsl: DSLContext,
) {
    /** Stores a journal line built on a record, with no column access on the table. */
    fun forge(lineId: UUID) {
        dsl.newRecord(JOURNAL_LINE).apply { id = lineId }.store()
    }
}

/**
 * Non-compliant: holds a ledger **record** handed to it and stores it, naming no table at all, so
 * only the record half of the rule can see it (SEC-13).
 */
class RecordHandlingLedgerWriter {
    /** Stores a journal line record some other code built. */
    fun store(record: JournalLineRecord) {
        record.store()
    }
}

/**
 * Non-compliant: reads a ledger table without touching a column of it, so the only trace of the
 * table is the return type of the generated accessor.
 */
class TableOnlyLedgerReader(
    private val dsl: DSLContext,
) {
    /** Reads every journal header of every tenant. */
    fun everything() = dsl.selectFrom(JOURNAL_ENTRY).fetch()
}

/** Compliant: a generated table that is not accounting's. The rule must leave it alone. */
class NonAccountingTableReader(
    private val dsl: DSLContext,
) {
    /** Reads organisations, which are not the ledger. */
    fun everything() = dsl.selectFrom(ORGANISATION).fetch()
}

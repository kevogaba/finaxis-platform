package com.finaxis.platform.accounting.application.reconciliation

/**
 * The keys of a reconciliation run's `subledger_detail_jsonb` that accounting writes itself.
 *
 * A provider's detail entry under one of them is dropped before the row is written, and the REST
 * adapter reads them back as typed fields and shows only the provider's other keys as `detail`.
 * One holder, so the list exists in one place.
 */
object ReconciliationEvidenceKeys {
    /** How many positions the sub-ledger counted. */
    const val POSITION_COUNT = "positionCount"

    /** The snapshot both balances were read from. */
    const val SNAPSHOT_ID = "snapshotId"

    /** Where the applied tolerance came from. */
    const val TOLERANCE_SOURCE = "toleranceSource"

    /** The daily-balance checkpoint the ledger side leaned on. */
    const val GL_CHECKPOINT_DATE = "glCheckpointDate"

    /** The projection's watermark when it was read. */
    const val GL_PROJECTION_WATERMARK = "glProjectionWatermark"

    /** Every key accounting writes itself. */
    val ACCOUNTING_KEYS: Set<String> =
        setOf(
            POSITION_COUNT,
            SNAPSHOT_ID,
            TOLERANCE_SOURCE,
            GL_CHECKPOINT_DATE,
            GL_PROJECTION_WATERMARK,
        )
}

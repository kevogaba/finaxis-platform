package com.finaxis.platform.payments.application.statement

import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchingRequested
import com.finaxis.platform.payments.domain.StatementReader
import com.finaxis.platform.payments.domain.StatementReading
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Reads an uploaded statement (#571), run by a job inside the tenant's data scope. It checks no
 * permission: the upload did, and the job is its one caller. A file is kept whole or refused, and a
 * refused one is destroyed at once. The lines of one that was read are matched afterwards.
 */
@Service
class StatementParsing(
    private val statements: StatementStore,
    private val profiles: FileProfileStore,
    private val documents: DocumentStore,
    private val events: TransitionEventPublisher,
) {
    /**
     * Reads the import if it still waits for it, so running it twice changes nothing. Its row is
     * held for the whole run.
     */
    @Transactional
    fun run(
        organisationId: UUID,
        importId: UUID,
    ) {
        val import = statements.find(organisationId, importId, forUpdate = true) ?: return
        if (import.status != StatementImportStatus.UPLOADED) return
        val reading = read(import)
        if (reading.findings.isEmpty()) {
            val parsed =
                statements.markParsed(
                    import,
                    StatementOutcome(
                        lineCount = reading.entries.size,
                        newLineCount = statements.insertLines(import, reading.entries),
                        closingBalance = reading.closingBalance,
                    ),
                )
            events.publish(StatementMatchingRequested(organisationId, importId, parsed.rowVersion))
        } else {
            documents.requestPurge(
                organisationId,
                import.storedObjectId,
                checkNotNull(import.uploadedBy),
            )
            statements.markRefused(import, reading.findings)
        }
    }

    private fun read(import: StatementImport): StatementReading {
        val profile = checkNotNull(profiles.find(import.organisationId, import.fileProfileId))
        val content = documents.read(import.organisationId, import.storedObjectId).content
        return try {
            StatementReader.read(
                content,
                profile.format,
                profile.layout,
                import.currencyCode,
                import.period,
            )
        } finally {
            content.fill(0)
        }
    }
}

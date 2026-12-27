package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.documents.DocumentStore
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** Keeps a file in the document store, for a row whose download the suite probes. */
internal class SeededFiles(
    private val documents: DocumentStore,
    private val transactions: TransactionTemplate,
) {
    /** Stores [text] as a data file of [organisation] and returns its id. */
    fun store(
        organisation: UUID,
        actorId: UUID,
        text: String,
    ): UUID =
        TenantDataScope.within(organisation) {
            transactions.execute {
                documents.store(
                    organisation,
                    text.toByteArray(),
                    DocumentContentType.DATA_FILE.mediaType,
                    actorId,
                    setOf(DocumentContentType.DATA_FILE),
                )
            }
        }
}

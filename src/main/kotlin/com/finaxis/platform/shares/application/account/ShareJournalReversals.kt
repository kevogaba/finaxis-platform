package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.JournalReversalOwner
import org.springframework.stereotype.Component

/**
 * Shares reverses its own journals (ADR 0064 S19): a journal reversed in accounting alone would
 * leave the member's shares, and the person who must approve, out of it.
 */
@Component
class ShareJournalReversals : JournalReversalOwner {
    override val sourceModule: String = ShareLedgerPosting.SOURCE_MODULE
}

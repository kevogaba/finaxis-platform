package com.finaxis.platform.accounting

/**
 * A product module that alone reverses the journals it posted (#554, ADR 0064 S19).
 *
 * A module whose own ledger moves with each journal declares itself with a bean of this type.
 * Accounting then refuses a reversal of one of its journals unless the module itself asks for it
 * ([com.finaxis.platform.accounting.application.posting.ReversePostingCommand.sourceModule]), so
 * an accountant cannot correct the general ledger alone and leave the module's balance behind. A
 * module that declares nothing keeps the ordinary rule: `journal.reverse` corrects its journals.
 */
interface JournalReversalOwner {
    /** The source module its postings name. */
    val sourceModule: String
}

package com.finaxis.platform.payments.application.treasury

/** The facts the rules of `TRANSFER_SENT` and `TRANSFER_RECEIVED` name. */
internal object TransferFacts {
    /** What left an account or a vault. */
    const val SENT = "MONEY_SENT"

    /** The same money, on its way. */
    const val TRANSIT_IN = "TRANSIT_IN"

    /** Money that is no longer on its way. */
    const val TRANSIT_OUT = "TRANSIT_OUT"

    /** What reached an account or a vault. */
    const val RECEIVED = "MONEY_RECEIVED"
}

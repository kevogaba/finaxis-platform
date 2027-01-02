package com.finaxis.platform.creditrisk.domain

/** The audit actions of credit risk; they never change once released. */
object CreditRiskAuditActions {
    /** A member was asked to guarantee a loan. */
    const val GUARANTEE_REQUEST = "guarantee.request"

    /** A guarantee that held nothing ended. */
    const val GUARANTEE_CANCEL = "guarantee.cancel"

    /** A guarantee holds the guarantor's money from now on. */
    const val GUARANTEE_ACTIVATE = "guarantee.activate"

    /** A guarantee ended and holds nothing any longer. */
    const val GUARANTEE_RELEASE = "guarantee.release"

    /** One guarantor was proposed for another. */
    const val GUARANTEE_SUBSTITUTE = "guarantee.substitute"

    /** One guarantor took the place of another. */
    const val GUARANTEE_SUBSTITUTE_APPROVE = "guarantee.substitute_approve"
}

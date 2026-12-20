package com.finaxis.platform.regulatory.domain

/**
 * The audit actions of a tenant's regulatory binding (#512, ADR 0060 W2, decision N of the plan).
 *
 * A binding act is written under the **tenant's** organisation, because the binding is tenant
 * configuration, with entity type [ENTITY_TYPE]. The metadata keys are closed and carry no free
 * text: a decision reason is never written, only its length. Each constant is the action string a
 * call site emits; the audit-coverage registry (`HighRiskOperationAuditCoverageTests`) reaches them
 * through this object.
 */
object RegulatoryBindingAuditActions {
    /** A binding was requested: a tenant draft's pack, or a change or initial binding. */
    const val REQUEST = "regulatory_binding.request"

    /** A requested binding was withdrawn by the draft path, without a checker (ADR 0060 Q5). */
    const val WITHDRAW = "regulatory_binding.withdraw"

    /** A pending binding was approved and became, or replaced, the binding in force. */
    const val APPROVE = "regulatory_binding.approve"

    /** A pending binding was rejected by its checker, with a reason kept as its length only. */
    const val REJECT = "regulatory_binding.reject"

    /** The audit and change-row entity type of a binding (`entity_type`). */
    const val ENTITY_TYPE = "ORGANISATION_REGULATORY_BINDING"
}

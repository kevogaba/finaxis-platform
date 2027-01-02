package com.finaxis.platform.segregation

/** The entries of [SegregationRegistry.MUST_SHOW_TENANT_DATA]. */
internal object OwnDataReads {
    /** Keyed as the registry says. */
    val KINDS: Map<String, ResourceKind?> =
        mapOf(
            "GET /api/{version}/tenant/audit-events" to ResourceKind.AUDIT_EVENT,
            "GET /api/{version}/tenant/audit-events/export" to ResourceKind.USER,
            "GET /api/{version}/accounting/reports/trial-balance" to ResourceKind.GL_ACCOUNT,
            "GET /api/{version}/accounting/reports/trial-balance/export" to ResourceKind.GL_ACCOUNT,
            "GET /api/{version}/accounting/reports/gl-accounts/{id}/ledger" to
                ResourceKind.GL_ACCOUNT,
            "GET /api/{version}/accounting/reports/balance-sheet" to ResourceKind.GL_ACCOUNT,
            "GET /api/{version}/accounting/journals" to ResourceKind.JOURNAL,
            "GET /api/{version}/accounting/gl-accounts" to ResourceKind.GL_ACCOUNT,
            "GET /api/{version}/accounting/balance-watch-thresholds" to
                ResourceKind.BALANCE_WATCH_THRESHOLD,
            "GET /api/{version}/accounting/opening-balances" to ResourceKind.OPENING_BATCH,
            "GET /api/{version}/accounting/surplus-appropriations" to
                ResourceKind.SURPLUS_APPROPRIATION,
            "GET /api/{version}/accounting/chart-template-adoptions" to
                ResourceKind.CHART_TEMPLATE_ADOPTION,
            // A batch's lines name the accounts they post to: the seeded line is on B's cash.
            "GET /api/{version}/accounting/opening-balances/{id}/lines" to ResourceKind.GL_ACCOUNT,
            // The one pending record B's administrator, who makes the call, did not propose.
            "GET /api/{version}/accounting/approvals" to ResourceKind.BALANCE_WATCH_THRESHOLD,
            "GET /api/{version}/accounting/account-mapping-sets" to
                ResourceKind.ACCOUNT_MAPPING_SET,
            "GET /api/{version}/accounting/exchange-rate-tolerances" to
                ResourceKind.EXCHANGE_RATE_TOLERANCE,
            "GET /api/{version}/accounting/exchange-rates" to ResourceKind.EXCHANGE_RATE,
            "GET /api/{version}/accounting/fiscal-years" to ResourceKind.FISCAL_YEAR,
            "GET /api/{version}/accounting/manual-journals" to ResourceKind.MANUAL_JOURNAL,
            "GET /api/{version}/accounting/posting-rules" to ResourceKind.POSTING_RULE,
            "GET /api/{version}/branches" to ResourceKind.BRANCH,
            "GET /api/{version}/members" to ResourceKind.MEMBER,
            "GET /api/{version}/tenant/employers" to ResourceKind.EMPLOYER,
            "GET /api/{version}/tenant/employers/capture-options" to ResourceKind.EMPLOYER,
            // B's member signs for B's group, which the answer names.
            "GET /api/{version}/members/{member_id}/mandates" to ResourceKind.ENTITY_MEMBER,
            "GET /api/{version}/members/{member_id}/changes" to ResourceKind.MEMBER_CHANGE,
            "GET /api/{version}/member-changes" to ResourceKind.MEMBER_CHANGE,
            "GET /api/{version}/members/{member_id}/kyc-reviews" to ResourceKind.MEMBER_KYC_REVIEW,
            "GET /api/{version}/kyc-reviews" to ResourceKind.MEMBER_KYC_REVIEW,
            "GET /api/{version}/members/{member_id}/status-requests" to
                ResourceKind.MEMBER_STATUS_REQUEST,
            "GET /api/{version}/member-status-requests" to ResourceKind.MEMBER_STATUS_REQUEST,
            "GET /api/{version}/members/{member_id}/exits" to ResourceKind.MEMBER_EXIT,
            "GET /api/{version}/member-exits" to ResourceKind.MEMBER_EXIT,
            "GET /api/{version}/members/{member_id}/acknowledgements" to
                ResourceKind.MEMBER_ACKNOWLEDGEMENT,
            "GET /api/{version}/member-acknowledgements" to ResourceKind.MEMBER_ACKNOWLEDGEMENT,
            "GET /api/{version}/member-imports" to ResourceKind.MEMBER_IMPORT,
            "GET /api/{version}/data-subject-requests" to ResourceKind.DATA_SUBJECT_REQUEST,
            // Its sample body names B's marker, so A's probes search for B's member by name.
            "POST /api/{version}/members/search" to ResourceKind.MEMBER,
            // A check names its officer: the seeded one is B's administrator.
            "GET /api/{version}/members/{member_id}/identifiers/{identifier_id}/verifications" to
                ResourceKind.USER,
            "GET /api/{version}/tenant/bylaws" to ResourceKind.BYLAW_VERSION,
            "GET /api/{version}/tenant/notification-templates" to
                ResourceKind.NOTIFICATION_TEMPLATE,
            "GET /api/{version}/tenant/payment-file-profiles" to ResourceKind.FILE_PROFILE,
            "GET /api/{version}/tenant/settlement-accounts" to ResourceKind.SETTLEMENT_ACCOUNT,
            "GET /api/{version}/tills" to ResourceKind.TILL,
            "GET /api/{version}/tills/{till_id}/sessions" to ResourceKind.TILL_SESSION,
            // A movement names its journal: the seeded one is B's.
            "GET /api/{version}/till-sessions/{till_session_id}/movements" to
                ResourceKind.JOURNAL,
            "GET /api/{version}/cash-transfers" to ResourceKind.CASH_TRANSFER,
            "GET /api/{version}/treasury-transfers" to ResourceKind.TREASURY_TRANSFER,
            "GET /api/{version}/tenant/statement-imports" to ResourceKind.STATEMENT_IMPORT,
            "GET /api/{version}/tenant/statement-imports/{statement_import_id}/lines" to
                ResourceKind.STATEMENT_LINE,
            "GET /api/{version}/members/{member_id}/payout-accounts" to
                ResourceKind.MEMBER_PAYOUT_ACCOUNT,
            "GET /api/{version}/member-payout-accounts" to ResourceKind.MEMBER_PAYOUT_ACCOUNT,
            "GET /api/{version}/payouts" to ResourceKind.PAYOUT,
            "GET /api/{version}/payout-batches" to ResourceKind.PAYOUT_BATCH,
            "GET /api/{version}/receipts" to ResourceKind.RECEIPT,
            "GET /api/{version}/cheques" to ResourceKind.CHEQUE,
            "GET /api/{version}/receipt-reversals" to ResourceKind.RECEIPT_REVERSAL,
            "GET /api/{version}/suspense-items" to ResourceKind.SUSPENSE_ITEM,
            "GET /api/{version}/suspense-resolutions" to ResourceKind.SUSPENSE_RESOLUTION,
            "GET /api/{version}/reconciliation-exceptions" to
                ResourceKind.RECONCILIATION_EXCEPTION,
            "GET /api/{version}/day-end-carry-forwards" to ResourceKind.DAY_END_CARRY_FORWARD,
            "GET /api/{version}/teller-approvals" to ResourceKind.TELLER_APPROVAL,
            // The administrator asked for it, so it is listed with `own` (CONTROL_QUERIES).
            "GET /api/{version}/payment-approvals" to ResourceKind.TELLER_APPROVAL,
            "GET /api/{version}/checkoff-cycles" to ResourceKind.CHECKOFF_CYCLE,
            // A line shows no id of its own, but the member it is about.
            "GET /api/{version}/checkoff-cycles/{checkoff_cycle_id}/lines" to
                ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/checkoff-remittances" to ResourceKind.CHECKOFF_REMITTANCE,
            "GET /api/{version}/checkoff-remittances/{checkoff_remittance_id}/lines" to
                ResourceKind.CHECKOFF_REMITTANCE_LINE,
            "GET /api/{version}/tenant/share-products" to ResourceKind.SHARE_PRODUCT,
            "GET /api/{version}/tenant/share-products/{share_product_id}/versions" to
                ResourceKind.SHARE_PRODUCT_VERSION,
            "GET /api/{version}/tenant/bosa-products" to ResourceKind.BOSA_PRODUCT,
            "GET /api/{version}/tenant/bosa-products/{bosa_product_id}/versions" to
                ResourceKind.BOSA_PRODUCT_VERSION,
            "GET /api/{version}/tenant/savings-products" to ResourceKind.SAVINGS_PRODUCT,
            "GET /api/{version}/tenant/savings-products/{savings_product_id}/versions" to
                ResourceKind.SAVINGS_PRODUCT_VERSION,
            "GET /api/{version}/tenant/savings-products/{savings_product_id}/interest-runs" to
                ResourceKind.SAVINGS_INTEREST_RUN,
            "GET /api/{version}/tenant/loan-approval-policies" to
                ResourceKind.LOAN_APPROVAL_POLICY,
            "GET /api/{version}/loan-insiders" to ResourceKind.LOAN_INSIDER,
            "GET /api/{version}/loan-applications" to ResourceKind.LOAN_APPLICATION,
            "GET /api/{version}/loan-applications/{loan_application_id}/documents" to
                ResourceKind.LOAN_DOCUMENT,
            "GET /api/{version}/loans" to ResourceKind.LOAN,
            "GET /api/{version}/loan-waivers" to ResourceKind.LOAN_WAIVER,
            "GET /api/{version}/loan-approvals" to ResourceKind.LOAN_WAIVER,
            "GET /api/{version}/guarantees" to ResourceKind.GUARANTEE,
            "GET /api/{version}/loans/{loan_id}/changes" to ResourceKind.LOAN_CHANGE,
            "GET /api/{version}/loans/{loan_id}/movements" to ResourceKind.LOAN_MOVEMENT,
            "GET /api/{version}/loans/{loan_id}/disbursements" to ResourceKind.LOAN_DISBURSEMENT,
            "GET /api/{version}/tenant/loan-products" to ResourceKind.LOAN_PRODUCT,
            "GET /api/{version}/tenant/loan-products/{loan_product_id}/versions" to
                ResourceKind.LOAN_PRODUCT_VERSION,
            "GET /api/{version}/tenant/core-capital-figures" to ResourceKind.CORE_CAPITAL_FIGURE,
            "GET /api/{version}/deposits/bosa-accounts" to ResourceKind.BOSA_ACCOUNT,
            "GET /api/{version}/deposits/bosa-accounts/{bosa_account_id}/movements" to
                ResourceKind.BOSA_MOVEMENT,
            "GET /api/{version}/deposits/bosa-accounts/{bosa_account_id}/statement" to
                ResourceKind.BOSA_MOVEMENT,
            "GET /api/{version}/deposits/bosa-accounts/{bosa_account_id}/contribution-plans" to
                ResourceKind.BOSA_CONTRIBUTION_PLAN,
            "GET /api/{version}/deposits/bosa-accounts/{bosa_account_id}/holds" to
                ResourceKind.BOSA_HOLD,
            "GET /api/{version}/deposits/bosa-account-requests" to
                ResourceKind.BOSA_ACCOUNT_REQUEST,
            "GET /api/{version}/deposits/bosa-interest-declarations" to
                ResourceKind.BOSA_INTEREST_DECLARATION,
            "GET /api/{version}/deposits/bosa-interest-declarations" +
                "/{interest_declaration_id}/allocations" to ResourceKind.BOSA_ACCOUNT,
            "GET /api/{version}/deposits/savings-accounts" to ResourceKind.SAVINGS_ACCOUNT,
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}/movements" to
                ResourceKind.SAVINGS_MOVEMENT,
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}/statement" to
                ResourceKind.SAVINGS_MOVEMENT,
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}/holds" to
                ResourceKind.SAVINGS_HOLD,
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}/terms" to
                ResourceKind.SAVINGS_TERM,
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/standing-instructions" to ResourceKind.STANDING_INSTRUCTION,
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/standing-instructions/{standing_instruction_id}/runs" to
                ResourceKind.STANDING_INSTRUCTION_RUN,
            "GET /api/{version}/deposits/savings-withdrawals" to ResourceKind.SAVINGS_WITHDRAWAL,
            "GET /api/{version}/deposits/approvals" to ResourceKind.SAVINGS_ACCOUNT_REQUEST,
            "GET /api/{version}/deposits/unclaimed-savings" to ResourceKind.UNCLAIMED_CASE,
            "GET /api/{version}/deposits/bosa-refunds" to ResourceKind.BOSA_REFUND,
            "GET /api/{version}/deposits/savings-refunds" to ResourceKind.SAVINGS_REFUND,
            "GET /api/{version}/deposits/bosa-offsets" to ResourceKind.BOSA_OFFSET,
            "GET /api/{version}/deposits/savings-offsets" to ResourceKind.SAVINGS_OFFSET,
            "GET /api/{version}/deposits/savings-account-requests" to
                ResourceKind.SAVINGS_ACCOUNT_REQUEST,
            "GET /api/{version}/share-accounts" to ResourceKind.SHARE_ACCOUNT,
            "GET /api/{version}/share-accounts/{share_account_id}/movements" to
                ResourceKind.SHARE_MOVEMENT,
            "GET /api/{version}/share-accounts/{share_account_id}/statement" to
                ResourceKind.SHARE_MOVEMENT,
            "GET /api/{version}/share-reversals" to ResourceKind.SHARE_REVERSAL,
            "GET /api/{version}/share-transfers" to ResourceKind.SHARE_TRANSFER,
            "GET /api/{version}/share-openings/{opening_balance_batch_id}/lines" to
                ResourceKind.SHARE_ACCOUNT,
            "GET /api/{version}/share-openings/{opening_balance_batch_id}/totals" to
                ResourceKind.BRANCH,
            "GET /api/{version}/share-offsets" to ResourceKind.SHARE_OFFSET,
            "GET /api/{version}/dividend-declarations" to ResourceKind.DIVIDEND_DECLARATION,
            "GET /api/{version}/dividend-declarations/{dividend_declaration_id}/allocations" to
                ResourceKind.SHARE_ACCOUNT,
            "GET /api/{version}/tenant/memberships" to ResourceKind.MEMBERSHIP,
            "GET /api/{version}/tenant/roles" to ResourceKind.ROLE,
            "GET /api/{version}/tenant/users" to ResourceKind.USER,
            "GET /api/{version}/tenant/search" to null,
            "GET /api/{version}/accounting/fiscal-periods" to ResourceKind.FISCAL_PERIOD,
            "GET /api/{version}/accounting/fx-revaluations" to ResourceKind.FX_REVALUATION_RUN,
            "GET /api/{version}/accounting/control-accounts/{id}/reconciliation-runs" to
                ResourceKind.RECONCILIATION_RUN,
            "GET /api/{version}/accounting/fiscal-periods/{id}/close-requests" to
                ResourceKind.CLOSE_REQUEST,
            "GET /api/{version}/tenant/authority-limits" to ResourceKind.AUTHORITY_LIMIT,
            "GET /api/{version}/tenant/role-assignments" to ResourceKind.ROLE_ASSIGNMENT,
            "GET /api/{version}/tenant/branch-assignments" to ResourceKind.BRANCH_ASSIGNMENT,
            "GET /api/{version}/tenant/business-calendar/closures" to ResourceKind.CLOSURE,
            "GET /api/{version}/tenant/business-date/overrides" to
                ResourceKind.BUSINESS_DATE_OVERRIDE,
            "GET /api/{version}/tenant/maker-checker-switch-requests" to
                ResourceKind.SWITCH_REQUEST,
            // The change log's entities are the seeded pending authority limit (see
            // QUERY_PARAMETER_KIND_OVERRIDES).
            "GET /api/{version}/tenant/configuration-changes" to ResourceKind.AUTHORITY_LIMIT,
            // The list pages at 25 rows, so one seeded permission row need not be on the page;
            // every row names its role, which is B's own role here.
            "GET /api/{version}/tenant/roles/{role_id}/permissions" to ResourceKind.ROLE,
        )
}

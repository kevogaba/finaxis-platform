package com.finaxis.platform.segregation

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReplaceClassificationsRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RequestChartTemplateAdoptionRequest
import com.finaxis.platform.deposits.adapter.inbound.web.BosaInterestApiIntegrationTests
import com.finaxis.platform.deposits.adapter.inbound.web.DepositHoldApiIntegrationTests
import com.finaxis.platform.deposits.adapter.inbound.web.DepositProductApiIntegrationTests
import com.finaxis.platform.deposits.adapter.inbound.web.DepositTermApiIntegrationTests
import com.finaxis.platform.deposits.adapter.inbound.web.StandingInstructionApiIntegrationTests
import com.finaxis.platform.deposits.adapter.inbound.web.dto.CreateStandingInstructionRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PayWithdrawalNoticeRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PlaceTermRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.TermMaturityRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.TransferSavingsRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.WithdrawSavingsRequest
import com.finaxis.platform.deposits.application.account.DepositTransferServiceIntegrationTests
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestIntegrationTests
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE_OVERRIDE
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE_ADOPTION
import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE_LINE
import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.CORE_CAPITAL_FIGURE
import com.finaxis.platform.jooq.tables.references.DATA_SUBJECT_REQUEST
import com.finaxis.platform.jooq.tables.references.DAY_END_CARRY_FORWARD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_DISBURSEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_DOCUMENT
import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ACKNOWLEDGEMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_TEMPLATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.POSTING_RULE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_REVERSAL
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.ROLE_PERMISSION
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_OFFSET
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
import com.finaxis.platform.jooq.tables.references.SHARE_TRANSFER
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.STANDING_INSTRUCTION_RUN
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import com.finaxis.platform.jooq.tables.references.TELLER_APPROVAL
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.lending.adapter.inbound.web.LoanAcceptanceApiIntegrationTests
import com.finaxis.platform.lending.adapter.inbound.web.LoanOffsetApiIntegrationTests
import com.finaxis.platform.lending.adapter.inbound.web.LoanProductApiIntegrationTests
import com.finaxis.platform.lending.adapter.inbound.web.dto.AskLoanOffsetRequest
import com.finaxis.platform.member.adapter.inbound.web.MemberChangeReplacementApiIntegrationTests
import com.finaxis.platform.member.adapter.inbound.web.dto.ProposeMemberChangeRequest
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRemittanceApiIntegrationTests
import com.finaxis.platform.payments.adapter.inbound.web.PayoutApiIntegrationTests
import com.finaxis.platform.payments.adapter.inbound.web.ReceiptApiIntegrationTests
import com.finaxis.platform.payments.adapter.inbound.web.TreasuryTransferApiIntegrationTests

/** A raw request body: what `Content-Type` names and the text sent. */
data class RawBodySample(
    val contentType: String,
    val body: String,
)

/** A tenant resource the seeder creates once per tenant (decision K). */
enum class ResourceKind {
    ORGANISATION,
    BRANCH,
    USER,
    MEMBERSHIP,
    ROLE,
    ROLE_PERMISSION,
    ROLE_ASSIGNMENT,
    BRANCH_ASSIGNMENT,
    CLOSURE,
    SWITCH_REQUEST,

    /** A PENDING request to end the open business day although a check fails (#582). */
    BUSINESS_DATE_OVERRIDE,
    AUTHORITY_LIMIT,
    AUDIT_EVENT,

    /** A PENDING by-law version the tenant's administrator proposed (#534). */
    BYLAW_VERSION,

    /** The tenant's own message template (#536). */
    NOTIFICATION_TEMPLATE,

    /** A CSV statement profile that [SETTLEMENT_ACCOUNT] uses (#568). */
    FILE_PROFILE,

    /** A layout for a file of payouts, which a settlement account may name beside a statement's. */
    PAYOUT_FILE_PROFILE,

    /** The ACTIVE layout of a deduction schedule (#575). */
    CHECKOFF_FILE_PROFILE,

    /** A PENDING settlement account the tenant's administrator proposed (#568). */
    SETTLEMENT_ACCOUNT,

    /** A till that holds cash (#570). */
    TILL,

    /** The vault of the branch that till is in (#570). */
    VAULT,

    /** The administrator's OPEN session at that till (#570). */
    TILL_SESSION,

    /** A PENDING transfer from that till to the branch's vault (#570). */
    CASH_TRANSFER,

    /** A PENDING transfer from the branch's vault to [SETTLEMENT_ACCOUNT] (#576). */
    TREASURY_TRANSFER,

    /** A statement file that was read (#571). */
    STATEMENT_IMPORT,

    /** The one line of the seeded statement. */
    STATEMENT_LINE,

    /** A PENDING mobile-money account of [CHANGED_MEMBER], who is paid by bank already (#572). */
    MEMBER_PAYOUT_ACCOUNT,

    /** A payout that waits for that member, by bank (#572). */
    PAYOUT,

    /** A PENDING batch of payouts out of [SETTLEMENT_ACCOUNT] (#572). */
    PAYOUT_BATCH,

    /** A batch whose file was made and can be downloaded (#572). */
    EXPORTED_PAYOUT_BATCH,

    /** Money of [CHANGED_MEMBER] that came to [SETTLEMENT_ACCOUNT] and is held (#573). */
    RECEIPT,

    /** The PENDING request to undo it (#573). */
    RECEIPT_REVERSAL,

    /** A cheque of [CHANGED_MEMBER] that waits for the bank of [SETTLEMENT_ACCOUNT] (#580). */
    CHEQUE,

    /** Money that came to [SETTLEMENT_ACCOUNT] and nobody recognises (#577). */
    SUSPENSE_ITEM,

    /** The PENDING request to give it to [CHANGED_MEMBER] (#577). */
    SUSPENSE_RESOLUTION,

    /** The OPEN exception about [STATEMENT_LINE], which nothing in the books explains (#579). */
    RECONCILIATION_EXCEPTION,

    /** Why [RECONCILIATION_EXCEPTION] stays open for one business day (#582). */
    DAY_END_CARRY_FORWARD,

    /** The PENDING request to pay [PAYOUT] at [TILL_SESSION] above the teller's limit (#578). */
    TELLER_APPROVAL,

    /** The month of [EMPLOYER] whose deduction schedule is built (#575). */
    CHECKOFF_CYCLE,

    /** The month after it, OPEN (#575). */
    OPEN_CHECKOFF_CYCLE,

    /** The file its employer sent for [CHECKOFF_CYCLE], read and about to be paid (#581). */
    CHECKOFF_REMITTANCE,

    /** The one person in [CHECKOFF_REMITTANCE] (#581). */
    CHECKOFF_REMITTANCE_LINE,

    /** A share product the tenant's administrator created (#553). */
    SHARE_PRODUCT,

    /** The PENDING version of that product (#553). */
    SHARE_PRODUCT_VERSION,

    /** A member deposit product, which the BOSA routes alone serve (#587). */
    BOSA_PRODUCT,

    /** The PENDING version of that product (#587). */
    BOSA_PRODUCT_VERSION,

    /** An ordinary savings product, which the savings routes alone serve (#587). */
    SAVINGS_PRODUCT,

    /** The PENDING version of that product (#587). */
    SAVINGS_PRODUCT_VERSION,

    /** The member deposit account of [CHANGED_MEMBER], which holds something (#588). */
    BOSA_ACCOUNT,

    /** What moved [BOSA_ACCOUNT] (#588). */
    BOSA_MOVEMENT,

    /** What the member agreed to pay each month into [BOSA_ACCOUNT] (#588). */
    BOSA_CONTRIBUTION_PLAN,

    /** A legal hold on [BOSA_ACCOUNT] (#590). */
    BOSA_HOLD,

    /** A PENDING request to freeze [BOSA_ACCOUNT] (#588). */
    BOSA_ACCOUNT_REQUEST,

    /** The yearly interest declared on [BOSA_PRODUCT], with a minute and one share (#593). */
    BOSA_INTEREST_DECLARATION,

    /** The savings account of [CHANGED_MEMBER], which holds something (#588). */
    SAVINGS_ACCOUNT,

    /** Another one of theirs, on which a term runs, so that it can be ended early. */
    FIXED_SAVINGS_ACCOUNT,

    /** A day's interest of [SAVINGS_PRODUCT] in the head office (#592). */
    SAVINGS_INTEREST_RUN,

    /** What moved [SAVINGS_ACCOUNT] (#588). */
    SAVINGS_MOVEMENT,

    /** A legal hold on [SAVINGS_ACCOUNT] (#590). */
    SAVINGS_HOLD,

    /** A notice of a withdrawal from [SAVINGS_ACCOUNT] (#595). */
    SAVINGS_WITHDRAWAL,

    /** A term of [SAVINGS_ACCOUNT] that is over (#596). */
    SAVINGS_TERM,

    /** What the member asked to have done with [SAVINGS_ACCOUNT] each month (#597). */
    STANDING_INSTRUCTION,

    /** A due date of [STANDING_INSTRUCTION] on which nothing was due (#597). */
    STANDING_INSTRUCTION_RUN,

    /** The case of [SAVINGS_ACCOUNT] as unclaimed money, with a minute (#599). */
    UNCLAIMED_CASE,

    /** What [EXITING_MEMBER]'s exit sent from [BOSA_ACCOUNT] (#600). */
    BOSA_REFUND,

    /** What [EXITING_MEMBER]'s exit sent from [SAVINGS_ACCOUNT] (#600). */
    SAVINGS_REFUND,

    /** A PENDING request to pay a loan from [BOSA_ACCOUNT] (#600). */
    BOSA_OFFSET,

    /** A PENDING request to pay a loan from [SAVINGS_ACCOUNT] (#600). */
    SAVINGS_OFFSET,

    /** A PENDING request to freeze [SAVINGS_ACCOUNT] (#588). */
    SAVINGS_ACCOUNT_REQUEST,

    /** A PENDING version of a loan approval policy with one stage (#606). */
    LOAN_APPROVAL_POLICY,

    /** A loan product with a PENDING version (#605). */
    LOAN_PRODUCT,

    /** The PENDING version of [LOAN_PRODUCT] (#605). */
    LOAN_PRODUCT_VERSION,

    /** The PENDING entry of [CHANGED_MEMBER] in the insider register (#606). */
    LOAN_INSIDER,

    /** The draft of a loan application of [CHANGED_MEMBER] (#608). */
    LOAN_APPLICATION,

    /** Another application of that member, appraised and offered (#608). */
    OFFERED_LOAN_APPLICATION,

    /** One that is paid out in part (#610). */
    DISBURSED_LOAN_APPLICATION,

    /** A file of [LOAN_APPLICATION] (#608). */
    LOAN_DOCUMENT,

    /** An ACTIVE loan of [CHANGED_MEMBER] (#609). */
    LOAN,

    /** The payout of [LOAN] (#609). */
    LOAN_MOVEMENT,

    /** How the money of [LOAN] left (#610). */
    LOAN_DISBURSEMENT,

    /** A PENDING request to waive a penalty of [LOAN] (#614). */
    LOAN_WAIVER,

    /** An ACTIVE guarantee of [LOAN], given by [MEMBER] (#625). */
    GUARANTEE,

    /** That [LOAN] got another schedule once (#615). */
    LOAN_CHANGE,

    /** A PENDING core capital figure (#606). */
    CORE_CAPITAL_FIGURE,

    /** The share account of [CHANGED_MEMBER] in that product (#554). */
    SHARE_ACCOUNT,

    /** The empty share account of [DECEASED_MEMBER] in that product (#561). */
    DECEASED_SHARE_ACCOUNT,

    /** The contribution that opened [SHARE_ACCOUNT] (#554). */
    SHARE_MOVEMENT,

    /** The PENDING request to reverse that contribution (#554). */
    SHARE_REVERSAL,

    /** The PENDING request to give some of that account to another person (#556). */
    SHARE_TRANSFER,

    /** The PENDING request to pay a loan with some of that account (#558). */
    SHARE_OFFSET,

    /** A DRAFT dividend, computed once, that pays that account (#559). */
    DIVIDEND_DECLARATION,

    /** A DRAFT member the tenant's administrator captured (#532). */
    MEMBER,

    /** The member's current email identifier, with one check of it (#538). */
    MEMBER_IDENTIFIER,

    /**
     * A second DRAFT member, holding the seeded employment (#540): no other route's own-id
     * control changes it, so the employments control's `row_version` is still current.
     */
    EMPLOYED_MEMBER,

    /** An ACTIVE employer the tenant's administrator registered (#540). */
    EMPLOYER,

    /** A current identity scan of [MEMBER], held in the document store (#543). */
    MEMBER_DOCUMENT,

    /** A DRAFT group member whose one signatory is [MEMBER] (#541). */
    ENTITY_MEMBER,

    /** An access request of [MEMBER], with one consent of theirs (#542). */
    DATA_SUBJECT_REQUEST,

    /**
     * An ACTIVE member with a pending change proposed by the administrator (#545): no other
     * route writes to it, so the change and its file stay readable.
     */
    CHANGED_MEMBER,

    /** An ACTIVE member with no change, which the propose route's own-id control changes. */
    ADMITTED_MEMBER,

    /** The pending change of [CHANGED_MEMBER]. */
    MEMBER_CHANGE,

    /** An ACTIVE member with a due KYC review (#546). */
    REVIEWED_MEMBER,

    /** The due review of [REVIEWED_MEMBER]. */
    MEMBER_KYC_REVIEW,

    /** An ACTIVE member with a pending suspension (#547). */
    SUSPENDING_MEMBER,

    /** The pending status change of [SUSPENDING_MEMBER]. */
    MEMBER_STATUS_REQUEST,

    /** An EXITING member with an open exit (#547). */
    EXITING_MEMBER,

    /** The open exit of [EXITING_MEMBER]. */
    MEMBER_EXIT,

    /** An EXITING member whose death is recorded (#561). */
    DECEASED_MEMBER,

    /** An ACTIVE member with a request whose signed form waits (#548). */
    ACKNOWLEDGED_MEMBER,

    /** The pending request of [ACKNOWLEDGED_MEMBER]. */
    MEMBER_ACKNOWLEDGEMENT,

    /** A member import that waits for its decision (#549). */
    MEMBER_IMPORT,

    /** The identity scan proposed with [MEMBER_CHANGE]. */
    MEMBER_CHANGE_DOCUMENT,
    GL_ACCOUNT,

    /**
     * A DRAFT account its tenant's administrator created: the only account an amendment reaches the
     * parent check with (`ChartOfAccountsService.update`, review item 1c).
     */
    DRAFT_GL_ACCOUNT,

    /** The second account of the seeded journal and draft (`expense_account_id`). */
    EXPENSE_ACCOUNT,
    CONTROL_ACCOUNT,
    FISCAL_YEAR,
    FISCAL_PERIOD,
    CLOSE_REQUEST,
    POSTING_RULE,

    /**
     * The rule with no version: a create-version probe on a rule with a version in progress is
     * refused before its legs are read (`posting_rule_version_in_progress`), so the versions route
     * takes this rule and the other routes [POSTING_RULE], which has a version to show (review
     * item 6).
     */
    POSTING_RULE_WITHOUT_VERSION,
    POSTING_RULE_VERSION,
    MANUAL_JOURNAL,
    JOURNAL,
    RECONCILIATION_RUN,
    EXCHANGE_RATE,
    EXCHANGE_RATE_TOLERANCE,
    BALANCE_WATCH_THRESHOLD,
    FX_REVALUATION_RUN,

    /** A DRAFT opening-balance batch of its tenant's administrator, with one line (#520). */
    OPENING_BATCH,

    /** A DRAFT surplus appropriation of its tenant, with one line (#524). */
    SURPLUS_APPROPRIATION,

    /** A DRAFT account-role mapping set the administrator proposed (#518, ADR 0061 D2). */
    ACCOUNT_MAPPING_SET,

    /** A PENDING_APPROVAL chart-template adoption (#523); its template is global. */
    CHART_TEMPLATE_ADOPTION,

    /**
     * An APPROVED account-role mapping set, which the preview, submit and dry-run routes need to
     * reach their branch check (#519): the DRAFT one stops them at `mapping_set_not_approved`.
     */
    APPROVED_ACCOUNT_MAPPING_SET,

    /**
     * A DRAFT rule version of its own, that the submit route takes: a submission moves a version
     * out of DRAFT, so the submit probes must not share a version the other routes read.
     */
    SUBMITTABLE_POSTING_RULE_VERSION,
}

/** What a path variable names: a tenant resource, or a value that is not an identifier. */
sealed interface PathKind {
    /** A uuid of [kind] that the seeder plants for each tenant. */
    data class Resource(
        val kind: ResourceKind,
    ) : PathKind

    /**
     * A path variable the foreign-data oracle covers but no differential probe can replace: its
     * value is the seeded value [valueKey] names (`SegregationTenant.values`), probed as tenant A
     * against tenant B's value, and as B's own value by the positive control (review item 10).
     */
    data class NotAnId(
        val reason: String,
        val valueKey: String,
    ) : PathKind
}

/**
 * The hand-kept registries of the segregation suite (decision K). The build checks them for
 * completeness and staleness (`RouteInventoryRuleTests`); a new route needs no edit unless it
 * brings a new identifier, a new required parameter or a new body.
 */
object SegregationRegistry {
    /**
     * Path variables, keyed by `"<literal segment before the variable>/{var}"` first, then by
     * `"{var}"` alone.
     */
    val PATH_VARIABLE_KINDS: Map<String, PathKind> =
        mapOf(
            "gl-accounts/{id}" to resource(ResourceKind.GL_ACCOUNT),
            "control-accounts/{id}" to resource(ResourceKind.CONTROL_ACCOUNT),
            "exchange-rates/{id}" to resource(ResourceKind.EXCHANGE_RATE),
            "exchange-rate-tolerances/{id}" to resource(ResourceKind.EXCHANGE_RATE_TOLERANCE),
            "balance-watch-thresholds/{id}" to resource(ResourceKind.BALANCE_WATCH_THRESHOLD),
            "opening-balances/{id}" to resource(ResourceKind.OPENING_BATCH),
            "surplus-appropriations/{id}" to resource(ResourceKind.SURPLUS_APPROPRIATION),
            "account-mapping-sets/{id}" to resource(ResourceKind.ACCOUNT_MAPPING_SET),
            "chart-template-adoptions/{id}" to resource(ResourceKind.CHART_TEMPLATE_ADOPTION),
            "chart-templates/{id}" to
                notAnId("a chart template is global pack reference data", "chart_template_id"),
            "fiscal-years/{id}" to resource(ResourceKind.FISCAL_YEAR),
            "fiscal-periods/{id}" to resource(ResourceKind.FISCAL_PERIOD),
            "fiscal-period-close-requests/{id}" to resource(ResourceKind.CLOSE_REQUEST),
            "journals/{id}" to resource(ResourceKind.JOURNAL),
            "manual-journals/{id}" to resource(ResourceKind.MANUAL_JOURNAL),
            "posting-rules/{id}" to resource(ResourceKind.POSTING_RULE),
            "posting-rule-versions/{id}" to resource(ResourceKind.POSTING_RULE_VERSION),
            "reconciliation-runs/{id}" to resource(ResourceKind.RECONCILIATION_RUN),
            "fx-revaluations/{id}" to resource(ResourceKind.FX_REVALUATION_RUN),
            "role-assignments/{assignment_id}" to resource(ResourceKind.ROLE_ASSIGNMENT),
            "branch-assignments/{assignment_id}" to resource(ResourceKind.BRANCH_ASSIGNMENT),
            "{branch_id}" to resource(ResourceKind.BRANCH),
            "{membership_id}" to resource(ResourceKind.MEMBERSHIP),
            "{member_id}" to resource(ResourceKind.MEMBER),
            "{identifier_id}" to resource(ResourceKind.MEMBER_IDENTIFIER),
            "{change_id}" to resource(ResourceKind.MEMBER_CHANGE),
            "{review_id}" to resource(ResourceKind.MEMBER_KYC_REVIEW),
            "status-requests/{request_id}" to resource(ResourceKind.MEMBER_STATUS_REQUEST),
            "{exit_id}" to resource(ResourceKind.MEMBER_EXIT),
            "{acknowledgement_id}" to resource(ResourceKind.MEMBER_ACKNOWLEDGEMENT),
            "{import_id}" to resource(ResourceKind.MEMBER_IMPORT),
            "{employer_id}" to resource(ResourceKind.EMPLOYER),
            "data-subject-requests/{request_id}" to resource(ResourceKind.DATA_SUBJECT_REQUEST),
            "{document_id}" to resource(ResourceKind.MEMBER_DOCUMENT),
            "{document_type}" to
                notAnId("a document type is a catalogue name, not an id", "document_type"),
            "{user_id}" to resource(ResourceKind.USER),
            "{role_id}" to resource(ResourceKind.ROLE),
            "{role_permission_id}" to resource(ResourceKind.ROLE_PERMISSION),
            "{bylaw_version_id}" to resource(ResourceKind.BYLAW_VERSION),
            "{event_code}" to notAnId(TEMPLATE_REASON, "template_event_code"),
            "{channel}" to notAnId(TEMPLATE_REASON, "template_channel"),
            "{language}" to notAnId(TEMPLATE_REASON, "template_language"),
            "{file_profile_id}" to resource(ResourceKind.FILE_PROFILE),
            "{settlement_account_id}" to resource(ResourceKind.SETTLEMENT_ACCOUNT),
            "{till_id}" to resource(ResourceKind.TILL),
            "{till_session_id}" to resource(ResourceKind.TILL_SESSION),
            "{cash_transfer_id}" to resource(ResourceKind.CASH_TRANSFER),
            "{treasury_transfer_id}" to resource(ResourceKind.TREASURY_TRANSFER),
            "{statement_import_id}" to resource(ResourceKind.STATEMENT_IMPORT),
            "{payout_account_id}" to resource(ResourceKind.MEMBER_PAYOUT_ACCOUNT),
            "{payout_id}" to resource(ResourceKind.PAYOUT),
            "{payout_batch_id}" to resource(ResourceKind.PAYOUT_BATCH),
            "{receipt_id}" to resource(ResourceKind.RECEIPT),
            "{reversal_id}" to resource(ResourceKind.RECEIPT_REVERSAL),
            "{cheque_id}" to resource(ResourceKind.CHEQUE),
            "{suspense_item_id}" to resource(ResourceKind.SUSPENSE_ITEM),
            "{suspense_resolution_id}" to resource(ResourceKind.SUSPENSE_RESOLUTION),
            "{exception_id}" to resource(ResourceKind.RECONCILIATION_EXCEPTION),
            "{teller_approval_id}" to resource(ResourceKind.TELLER_APPROVAL),
            "{checkoff_cycle_id}" to resource(ResourceKind.CHECKOFF_CYCLE),
            "{checkoff_remittance_id}" to resource(ResourceKind.CHECKOFF_REMITTANCE),
            "{share_product_id}" to resource(ResourceKind.SHARE_PRODUCT),
            "{share_product_version_id}" to resource(ResourceKind.SHARE_PRODUCT_VERSION),
            "{bosa_product_id}" to resource(ResourceKind.BOSA_PRODUCT),
            "{bosa_product_version_id}" to resource(ResourceKind.BOSA_PRODUCT_VERSION),
            "{savings_product_id}" to resource(ResourceKind.SAVINGS_PRODUCT),
            "{savings_product_version_id}" to resource(ResourceKind.SAVINGS_PRODUCT_VERSION),
            "{bosa_account_id}" to resource(ResourceKind.BOSA_ACCOUNT),
            "{bosa_account_request_id}" to resource(ResourceKind.BOSA_ACCOUNT_REQUEST),
            "{interest_declaration_id}" to resource(ResourceKind.BOSA_INTEREST_DECLARATION),
            "{savings_account_id}" to resource(ResourceKind.SAVINGS_ACCOUNT),
            "{savings_withdrawal_id}" to resource(ResourceKind.SAVINGS_WITHDRAWAL),
            "{unclaimed_asset_case_id}" to resource(ResourceKind.UNCLAIMED_CASE),
            "{bosa_refund_id}" to resource(ResourceKind.BOSA_REFUND),
            "{savings_refund_id}" to resource(ResourceKind.SAVINGS_REFUND),
            "{bosa_offset_id}" to resource(ResourceKind.BOSA_OFFSET),
            "{savings_offset_id}" to resource(ResourceKind.SAVINGS_OFFSET),
            "{standing_instruction_id}" to resource(ResourceKind.STANDING_INSTRUCTION),
            "{savings_account_request_id}" to resource(ResourceKind.SAVINGS_ACCOUNT_REQUEST),
            "{loan_approval_policy_id}" to resource(ResourceKind.LOAN_APPROVAL_POLICY),
            "{loan_product_id}" to resource(ResourceKind.LOAN_PRODUCT),
            "{loan_product_version_id}" to resource(ResourceKind.LOAN_PRODUCT_VERSION),
            "{loan_insider_id}" to resource(ResourceKind.LOAN_INSIDER),
            "{loan_application_id}" to resource(ResourceKind.LOAN_APPLICATION),
            "{loan_document_id}" to resource(ResourceKind.LOAN_DOCUMENT),
            "{loan_id}" to resource(ResourceKind.LOAN),
            "{loan_waiver_id}" to resource(ResourceKind.LOAN_WAIVER),
            "{guarantee_id}" to resource(ResourceKind.GUARANTEE),
            "{offset_id}" to resource(ResourceKind.SAVINGS_OFFSET),
            "{core_capital_figure_id}" to resource(ResourceKind.CORE_CAPITAL_FIGURE),
            "{share_account_id}" to resource(ResourceKind.SHARE_ACCOUNT),
            "{share_movement_id}" to resource(ResourceKind.SHARE_MOVEMENT),
            "{share_reversal_id}" to resource(ResourceKind.SHARE_REVERSAL),
            "{share_transfer_id}" to resource(ResourceKind.SHARE_TRANSFER),
            "{opening_balance_batch_id}" to resource(ResourceKind.OPENING_BATCH),
            "{share_offset_id}" to resource(ResourceKind.SHARE_OFFSET),
            "{dividend_declaration_id}" to resource(ResourceKind.DIVIDEND_DECLARATION),
            "{closure_id}" to resource(ResourceKind.CLOSURE),
            "{override_id}" to resource(ResourceKind.BUSINESS_DATE_OVERRIDE),
            "{switch_request_id}" to resource(ResourceKind.SWITCH_REQUEST),
            "{limit_id}" to resource(ResourceKind.AUTHORITY_LIMIT),
            "{event_id}" to resource(ResourceKind.AUDIT_EVENT),
            "{key}" to notAnId(KEY_REASON, "setting_key"),
            "{entry_number}" to notAnId(ENTRY_NUMBER_REASON, "entry_number"),
            "{permission_id}" to notAnId(PERMISSION_REASON, "permission_id"),
            "{version_number}" to
                notAnId("a data key version is a small integer, not an id", "data_key_version"),
        )

    /**
     * Path variables a single route takes a different kind for, keyed `"<route key>|{var}"`, looked
     * up before [PATH_VARIABLE_KINDS]. The route's answer depends on the state of the named row, so
     * the route is probed against the row that reaches its check (review item 1c and item 6).
     */
    val PATH_VARIABLE_KIND_OVERRIDES: Map<String, PathKind> =
        MemberPathKinds.OVERRIDES + RoutePathKinds.OVERRIDES

    /**
     * Uuid query parameters, by wire name, to the resource they name. `entity_id` here is the GL
     * account of the audit routes, the only kind the audit probe covers; a route whose `entity_id`
     * names another kind has its own entry in [QUERY_PARAMETER_KIND_OVERRIDES], which wins.
     */
    val QUERY_PARAMETER_KINDS: Map<String, ResourceKind> =
        mapOf(
            "branch_id" to ResourceKind.BRANCH,
            "account_id" to ResourceKind.GL_ACCOUNT,
            "root_account_id" to ResourceKind.GL_ACCOUNT,
            "fiscal_period_id" to ResourceKind.FISCAL_PERIOD,
            "fiscal_year_id" to ResourceKind.FISCAL_YEAR,
            "role_id" to ResourceKind.ROLE,
            "user_id" to ResourceKind.USER,
            "subject_user_id" to ResourceKind.USER,
            "actor_id" to ResourceKind.USER,
            "entity_id" to ResourceKind.GL_ACCOUNT,
            "share_product_id" to ResourceKind.SHARE_PRODUCT,
            "bosa_product_id" to ResourceKind.BOSA_PRODUCT,
            "savings_product_id" to ResourceKind.SAVINGS_PRODUCT,
            "savings_account_id" to ResourceKind.SAVINGS_ACCOUNT,
            "settlement_account_id" to ResourceKind.SETTLEMENT_ACCOUNT,
            "payout_batch_id" to ResourceKind.PAYOUT_BATCH,
            "employer_id" to ResourceKind.EMPLOYER,
            "checkoff_cycle_id" to ResourceKind.CHECKOFF_CYCLE,
            "file_profile_id" to ResourceKind.CHECKOFF_FILE_PROFILE,
            "till_id" to ResourceKind.TILL,
            "receipt_id" to ResourceKind.RECEIPT,
        )

    /**
     * Route-specific uuid query parameters, keyed `"<route key>|<wire name>"`, looked up before
     * [QUERY_PARAMETER_KINDS]. The configuration change log (`ConfigurationChangeController`)
     * names entities of every kind, not only GL accounts, so its `entity_id` names the seeded
     * pending authority limit: the proposal writes a change-log row whose entity id is the limit's
     * id. (The business calendar closure is the alternative, `closureProposed` on
     * `BusinessCalendarChangeRecorder`.) Limit: the audit probe covers GL-account entities only,
     * so the log's other kinds are reached by the foreign-data oracle and the differential, not by
     * a positive control.
     */
    val QUERY_PARAMETER_KIND_OVERRIDES: Map<String, ResourceKind> =
        mapOf(
            // What a proposed file replaces is a document of the same member (#545).
            "POST /api/{version}/members/{member_id}/changes/{change_id}" +
                "/documents/{document_type}|replaces" to ResourceKind.MEMBER_DOCUMENT,
            // The seeded share account is the admitted member's (#554).
            "GET /api/{version}/share-accounts|member_id" to ResourceKind.CHANGED_MEMBER,
            // The seeded payout is the admitted member's (#572).
            "GET /api/{version}/payouts|member_id" to ResourceKind.CHANGED_MEMBER,
            // So is the seeded receipt (#573).
            "GET /api/{version}/receipts|member_id" to ResourceKind.CHANGED_MEMBER,
            // And the seeded cheque (#580).
            "GET /api/{version}/cheques|member_id" to ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/data-subject-requests|member_id" to ResourceKind.MEMBER,
            // And the seeded line of an employer's file (#581).
            "GET /api/{version}/checkoff-remittances/{checkoff_remittance_id}/lines|member_id" to
                ResourceKind.CHANGED_MEMBER,
            // And the seeded deposit and savings accounts (#588).
            "GET /api/{version}/deposits/bosa-accounts|member_id" to ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/deposits/savings-accounts|member_id" to
                ResourceKind.CHANGED_MEMBER,
            // And the seeded entry of the insider register (#606).
            "GET /api/{version}/loan-insiders|member_id" to ResourceKind.CHANGED_MEMBER,
            // And the seeded loan application (#608).
            "GET /api/{version}/loan-applications|member_id" to ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/loans|member_id" to ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/loans|loan_product_id" to ResourceKind.LOAN_PRODUCT,
            "GET /api/{version}/loans|loan_application_id" to ResourceKind.LOAN_APPLICATION,
            "GET /api/{version}/loan-waivers|loan_id" to ResourceKind.LOAN,
            // The seeded guarantee is one member's, for the loan of the other (#625).
            "GET /api/{version}/guarantees|guarantor_member_id" to ResourceKind.MEMBER,
            "GET /api/{version}/guarantees|borrower_member_id" to ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/guarantees|loan_application_id" to
                ResourceKind.DISBURSED_LOAN_APPLICATION,
            "GET /api/{version}/guarantees|loan_id" to ResourceKind.LOAN,
            // Who signs for that member's loan is a member too (#610).
            "POST /api/{version}/loan-applications/{loan_application_id}/acceptance|signed_by" to
                ResourceKind.CHANGED_MEMBER,
            // The listing resumes after a member (#560).
            "GET /api/{version}/share-buildup-arrears|cursor" to ResourceKind.CHANGED_MEMBER,
            "GET /api/{version}/deposits/bosa-contribution-arrears|cursor" to
                ResourceKind.CHANGED_MEMBER,
            "GET $CONFIGURATION_CHANGES_PATH|entity_id" to ResourceKind.AUTHORITY_LIMIT,
        )

    /** Required non-uuid query parameters, by wire name, to a sample value. */
    val QUERY_SAMPLES: Map<String, String> =
        mapOf(
            "as_of" to "{{TODAY}}",
            "from" to "{{TODAY}}",
            "to" to "{{TODAY}}",
            "occurred_from" to "{{TODAY_INSTANT}}",
            "q" to "{{B_MARKER}}",
            "language_code" to "en",
            // Any version: the upload's probes are refused at the member lookup before it.
            "row_version" to "0",
            // The seeded loan has its first schedule alone (#615).
            "amount" to "1000",
            // The seeded loan product takes one to twelve (#607).
            "instalments" to "12",
            "period_from" to "{{TODAY}}",
            "period_to" to "{{TODAY}}",
            // The seeded cheque is one a member paid with (#580).
            "direction" to "IN",
        )

    /**
     * Optional identifier query parameters a positive control keeps, because they choose the
     * report's scope rather than filter its rows: without a fiscal period or a date range the
     * report refuses with `accounting.report_scope_invalid`, which is no answer about segregation.
     */
    val CONTROL_SCOPE_PARAMETERS: Set<String> = setOf("fiscal_period_id")

    /**
     * Query parameters whose schema is an array or an object, by wire name, that a tenant route
     * may publish. Any other structured parameter fails the rule test: a new one must be listed
     * here with a reason, or be made a scalar.
     */
    val STRUCTURED_QUERY_PARAMETERS: Map<String, String> =
        mapOf(
            "flags" to
                "What an application raises, for the route of an approval policy: a closed set " +
                "of names, none of which names a record (#606).",
        )

    /** Request schema name to its JSON sample (see [SegregationBodySamples]). */
    val BODY_SAMPLES: Map<String, String> = SegregationBodySamples.BODY_SAMPLES

    /** The extra body samples of a route (see [SegregationBodySamples]). */
    val BODY_SAMPLE_VARIANTS: Map<String, List<String>> =
        SegregationBodySamples.BODY_SAMPLE_VARIANTS

    /**
     * The value a body sample's `row_version` takes, by request schema: the seeded row's version,
     * so an amend is not refused as stale before its lookup (review item 1). The sample carries
     * `0` as a placeholder; `ProbeRequestFactory` writes the owner's value.
     */
    val ROW_VERSION_VALUES: Map<String, String> = RowVersionSamples.VALUES

    /**
     * The body of a route that takes raw bytes rather than JSON, by route key: its media type and
     * a sample the route accepts, so a probe reaches the route's own checks.
     */
    val RAW_BODIES: Map<String, RawBodySample> =
        mapOf(
            "POST /api/{version}/members/{member_id}/documents/{document_type}" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/members/{member_id}/changes/{change_id}" +
                "/documents/{document_type}" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/documents/{document_type}" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/signed-form" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/member-imports" to RawBodySample("text/csv", "#probe\n"),
            "POST /api/{version}/dividend-declarations/{dividend_declaration_id}" +
                "/capital-evidence" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/deposits/bosa-interest-declarations/{interest_declaration_id}" +
                "/meeting-minute" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/deposits/unclaimed-savings/{unclaimed_asset_case_id}" +
                "/meeting-minute" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/tenant/settlement-accounts/{settlement_account_id}" +
                "/statement-imports" to
                RawBodySample("application/octet-stream", "probe"),
            "POST /api/{version}/checkoff-remittances" to
                RawBodySample("application/octet-stream", "probe"),
            "POST /api/{version}/loan-applications/{loan_application_id}" +
                "/documents/{document_type}" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
            "POST /api/{version}/loan-applications/{loan_application_id}/acceptance" to
                RawBodySample("application/pdf", "%PDF-1.7 probe"),
        )

    /**
     * Uuid fields of a request body that no sample of that schema carries, keyed
     * `"<schema>|<json path>"`, with the reason. The branch-scope fields are not listed: they are
     * sampled by variants (review item 2). The rule test requires every other uuid field of a
     * sampled body to be a placeholder in at least one of the schema's samples, and a listed
     * field to be absent from all of them (stale otherwise).
     */
    val BODY_UUID_PATHS_NOT_PROBED: Map<String, String> =
        mapOf(
            // A global pack line: no tenant owns it, so there is no B value to probe with. The
            // sample replaces with an empty set, which on B's account would delete B's seeded row
            // and be caught by the digest (#521).
            "ReplaceClassificationsRequest|classifications[].reporting_line_id" to
                "a reporting line is platform reference data keyed to the pack",
            "ReplaceClassificationsRequest|expected_reporting_line_ids[]" to
                "the same platform reference data; it is compared with the account's own lines",
            "RequestChartTemplateAdoptionRequest|chart_template_id" to
                "a chart template is platform reference data keyed to the pack",
            // The own-id control of a proposal needs values that differ from the member's: the
            // head office is the only active branch, and an individual takes no signatory. Both
            // lookups are proven on PUT /members/{member_id} and .../signatories, and another
            // tenant's branch at proposal by MemberChangeApiIntegrationTests.
            "ProposeMemberChangeRequest|home_branch_id" to
                "the head office is the only active branch a control could move from",
            "ProposeMemberChangeRequest|signatories.signatories[].member_id" to
                "an individual takes no signatory; the lookup is the signatory applier's",
            // A kept or amended entry is looked for among the locked member's own entries, never by
            // its id alone, so no other tenant's row can be read
            // (MemberChangeHeldEntryApiIntegrationTests names another tenant's).
            "ProposeMemberChangeRequest|kept_identifier_ids[]" to KEPT_ENTRY,
            "ProposeMemberChangeRequest|kept_related_party_ids[]" to KEPT_ENTRY,
            "ProposeMemberChangeRequest|amended_related_parties[].related_party_id" to KEPT_ENTRY,
            "ProposeMemberChangeRequest|kept_employment_ids[]" to KEPT_ENTRY,
            "ProposeMemberChangeRequest|amended_employments[].employment_id" to KEPT_ENTRY,
            "ProposeMemberChangeRequest|amended_employments[].employment.employer_id" to
                "looked up as employments[].employer_id is, which the sample probes",
            "AskLoanOffsetRequest|approving_officers[]" to
                "of shares only; LoanOffsetApiIntegrationTests refuses who is not of the staff",
            "TransferSavingsRequest|signed_by[]" to SIGNED_BY,
            "WithdrawSavingsRequest|signed_by[]" to SIGNED_BY,
            "PayWithdrawalNoticeRequest|signed_by[]" to SIGNED_BY,
            "PlaceTermRequest|maturity.signed_by[]" to SIGNED_BY,
            "TermMaturityRequest|signed_by[]" to SIGNED_BY,
            "CreateStandingInstructionRequest|target.signed_by[]" to SIGNED_BY,
        )

    /**
     * Platform routes a tenant token refuses with `400` before their gate, although a valid body
     * is sent (review item 3), keyed by route key, with the reason. Such a route is not proven:
     * the report counts it as gate-not-proven, never as refused. Empty while every platform route
     * has a valid sample.
     */
    val PLATFORM_ROUTES_REFUSED_BY_VALIDATION: Map<String, String> = emptyMap()

    private const val DEPOSIT_TERMS_WAIT =
        "the mapping set is read after the pack's product types and the switch to receipts, " +
            "which the suite does not set up; " +
            "DepositProductApiIntegrationTests refuses another tenant's mapping set"

    private const val NOT_A_TERM_DEPOSIT =
        "the other account is read once a term of a fixed or call deposit is known, which the " +
            "suite's ordinary savings account has none of; " +
            "DepositTermApiIntegrationTests refuses another tenant's account"

    private const val DEPOSIT_HOLD =
        "an unknown hold is refused as one that is not in force is; " +
            "DepositHoldApiIntegrationTests refuses another tenant's hold"

    private const val DEPOSIT_DESTINATION =
        "an unknown account is refused as one the money may not go to; " +
            "DepositTransferServiceIntegrationTests refuses another tenant's account"

    private const val SIGNED_BY =
        "an individual's account takes no signatory; the ids named are compared with the " +
            "member's own mandate and nothing is read by them"

    /**
     * Route key to the reason a probe pair is not exercised (decision L). Every other probe pair
     * is exercised (review item 1). Empty since #520's review: the opening-balance lines route's
     * account probe is now proven by sending every slot's foreign and unknown pairs first, which
     * change nothing, and then one own-id control per request shape (`TenantRouteProbe`). The map
     * stays, with its stale check (`ProbeEngine`), so a route that a later change leaves
     * unexercisable is listed with its reason and not silently passed.
     */
    val NOT_EXERCISED: Map<String, String> =
        mapOf(
            "POST /api/{version}/treasury-transfers/{treasury_transfer_id}/receive" to
                "a line is read once the transfer was sent, which the suite does not do; " +
                "TreasuryTransferApiIntegrationTests refuses another tenant's line",
            "POST /api/{version}/suspense-items/{suspense_item_id}/resolutions" to
                "an item takes one resolution at a time, and the member's probe asked for it; " +
                "CheckoffRemittanceApiIntegrationTests refuses another tenant's employer",
            "POST /api/{version}/members/{member_id}/changes/{change_id}" +
                "/documents/{document_type}" to
                "`replaces` is read after the change's row_version, which a probe cannot state; " +
                "MemberChangeReplacementApiIntegrationTests refuses another tenant's document",
            "POST /api/{version}/members/{member_id}/held-money/applications" to
                "the branch only says where money is held, so an unknown one holds none; " +
                "ReceiptApiIntegrationTests refuses another tenant's branch",
            "POST /api/{version}/members/{member_id}/held-money/payouts" to
                "the branch only says where money is held, so an unknown one holds none; " +
                "ReceiptApiIntegrationTests refuses another tenant's branch",
            "POST /api/{version}/payout-batches" to
                "the payouts are read after the posting rule of the account, which the suite " +
                "does not set up; PayoutApiIntegrationTests refuses another tenant's payout",
            "PUT /api/{version}/loan-openings/{opening_balance_batch_id}/lines" to
                "a loan is taken only under approved terms, which the suite does not seed; " +
                "LoanOpeningApiIntegrationTests refuses another tenant's member",
            "POST /api/{version}/checkoff-remittances" to
                "a layout of another tenant is refused as an inactive one is; " +
                "CheckoffRemittanceApiIntegrationTests refuses another tenant's layout",
            "POST /api/{version}/tenant/bosa-products/{bosa_product_id}/versions" to
                DEPOSIT_TERMS_WAIT,
            "POST /api/{version}/tenant/savings-products/{savings_product_id}/versions" to
                DEPOSIT_TERMS_WAIT,
            "POST /api/{version}/tenant/loan-products/{loan_product_id}/versions" to
                "terms are refused until the pack says what the law asks of a loan; " +
                "LoanProductApiIntegrationTests refuses another tenant's set and policy",
            "POST /api/{version}/loan-applications/{loan_application_id}/acceptance" to
                "who signed is read once an offer waits, which the seeder's draft has none of; " +
                "LoanAcceptanceApiIntegrationTests refuses another tenant's member",
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}/terms" to
                NOT_A_TERM_DEPOSIT,
            "PUT /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/running-term/maturity" to NOT_A_TERM_DEPOSIT,
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/running-term/call" to NOT_A_TERM_DEPOSIT,
            "POST /api/{version}/deposits/bosa-interest-declarations" to
                "the year and the appropriation are read once the product's terms are in force, " +
                "which the suite does not set up; BosaInterestApiIntegrationTests refuses " +
                "another tenant's year, DeclaredInterestIntegrationTests its appropriation",
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/standing-instructions" to
                "an account money can't go to is refused as an unknown one is; " +
                "StandingInstructionApiIntegrationTests refuses another tenant's account",
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/bosa-contributions" to DEPOSIT_DESTINATION,
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}/transfers" to
                DEPOSIT_DESTINATION,
            "POST /api/{version}/deposits/bosa-accounts/{bosa_account_id}/requests" to
                DEPOSIT_HOLD,
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}/requests" to
                DEPOSIT_HOLD,
        )

    /**
     * The routes whose branch or account refusal is a reference lookup only once an own-id control
     * proves it (review item 1b): the body's `ResourceKind` slot is refused with a generic
     * `invalid_operation` that carries no detail, so the same body with A's own id must answer
     * `2xx` first (`TenantRouteProbe.ownIdLookupProven`). A route whose control does not answer
     * `2xx` stays not exercised, and the report says so.
     */
    val OWN_ID_CONTROLLED_LOOKUPS: Map<String, Set<ResourceKind>> =
        mapOf(
            "PATCH /api/{version}/tenant/memberships/{membership_id}" to setOf(ResourceKind.BRANCH),
            // A home branch that is not the caller's is refused with the code a suspended branch of
            // the caller's also gets, so the own-id control proves the lookup (#532).
            "POST /api/{version}/members" to setOf(ResourceKind.BRANCH),
            "PUT /api/{version}/members/{member_id}" to setOf(ResourceKind.BRANCH),
            // An employer that is not the caller's is refused with the code an inactive employer
            // of the caller's also gets, so the own-id control proves the lookup (#540).
            "PUT /api/{version}/members/{member_id}/employments" to setOf(ResourceKind.EMPLOYER),
            "POST /api/{version}/members/{member_id}/changes" to setOf(ResourceKind.EMPLOYER),
            // Another tenant's signatory is refused with the code any ineligible one gets (#541).
            "PUT /api/{version}/members/{member_id}/signatories" to setOf(ResourceKind.MEMBER),
            // A branch-scoped assignment is refused with a generic conflict unless the user holds
            // an active assignment to the branch (`RoleManagementService.validateScope`).
            "POST /api/{version}/tenant/role-assignments" to setOf(ResourceKind.BRANCH),
            // A mapping's account is refused with a generic code unless it is the caller's own, so
            // the own-id control proves the account lookup of create and amend (`mappings[]`).
            "POST /api/{version}/accounting/account-mapping-sets" to setOf(ResourceKind.GL_ACCOUNT),
            "PATCH /api/{version}/accounting/account-mapping-sets/{id}" to
                setOf(ResourceKind.GL_ACCOUNT),
            // A line set is refused with one generic code per line (`opening_lines_invalid`) for
            // an account or a branch that is not the caller's, so one own-id control proves both
            // lookups: its whole body is A's own (#520).
            "PUT /api/{version}/accounting/opening-balances/{id}/lines" to
                setOf(ResourceKind.GL_ACCOUNT, ResourceKind.BRANCH),
            // A member who is not the caller's is refused as one who is leaving is (#557).
            "PUT /api/{version}/share-openings/{opening_balance_batch_id}/lines" to
                setOf(ResourceKind.CHANGED_MEMBER),
            "PUT /api/{version}/deposits/bosa-openings/{opening_balance_batch_id}/lines" to
                setOf(ResourceKind.CHANGED_MEMBER),
            "PUT /api/{version}/deposits/savings-openings/{opening_balance_batch_id}/lines" to
                setOf(ResourceKind.CHANGED_MEMBER),
            // A branch or a file profile that is not the caller's is refused as an inactive one of
            // the caller's is (#568).
            "POST /api/{version}/tenant/settlement-accounts" to
                setOf(
                    ResourceKind.BRANCH,
                    ResourceKind.FILE_PROFILE,
                    ResourceKind.PAYOUT_FILE_PROFILE,
                ),
            "PUT /api/{version}/tenant/settlement-accounts/{settlement_account_id}/settings" to
                setOf(ResourceKind.FILE_PROFILE, ResourceKind.PAYOUT_FILE_PROFILE),
            // A branch, or a till cash goes to, that is not the caller's is refused as an inactive
            // branch or a till of another currency is (#570).
            "POST /api/{version}/tills" to setOf(ResourceKind.BRANCH),
            "POST /api/{version}/cash-transfers" to setOf(ResourceKind.VAULT),
            // A payout that is not the caller's is refused as one that cannot be paid is (#572).
            "POST /api/{version}/payout-batches" to setOf(ResourceKind.PAYOUT),
            // A layout that is not the caller's is refused as one of another kind is (#575).
            "POST /api/{version}/checkoff-cycles/{checkoff_cycle_id}/schedule" to
                setOf(ResourceKind.CHECKOFF_FILE_PROFILE),
            // The seeded receipt is a member's, which is refused as another tenant's is (#581).
            "POST /api/{version}/checkoff-remittances/{checkoff_remittance_id}/submit" to
                setOf(ResourceKind.RECEIPT, ResourceKind.CHECKOFF_REMITTANCE_LINE),
            // A member or login that is not the caller's is refused as a draft member or a login
            // without access to the tenant is (#606).
            "POST /api/{version}/loan-insiders" to
                setOf(
                    ResourceKind.ADMITTED_MEMBER,
                    ResourceKind.CHANGED_MEMBER,
                    ResourceKind.USER,
                ),
        )

    /**
     * Every route outside the API that the MVC inventory holds, by key; the inventory must match it
     * exactly. Empty proves less than it seems: the inventory covers MVC handler mappings only. The
     * RFC 9728 `GET /.well-known/oauth-protected-resource` is served by a Spring Security filter,
     * and actuator endpoints are not production controllers, so neither can appear here. An empty
     * set says that no production controller sits outside `api/`, nothing about those two.
     */
    val INFRASTRUCTURE_ROUTES: Set<String> = emptySet()

    /** The five hand-probed auth routes, by key; the inventory must match it exactly. */
    val AUTH_ROUTES: Set<String> =
        setOf(
            "GET /api/{version}/auth/me",
            "GET /api/{version}/auth/organisations",
            "GET /api/{version}/auth/branches",
            "POST /api/{version}/auth/select-organisation",
            "POST /api/{version}/auth/select-branch",
        )

    /**
     * Tenant tables that seeding does not fill, by table name, with the reason. A listed table is
     * still digested (oracle 4), so a write into it by any route is caught even with no row of B's
     * to compare: the entries below are the transition logs, projections and evidence rows that
     * the seeder writes directly, without running the transition or job that writes them.
     */
    val UNSEEDED_TENANT_TABLES: Map<String, String> =
        mapOf(
            "loan_application_transition_log" to
                "written by a submission; the seeder's application is a draft",
            "loan_decision" to
                "written at a stage of a review; the seeder's application is a draft",
            "member_transition_log" to
                "written by the member lifecycle; the seeder creates members directly",
            "member_transition_reason" to
                "written by the member lifecycle; the seeder creates members directly",
            "member_exit_dropped_cancellation" to
                "written by refusing a cancellation; the seeder's exit has none waiting",
            "notification_dispatch" to
                "written by the message job, which the suite does not run",
            "business_date_history" to
                "written by the business-date advance; the seeder sets the date directly",
            "fiscal_period_transition_log" to
                "written by the period lifecycle; the seeder opens periods directly",
            "gl_account_transition_log" to
                "written by the GL account lifecycle; the seeder creates accounts directly",
            "manual_journal_transition_log" to
                "written by the manual journal lifecycle; the seeder posts no manual journal",
            "chart_template_adoption_transition_log" to
                "written by the adoption's decision or withdrawal; the seeder plants a " +
                "pending request, which writes no transition row",
            "opening_balance_batch_transition_log" to
                "written by the opening lifecycle's submit, decision and reversal; the seeder " +
                "plants a DRAFT batch, which writes no transition row",
            "surplus_appropriation_transition_log" to
                "written by the appropriation's submit, decision and reversal; the seeder " +
                "plants a DRAFT, which writes no transition row",
            "role_transition_log" to
                "written by the role lifecycle; the seeder creates roles directly",
            "user_account_transition_log" to
                "written by the user lifecycle; the seeder creates users directly",
            "user_organisation_membership_transition_log" to
                "written by the membership lifecycle; the seeder creates memberships directly",
            "membership_permission" to
                "direct per-membership overrides; the seeder grants through roles only",
            "identity_dispatch_log" to
                "written by the identity provisioning job, which the suite does not run",
            "fx_revaluation_line" to
                "written by a revaluation run's posting; the seeded run carries no lines",
            "gl_account_daily_balance" to
                "the projection built by the business-date advance; the seeder does not build it",
            "gl_account_daily_balance_rebuild" to
                "written by an operator rebuild of the projection, which the seeder never runs",
            "manual_journal_revision" to
                "written by a manual journal amendment; the seeder amends none",
            "api_idempotency_record" to
                "written by the idempotency filter on each mutation; the seeder writes through " +
                "the services, not the HTTP filter",
        )

    /** Tables the digest does not cover, by table name, with the reason (none: all digested). */
    val DIGEST_EXEMPT_TABLES: Map<String, String> = emptyMap()

    /**
     * Export, report and list routes whose positive control is mandatory (decision L), by route
     * key, to the kind of the seeded resource the response must name: one of B's ids of that kind
     * (not B's organisation id or code alone, review item 8). A null kind is the search, which
     * matches B's marker text instead.
     */
    val MUST_SHOW_TENANT_DATA: Map<String, ResourceKind?> = OwnDataReads.KINDS

    /**
     * Query parameters a positive control adds to one route's request, by route key, when the
     * route cannot show B's data without them: the search matches the marker text, which the
     * control must name for B's own rows to answer.
     */
    val CONTROL_QUERIES: Map<String, Map<String, String>> =
        mapOf(
            "GET /api/{version}/tenant/search" to mapOf("q" to "{{B_MARKER}}"),
            // The change log is newest first, 25 to a page, and the accounting probes write
            // their own rows before this control runs, so the seeded authority limit's change
            // can fall off page one. The control names that limit, as the search names B's marker.
            "GET /api/{version}/tenant/configuration-changes" to
                mapOf("entity_id" to "{{OWNER_ID:AUTHORITY_LIMIT}}"),
            // The administrator reads it and asked for what is seeded, which only `own` lists.
            "GET /api/{version}/payment-approvals" to mapOf("own" to "true"),
            "GET /api/{version}/deposits/approvals" to mapOf("own" to "true"),
            "GET /api/{version}/loan-approvals" to mapOf("own" to "true"),
            // The seeded loan owes less than the amount the calculator is asked about.
            "GET /api/{version}/loans/{loan_id}/repayment-outlook" to mapOf("amount" to "1"),
        )

    /**
     * The registry keys a path variable of [route] may be found under, most specific first: the
     * literal segment before the variable, then the variable alone.
     */
    fun pathLookupKeys(
        route: RouteInfo,
        variable: String,
    ): List<String> {
        val segments = route.pattern.removePrefix("/").split("/")
        val index = segments.indexOf("{$variable}")
        val literal = segments.getOrNull(index - 1)?.takeUnless { it.startsWith("{") }
        return listOfNotNull(literal?.let { "$it/{$variable}" }, "{$variable}")
    }

    /**
     * The kind of the uuid query parameter [name] of [route]: a route-specific override first
     * ([QUERY_PARAMETER_KIND_OVERRIDES]), then the bare name ([QUERY_PARAMETER_KINDS]).
     */
    fun queryParameterKind(
        route: RouteInfo,
        name: String,
    ): ResourceKind? {
        val override = QUERY_PARAMETER_KIND_OVERRIDES[overrideKey(route, name)]
        return override ?: QUERY_PARAMETER_KINDS[name]
    }

    /** The override key of query parameter [name] on [route]: `"<route key>|<name>"`. */
    fun overrideKey(
        route: RouteInfo,
        name: String,
    ): String = "${route.key}|$name"

    /** The first key of [pathLookupKeys] present in [PATH_VARIABLE_KINDS], if any. */
    fun resolvedPathKey(
        route: RouteInfo,
        variable: String,
    ): String? = pathLookupKeys(route, variable).firstOrNull { it in PATH_VARIABLE_KINDS }

    /** What [variable] of [route] names, if the registry knows it. */
    fun pathKind(
        route: RouteInfo,
        variable: String,
    ): PathKind? =
        PATH_VARIABLE_KIND_OVERRIDES[overrideKey(route, "{$variable}")]
            ?: resolvedPathKey(route, variable)?.let { PATH_VARIABLE_KINDS.getValue(it) }

    private const val CONFIGURATION_CHANGES_PATH = "/api/{version}/tenant/configuration-changes"
    private const val KEPT_ENTRY =
        "looked for among the member's own entries only, so another tenant's id is unknown"
    private const val KEY_REASON =
        "a catalogue setting key; the organisation is the caller's context"
    private const val TEMPLATE_REASON =
        "a catalogue name of the message template; the organisation is the caller's context"
    private const val ENTRY_NUMBER_REASON =
        "numbers repeat per tenant; the foreign-data oracle applies"
    private const val PERMISSION_REASON =
        "the permission catalogue is platform reference data"

    private fun resource(kind: ResourceKind): PathKind = PathKind.Resource(kind)

    private fun notAnId(
        reason: String,
        valueKey: String,
    ): PathKind = PathKind.NotAnId(reason, valueKey)
}

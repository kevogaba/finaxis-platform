package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.util.UUID

/** Where an application came from. Members who apply by themselves come with epic #911. */
enum class LoanApplicationOrigin {
    /** An officer wrote it down. */
    STAFF,
}

/** What an application asks for. */
enum class LoanApplicationKind {
    /** A loan of its own. */
    NEW,

    /** More money on a product the member has a loan of; the new loan pays the earlier one off. */
    TOP_UP,

    /** A loan on other terms that pays an earlier one off. */
    REFINANCE,

    /** Other instalments for a running loan. */
    RESCHEDULE,

    /** Other instalments for a running loan, with what is overdue added to its principal. */
    RESTRUCTURE,
    ;

    /** Whether it becomes a loan of its own that pays an earlier one off. */
    val replaces: Boolean get() = this == TOP_UP || this == REFINANCE

    /** Whether it gives a running loan another schedule and pays nothing out. */
    val reschedules: Boolean get() = this == RESCHEDULE || this == RESTRUCTURE
}

/** The running loan that an application of any kind but `NEW` is about (ADR 0069 N13). */
data class LoanChange(
    val kind: LoanApplicationKind,
    val loanId: UUID,
) {
    init {
        require(kind != LoanApplicationKind.NEW) { "A new loan changes none." }
    }

    /** What the approval policy goes by: the rules of a regulator ask who agreed to it. */
    val flag: LoanFlag
        get() =
            if (kind == LoanApplicationKind.TOP_UP) LoanFlag.TOP_UP else LoanFlag.RESTRUCTURE
}

/** Whether the applicant is married. */
enum class MaritalStatus {
    /** Never married. */
    SINGLE,

    /** Married. */
    MARRIED,

    /** Divorced or living apart. */
    DIVORCED,

    /** Their spouse died. */
    WIDOWED,
}

/** What the applicant owes somebody else. */
data class OtherLoan(
    val lender: String,
    val outstanding: BigDecimal,
    val monthlyInstalment: BigDecimal,
) {
    override fun toString(): String = "OtherLoan([redacted])"
}

/**
 * What the applicant earns, spends, owns and owes, in the society's currency. A null part was not
 * stated; an empty list of loans says that there are none. It is kept encrypted.
 */
data class ApplicantFinances(
    val maritalStatus: MaritalStatus? = null,
    val dependants: Int? = null,
    val monthlyIncome: BigDecimal? = null,
    /** What the employer takes off the pay, taxes included. */
    val monthlyDeductions: BigDecimal? = null,
    val monthlyExpenses: BigDecimal? = null,
    val assetsValue: BigDecimal? = null,
    val otherLoans: List<OtherLoan>? = null,
) {
    override fun toString(): String = "ApplicantFinances([redacted])"
}

/** What an application says, but for the applicant's finances. */
data class LoanRequest(
    val amount: BigDecimal,
    val instalments: Int,
    val purpose: String?,
    /** A code of the society's own list. */
    val economicSector: String?,
    /** Whether the applicant says that they are an insider, or related to one. */
    val insiderDeclared: Boolean?,
    /** Whether the applicant lets the society share and ask for credit information. */
    val creditConsent: Boolean?,
) {
    override fun toString(): String = "LoanRequest(instalments=$instalments)"
}

/** What the law of the market may ask an application to state, by the pack's name for it. */
enum class RequiredApplicationField(
    /** The field of the request that states it. */
    val field: String,
    private val stated: (LoanRequest, ApplicantFinances) -> Boolean,
) {
    /** What the money is for. */
    PURPOSE("purpose", { request, _ -> request.purpose != null }),

    /** The part of the economy the money goes to. */
    ECONOMIC_SECTOR("economic_sector", { request, _ -> request.economicSector != null }),

    /** Whether they are married. */
    MARITAL_STATUS("finances.marital_status", { _, of -> of.maritalStatus != null }),

    /** How many people live on their income. */
    DEPENDANTS("finances.dependants", { _, of -> of.dependants != null }),

    /** What they earn in a month. */
    INCOME("finances.monthly_income", { _, of -> of.monthlyIncome != null }),

    /** What is taken off their pay in a month. */
    DEDUCTIONS("finances.monthly_deductions", { _, of -> of.monthlyDeductions != null }),

    /** What they spend in a month. */
    EXPENSES("finances.monthly_expenses", { _, of -> of.monthlyExpenses != null }),

    /** What they own. */
    ASSETS("finances.assets_value", { _, of -> of.assetsValue != null }),

    /** What they owe others. */
    OTHER_LOANS("finances.other_loans", { _, of -> of.otherLoans != null }),
    ;

    /** Whether the application states it. */
    fun isStatedIn(
        request: LoanRequest,
        finances: ApplicantFinances,
    ): Boolean = stated(request, finances)
}

/** What kind of file is attached to an application, and in which state it is added. */
enum class LoanDocumentType(
    /** The state of the application in which staff add one; null for none yet. */
    val addedIn: LoanApplicationStatus?,
) {
    /** The form the applicant signed. */
    APPLICATION_FORM(LoanApplicationStatus.DRAFT),

    /** A payslip or a bank statement. */
    PROOF_OF_INCOME(LoanApplicationStatus.DRAFT),

    /** The employer's letter. */
    EMPLOYER_CONFIRMATION(LoanApplicationStatus.IN_REVIEW),

    /** The minute of the meeting that decided. */
    MINUTE(LoanApplicationStatus.IN_REVIEW),

    /** The agreement the applicant signed; its own act adds it (#610). */
    AGREEMENT(null),

    /** Anything else. */
    OTHER(LoanApplicationStatus.DRAFT),
}

/** The stages that a stored route may hold: the product's own and those of the policy. */
enum class RouteStageType(
    /** Whether the product asks for it, and not the policy. */
    val ofProduct: Boolean,
) {
    /** The employer confirms the pay. */
    EMPLOYER_CONFIRMATION(true),

    /** An officer checks the rules. */
    APPRAISAL(true),

    /** Guarantors or property are confirmed. */
    SECURITY_CONFIRMATION(true),

    /** Somebody recommends the application. */
    RECOMMENDATION(false),

    /** Officers decide, each up to their own limit. */
    APPROVAL(false),

    /** The credit committee decides. */
    COMMITTEE(false),

    /** The board decides. */
    BOARD(false),
    ;

    /** The permission a person needs to decide at the stage. */
    val permission: String
        get() =
            if (ofProduct) {
                LendingPermissions.LOAN_APPRAISE
            } else {
                LoanStageType.valueOf(name).permission
            }

    /** The types by where they come from. */
    companion object {
        /** The stage the product asks for as [stage]. */
        fun of(stage: ProductStage): RouteStageType = valueOf(stage.name)

        /** The stage the policy asks for as [type]. */
        fun of(type: LoanStageType): RouteStageType = valueOf(type.name)
    }
}

/** Where one stage of a route stands. */
enum class RouteStageStatus {
    /** An earlier stage is open. */
    WAITING,

    /** It is this stage's turn. */
    OPEN,

    /** Enough people agreed. */
    PASSED,

    /** It refused the application. */
    REJECTED,

    /** It sent the application back. */
    RETURNED,

    /** The application ended, or its route changed, before the stage was done. */
    SKIPPED,
}

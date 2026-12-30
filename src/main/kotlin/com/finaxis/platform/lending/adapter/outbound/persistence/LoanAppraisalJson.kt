package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.lending.domain.AppraisalCheck
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.AppraisalFinding
import com.finaxis.platform.lending.domain.AppraisalLimit
import com.finaxis.platform.lending.domain.LimitSource
import com.finaxis.platform.lending.domain.LoanAppraisal
import com.finaxis.platform.lending.domain.RunningLoans
import org.jooq.JSONB
import java.util.UUID

/**
 * The result of an appraisal as stored, and the figures it went by as the text that is encrypted.
 * The result names rules, limits and what passed, never a figure of the applicant.
 */
internal object LoanAppraisalJson {
    private const val APPRAISED_ON = "appraised_on"
    private const val BYLAWS = "bylaw_version_id"
    private const val PACK = "pack_version_id"
    private const val FINDINGS = "findings"
    private const val CHECK = "check"
    private const val LIMIT = "limit"
    private const val SOURCE = "source"
    private const val PASSED = "passed"
    private const val INCOME = "monthly_income"
    private const val DEDUCTIONS = "monthly_deductions"
    private const val OTHER_INSTALMENTS = "other_instalments"
    private const val DEPOSITS = "deposits"
    private const val SHARE_CAPITAL = "share_capital"
    private const val MEMBERSHIP_MONTHS = "membership_months"
    private const val CORE_CAPITAL = "core_capital"
    private const val LOANS = "loans"
    private const val OUTSTANDING = "outstanding"
    private const val INSTALMENTS = "monthly_instalments"
    private const val OF_PRODUCT = "of_product"
    private const val IN_DEFAULT = "in_default"

    /** What to store of [appraisal]. */
    fun encode(appraisal: LoanAppraisal): JSONB {
        val node =
            lendingJson
                .createObjectNode()
                .put(APPRAISED_ON, appraisal.appraisedOn.toString())
                .put(BYLAWS, appraisal.policyVersionId.toString())
                .put(PACK, appraisal.packVersionId.toString())
        val findings = node.putArray(FINDINGS)
        appraisal.findings.forEach {
            findings
                .addObject()
                .put(CHECK, it.asked.check.name)
                .put(SOURCE, it.asked.source.name)
                .put(PASSED, it.passed)
                .putIfStated(LIMIT, it.asked.limit)
        }
        return json(node)
    }

    /** The stored result. */
    fun decode(stored: JSONB): LoanAppraisal {
        val node = tree(stored)
        return LoanAppraisal(
            appraisedOn = node.date(APPRAISED_ON),
            policyVersionId = UUID.fromString(node.text(BYLAWS)),
            packVersionId = UUID.fromString(node.text(PACK)),
            findings =
                node.items(FINDINGS).map {
                    AppraisalFinding(
                        asked =
                            AppraisalLimit(
                                check = AppraisalCheck.valueOf(it.text(CHECK)),
                                limit = it.numberOrNull(LIMIT),
                                source = LimitSource.valueOf(it.text(SOURCE)),
                            ),
                        passed = it.flag(PASSED),
                    )
                },
        )
    }

    /** The text to encrypt. */
    fun encodeFigures(figures: AppraisalFigures): String {
        val node =
            lendingJson
                .createObjectNode()
                .putIfStated(INCOME, figures.monthlyIncome)
                .putNumber(DEDUCTIONS, figures.monthlyDeductions)
                .putNumber(OTHER_INSTALMENTS, figures.otherInstalments)
                .putNumber(DEPOSITS, figures.deposits)
                .putNumber(SHARE_CAPITAL, figures.shareCapital)
                .put(MEMBERSHIP_MONTHS, figures.membershipMonths)
                .putNumber(CORE_CAPITAL, figures.coreCapital)
        node
            .putObject(LOANS)
            .putNumber(OUTSTANDING, figures.loans.outstanding)
            .putNumber(INSTALMENTS, figures.loans.monthlyInstalments)
            .put(OF_PRODUCT, figures.loans.ofProduct)
            .put(IN_DEFAULT, figures.loans.inDefault)
        return lendingJson.writeValueAsString(node)
    }

    /** What the decrypted [text] says. */
    fun decodeFigures(text: String): AppraisalFigures {
        val node = lendingJson.readTree(text)
        val loans = checkNotNull(node.get(LOANS))
        return AppraisalFigures(
            monthlyIncome = node.numberOrNull(INCOME),
            monthlyDeductions = node.number(DEDUCTIONS),
            otherInstalments = node.number(OTHER_INSTALMENTS),
            deposits = node.number(DEPOSITS),
            shareCapital = node.number(SHARE_CAPITAL),
            membershipMonths = node.count(MEMBERSHIP_MONTHS),
            loans =
                RunningLoans(
                    outstanding = loans.number(OUTSTANDING),
                    monthlyInstalments = loans.number(INSTALMENTS),
                    ofProduct = loans.count(OF_PRODUCT),
                    inDefault = loans.flag(IN_DEFAULT),
                ),
            coreCapital = node.number(CORE_CAPITAL),
        )
    }
}

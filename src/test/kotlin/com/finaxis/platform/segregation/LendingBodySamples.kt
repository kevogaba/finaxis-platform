package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.lending.adapter.inbound.web.dto.AmendLoanApplicationRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.AskLoanOffsetRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.CreateLoanProductRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.DecideLoanRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.EndLoanInsiderRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingReasonRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanApplicationVersionRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanTermsDto
import com.finaxis.platform.lending.adapter.inbound.web.dto.PayOutLoanRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.ProposeCoreCapitalRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.ProposeLoanApprovalPolicyRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.ProposeLoanInsiderRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.RequestLoanWaiverRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.StartLoanApplicationRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.WithdrawLoanApplicationRequest

/** The lending request bodies of the segregation suite (#606), added to the main map. */
object LendingBodySamples {
    /** Request schema name to its JSON sample. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "ProposeLoanApprovalPolicyRequest" to
                """
                {
                  "code": "SEGREGATION",
                  "name": "Segregation",
                  "effective_from": "{{TODAY}}",
                  "stages": [
                    {"sequence": 1, "stage_type": "BOARD", "scope": "TENANT", "quorum": 1}
                  ]
                }
                """.trimIndent(),
            "CreateLoanProductRequest" to """{"code": "SEGREGATION", "name": "Segregation"}""",
            "LoanTermsDto" to
                """
                {
                  "effective_from": "{{TODAY}}",
                  "amount_min": "1000",
                  "amount_max": "50000",
                  "interest": {
                    "method": "REDUCING_ANNUITY",
                    "annual_rate": "12",
                    "late_interest": "ACTUAL_BALANCE",
                    "day_count": "ACTUAL_365"
                  },
                  "repayment": {
                    "frequency": "MONTHLY",
                    "instalments_min": 1,
                    "instalments_max": 12,
                    "rounding_step": "1",
                    "allocation_order": ["PENALTY", "FEE", "INTEREST", "PRINCIPAL"],
                    "prepayment_mode": "REDUCE_TERM"
                  },
                  "appraisal": {"rules": [], "route": ["APPRAISAL"]},
                  "offer": {"acceptance_methods": ["SIGNED_AGREEMENT"], "days": 30},
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}",
                  "approval_policy_id": "{{LOAN_APPROVAL_POLICY}}"
                }
                """.trimIndent(),
            "ProposeLoanInsiderRequest" to
                """
                {
                  "member_id": "{{ADMITTED_MEMBER}}",
                  "capacity": "RELATED",
                  "related_to_member_id": "{{CHANGED_MEMBER}}",
                  "relationship": "SPOUSE",
                  "user_account_id": "{{USER}}",
                  "effective_from": "{{TODAY}}"
                }
                """.trimIndent(),
            "StartLoanApplicationRequest" to
                """
                {
                  "member_id": "{{ADMITTED_MEMBER}}",
                  "loan_product_id": "{{LOAN_PRODUCT}}",
                  "answers": {"amount": "100.00", "instalments": 6},
                  "kind": "RESCHEDULE",
                  "changes_loan_id": "{{LOAN}}"
                }
                """.trimIndent(),
            "ApplyLoanChangeRequest" to """{"row_version": 0}""",
            "AmendLoanApplicationRequest" to
                """{"row_version": 0, "answers": {"amount": "200.00", "instalments": 6}}""",
            "LoanApplicationVersionRequest" to """{"row_version": 0}""",
            "DecideLoanRequest" to
                """{"row_version": 0, "outcome": "CONFIRM", "no_interest_declared": true}""",
            "PayOutLoanRequest" to """{"row_version": 0, "channel": "BANK"}""",
            "AskLoanOffsetRequest" to
                """
                {
                  "payer": "DEPOSITS",
                  "account_id": "{{SAVINGS_ACCOUNT}}",
                  "amount": "1.00",
                  "notice_given_on": "{{TODAY}}",
                  "reason": "Segregation"
                }
                """.trimIndent(),
            "RequestLoanWaiverRequest" to
                """{"kind": "FEE_WAIVER", "amount": "1.00", "reason": "Segregation"}""",
            "RequestGuaranteeRequest" to
                """{"guarantor_member_id": "{{MEMBER}}", "amount": "1.00"}""",
            "WithdrawLoanApplicationRequest" to
                """{"row_version": 0, "reason": "Segregation"}""",
            "EndLoanInsiderRequest" to """{"ends_on": "{{TODAY}}"}""",
            "ProposeCoreCapitalRequest" to
                """
                {"as_of": "{{TODAY}}", "amount": "1000.00", "source_note": "Segregation"}
                """.trimIndent(),
            "StateLoanOpeningLinesRequest" to
                """
                {
                  "lines": [
                    {
                      "member_id": "{{CHANGED_MEMBER}}",
                      "loan_product_id": "{{LOAN_PRODUCT}}",
                      "old_loan_number": "OLD-1",
                      "paid_out_on": "01-01-2020",
                      "original_principal": "100.00",
                      "principal": "50.00",
                      "annual_rate": "12",
                      "instalments_left": 1,
                      "next_due_on": "01-01-2099"
                    }
                  ]
                }
                """.trimIndent(),
            // It names members by number, so it carries no id to probe with.
            "ImportLoanOpeningsRequest" to """{"check_only": true, "csv": "SEG-UNKNOWN\n"}""",
            "LendingReasonRequest" to """{"reason": "Segregation"}""",
        )
}

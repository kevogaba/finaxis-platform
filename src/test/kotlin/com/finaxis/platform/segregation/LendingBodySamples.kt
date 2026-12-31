package com.finaxis.platform.segregation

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
                  "answers": {"amount": "100.00", "instalments": 6}
                }
                """.trimIndent(),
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
            "WithdrawLoanApplicationRequest" to
                """{"row_version": 0, "reason": "Segregation"}""",
            "EndLoanInsiderRequest" to """{"ends_on": "{{TODAY}}"}""",
            "ProposeCoreCapitalRequest" to
                """
                {"as_of": "{{TODAY}}", "amount": "1000.00", "source_note": "Segregation"}
                """.trimIndent(),
            "LendingReasonRequest" to """{"reason": "Segregation"}""",
        )
}

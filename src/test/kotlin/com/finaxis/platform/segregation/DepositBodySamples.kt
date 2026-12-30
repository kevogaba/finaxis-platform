package com.finaxis.platform.segregation

/** The deposit request bodies of the segregation suite (#587), added to the main map. */
object DepositBodySamples {
    /** Request schema name to its JSON sample. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateBosaProductRequest" to
                """{"code": "SEG_DEPOSITS", "name": "Segregation"}""",
            "CreateSavingsProductRequest" to
                """
                {"code": "SEG_SAVINGS", "name": "Segregation", "product_type": "ORDINARY"}
                """.trimIndent(),
            "ProposeBosaProductVersionRequest" to
                """
                {
                  "effective_from": "{{TODAY}}",
                  "day_count": "ACTUAL_365",
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "ProposeSavingsProductVersionRequest" to
                """
                {
                  "effective_from": "{{TODAY}}",
                  "day_count": "ACTUAL_365",
                  "interest_payment": "NONE",
                  "dormancy_months": 12,
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "OpenBosaAccountRequest" to
                """
                {
                  "member_id": "{{CHANGED_MEMBER}}",
                  "bosa_product_id": "{{BOSA_PRODUCT}}",
                  "monthly_amount": "500.00"
                }
                """.trimIndent(),
            "OpenSavingsAccountRequest" to
                """
                {
                  "member_id": "{{CHANGED_MEMBER}}",
                  "savings_product_id": "{{SAVINGS_PRODUCT}}"
                }
                """.trimIndent(),
            "WithdrawSavingsRequest" to """{"amount": "1.00", "channel": "CASH"}""",
            "GiveWithdrawalNoticeRequest" to """{"amount": "1.00"}""",
            "PayWithdrawalNoticeRequest" to """{"channel": "CASH"}""",
            "DeclareYearInterestRequest" to
                """
                {
                  "bosa_product_id": "{{BOSA_PRODUCT}}",
                  "fiscal_year_id": "{{FISCAL_YEAR}}",
                  "rate_percent": "7.5",
                  "appropriation_id": "{{SURPLUS_APPROPRIATION}}"
                }
                """.trimIndent(),
            "DeclareInterimInterestRequest" to
                """
                {
                  "bosa_product_id": "{{BOSA_PRODUCT}}",
                  "rate_percent": "4",
                  "effective_from": "{{TODAY}}"
                }
                """.trimIndent(),
            "InterestReasonRequest" to """{"reason": "Segregation"}""",
            "StateBosaOpeningLinesRequest" to
                """
                {
                  "lines": [
                    {
                      "member_id": "{{CHANGED_MEMBER}}",
                      "bosa_product_id": "{{BOSA_PRODUCT}}",
                      "amount": "100.00"
                    }
                  ]
                }
                """.trimIndent(),
            "StateSavingsOpeningLinesRequest" to
                """
                {
                  "lines": [
                    {
                      "member_id": "{{CHANGED_MEMBER}}",
                      "savings_product_id": "{{SAVINGS_PRODUCT}}",
                      "old_account_number": "OLD-1",
                      "amount": "100.00"
                    }
                  ]
                }
                """.trimIndent(),
            "BosaInterestRouteRequest" to """{"interest_route": "PAYABLE"}""",
            "AgreeContributionRequest" to
                """{"monthly_amount": "500.00", "effective_from": "01-01-2027"}""",
            "TransferSavingsRequest" to
                """{"to_savings_account_id": "{{SAVINGS_ACCOUNT}}", "amount": "1.00"}""",
            "PlaceTermRequest" to
                """
                {
                  "months": 1,
                  "maturity": {
                    "instruction": "TRANSFER",
                    "transfer_to_savings_account_id": "{{SAVINGS_ACCOUNT}}"
                  },
                  "funding": {
                    "from_savings_account_id": "{{SAVINGS_ACCOUNT}}",
                    "amount": "1.00"
                  }
                }
                """.trimIndent(),
            "CreateStandingInstructionRequest" to
                """
                {
                  "kind": "FIXED_AMOUNT",
                  "amount": "1.00",
                  "target": {"type": "DEPOSIT_ACCOUNT", "account_id": "{{BOSA_ACCOUNT}}"},
                  "frequency": "MONTHLY",
                  "starts_on": "01-01-2099"
                }
                """.trimIndent(),
            "PayObligationRequest" to """{"obligation": "LOAN", "amount": "1.00"}""",
            "TermMaturityRequest" to
                """
                {
                  "instruction": "TRANSFER",
                  "transfer_to_savings_account_id": "{{SAVINGS_ACCOUNT}}"
                }
                """.trimIndent(),
            "ContributeFromSavingsRequest" to
                """{"to_bosa_account_id": "{{BOSA_ACCOUNT}}", "amount": "1.00"}""",
            "SavingsAccountDetailsRequest" to """{"name": "Segregation"}""",
            "RequestDepositAccountActRequest" to
                """{"kind": "FREEZE", "reason": "Segregation"}""",
            "UnclaimedNoticeRequest" to """{"member_told_on": "{{TODAY}}"}""",
            "UnclaimedReasonRequest" to """{"reason": "Segregation"}""",
            "RejectDepositOffsetRequest" to """{"reason": "Segregation"}""",
            "UnclaimedReclaimRequest" to """{"external_reference": "SEG-1"}""",
            "DepositRequestReasonRequest" to """{"reason": "Segregation"}""",
            // It names members by number, so it carries no id to probe with.
            "ImportDepositOpeningsRequest" to """{"check_only": true, "csv": "SEG-UNKNOWN\n"}""",
            "DepositVersionReasonRequest" to """{"reason": "Segregation"}""",
        )
}

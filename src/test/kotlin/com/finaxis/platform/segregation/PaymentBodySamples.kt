package com.finaxis.platform.segregation

/** The payment request bodies of the segregation suite (#568, #570), added to the main map. */
object PaymentBodySamples {
    private const val HELD_MONEY =
        """{"branch_id": "{{BRANCH}}", "amount": "10.00", "reference": "SEG"}"""

    /** Request DTO simple name to its body template. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateFileProfileRequest" to
                """
                {
                  "code": "SEG_NEW",
                  "name": "Segregation",
                  "kind": "STATEMENT",
                  "format": "MT940"
                }
                """.trimIndent(),
            "ProposeSettlementAccountRequest" to
                """
                {
                  "code": "SEG_NEW",
                  "name": "Segregation",
                  "kind": "BANK",
                  "branch_id": "{{BRANCH}}",
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}",
                  "statement_profile_id": "{{FILE_PROFILE}}",
                  "payout_profile_id": "{{PAYOUT_FILE_PROFILE}}"
                }
                """.trimIndent(),
            "UpdateSettlementAccountRequest" to
                """
                {
                  "row_version": 0,
                  "name": "Segregation",
                  "statement_profile_id": "{{FILE_PROFILE}}",
                  "payout_profile_id": "{{PAYOUT_FILE_PROFILE}}",
                  "statement_expected": false
                }
                """.trimIndent(),
            "CreateTillRequest" to
                """
                {
                  "branch_id": "{{BRANCH}}",
                  "code": "SEG_NEW",
                  "name": "Segregation",
                  "kind": "TILL",
                  "cash_limit": "1000.00"
                }
                """.trimIndent(),
            "UpdateTillRequest" to
                """
                {
                  "row_version": 0,
                  "name": "Segregation",
                  "cash_limit": "1000.00"
                }
                """.trimIndent(),
            "CountTillRequest" to """{"denominations": [{"value": "100", "count": 1}]}""",
            "CashReasonRequest" to """{"reason": "Segregation"}""",
            "RequestCashTransferRequest" to
                """
                {
                  "from_till_id": "{{TILL}}",
                  "to_till_id": "{{VAULT}}",
                  "amount": "10.00"
                }
                """.trimIndent(),
            "ReceiveCashTransferRequest" to """{"counted_amount": "10.00"}""",
            "RequestTreasuryTransferRequest" to
                """
                {
                  "from_till_id": "{{TILL}}",
                  "to_settlement_account_id": "{{SETTLEMENT_ACCOUNT}}",
                  "amount": "10.00",
                  "expected_on": "01-01-2099"
                }
                """.trimIndent(),
            "SendTreasuryTransferRequest" to """{"external_reference": "SEG"}""",
            "ReceiveTreasuryTransferRequest" to """{"statement_line_id": "{{STATEMENT_LINE}}"}""",
            "SettlementAccountReasonRequest" to """{"reason": "Segregation"}""",
            "ProposePayoutAccountRequest" to
                """
                {
                  "channel": "BANK",
                  "holder_name": "Segregation",
                  "account": "0110234567",
                  "bank_code": "01"
                }
                """.trimIndent(),
            "PayoutReasonRequest" to """{"reason": "Segregation"}""",
            "ChoosePayoutChannelRequest" to """{"channel": "CASH", "row_version": 0}""",
            "ConfirmPayoutRequest" to """{"external_reference": "SEG"}""",
            "FailPayoutRequest" to """{"failure_code": "REJECTED"}""",
            "PreparePayoutBatchRequest" to
                """
                {
                  "settlement_account_id": "{{SETTLEMENT_ACCOUNT}}",
                  "payout_ids": ["{{PAYOUT}}"]
                }
                """.trimIndent(),
            "RecordReceiptRequest" to
                """
                {
                  "settlement_account_id": "{{SETTLEMENT_ACCOUNT}}",
                  "member_id": "{{CHANGED_MEMBER}}",
                  "amount": "10.00",
                  "reference": "SEG-NEW"
                }
                """.trimIndent(),
            "ReceiveChequeRequest" to
                """
                {
                  "clearing_account_id": "{{SETTLEMENT_ACCOUNT}}",
                  "bank_account_id": "{{SETTLEMENT_ACCOUNT}}",
                  "member_id": "{{CHANGED_MEMBER}}",
                  "amount": "10.00",
                  "cheque_number": "1",
                  "bank_code": "01",
                  "cheque_date": "01-01-2026"
                }
                """.trimIndent(),
            "DrawChequeRequest" to
                """{"settlement_account_id": "{{SETTLEMENT_ACCOUNT}}", "cheque_number": "1"}""",
            "BounceChequeRequest" to """{"reason": "OTHER"}""",
            "ReceiptReasonRequest" to """{"reason": "Segregation"}""",
            "ResolveSuspenseRequest" to
                """
                {"kind": "IDENTIFY", "member_id": "{{CHANGED_MEMBER}}", "reason": "Segregation"}
                """.trimIndent(),
            "TakeCashRequest" to
                """
                {
                    "member_id": "{{CHANGED_MEMBER}}", "amount": "1", "reference": "SEG",
                    "teller_approval_id": "{{TELLER_APPROVAL}}"
                }
                """.trimIndent(),
            "PayCashRequest" to
                """
                {
                    "payout_id": "{{PAYOUT}}",
                    "teller_approval_id": "{{TELLER_APPROVAL}}"
                }
                """.trimIndent(),
            "RequestTellerApprovalRequest" to
                """
                {"operation": "PAYOUT", "payout_id": "{{PAYOUT}}"}
                """.trimIndent(),
            "ResolveExceptionRequest" to
                """
                {
                  "resolution": "MATCHED",
                  "record": {"kind": "RECEIPT", "record_id": "{{RECEIPT}}"},
                  "note": "Segregation"
                }
                """.trimIndent(),
            "CarryForwardRequest" to
                """
                {
                  "reconciliation_exception_id": "{{RECONCILIATION_EXCEPTION}}",
                  "reason": "Segregation"
                }
                """.trimIndent(),
            "TellerReasonRequest" to """{"reason": "Segregation"}""",
            "OpenCheckoffCycleRequest" to
                """{"employer_id": "{{EMPLOYER}}", "period": "01-01-2099"}""",
            "RequestCheckoffScheduleRequest" to
                """{"schedule_profile_id": "{{CHECKOFF_FILE_PROFILE}}"}""",
            "SubmitRemittanceRequest" to
                """
                {
                  "receipt_id": "{{RECEIPT}}",
                  "unpaid": [{"line_id": "{{CHECKOFF_REMITTANCE_LINE}}", "amount": "1.00"}]
                }
                """.trimIndent(),
            "RemittanceReasonRequest" to """{"reason": "Segregation"}""",
            "ApplyHeldMoneyRequest" to HELD_MONEY,
            "PayHeldMoneyBackRequest" to HELD_MONEY,
        )
}

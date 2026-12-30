package com.finaxis.platform.segregation

/**
 * The request bodies the segregation probes send (#514, decision K, review items 1 and 3): one
 * sample per request schema, its uuid fields as `"{{KIND}}"` placeholders, and the extra samples a
 * route with two subjects needs. [SegregationRegistry] exposes them; the rule test checks them
 * against the OpenAPI document.
 */
object SegregationBodySamples {
    /**
     * Request schema name to a JSON template whose uuid fields are `"{{KIND}}"` placeholders. A
     * template is the body a probe sends; a route with a required body and no template answers
     * `400` `validation_failed` to both halves of a probe pair, which is not exercised. The branch
     * mutations below carry the required reason and no identifier, so their path probe is the
     * only one that varies.
     */
    val BODY_SAMPLES: Map<String, String> =
        mapOf(
            "UpdateBranchRequest" to
                """
                {
                  "branch_name": "Segregation probe branch",
                  "parent_branch_id": "{{BRANCH}}"
                }
                """.trimIndent(),
            "ReturnBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "SuspendBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "CloseBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "DiscardBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "UpdateGlAccountRequest" to
                """
                {
                  "name": "Segregation probe account",
                  "parent_account_id": "{{EXPENSE_ACCOUNT}}"
                }
                """.trimIndent(),
            "AmendManualJournalRequest" to
                """
                {
                  "row_version": 0,
                  "title": "Segregation probe title",
                  "narrative": "Segregation probe narrative",
                  "branch_id": "{{BRANCH}}",
                  "transaction_date": "01-01-2000",
                  "value_date": "01-01-2000",
                  "posting_date": "01-01-2000",
                  "lines": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    }
                  ]
                }
                """.trimIndent(),
            "AmendPostingRuleVersionRequest" to
                """
                {
                  "row_version": 0,
                  "description": "Segregation probe description",
                  "legs": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    }
                  ]
                }
                """.trimIndent(),
            "UpdateMembershipRequest" to
                """
                {
                  "membership_type": "STAFF",
                  "primary_branch_id": "{{BRANCH}}"
                }
                """.trimIndent(),
            "UpdateRoleRequest" to
                """
                {
                  "role_name": "Segregation probe role"
                }
                """.trimIndent(),
            "BalanceWatchReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            // The template id is global reference data, so no tenant's id can stand in it.
            "RequestChartTemplateAdoptionRequest" to """{"language_code": "en"}""",
            "ChartTemplateAdoptionReasonRequest" to
                """{"reason": "Segregation probe reason."}""",
            "CreateAccountMappingSetRequest" to
                """
                {
                  "code": "SEGREGATION-PROBE",
                  "name": "Segregation probe mapping set",
                  "mappings": [
                    {
                      "account_role": "CASH",
                      "account_id": "{{GL_ACCOUNT}}"
                    }
                  ]
                }
                """.trimIndent(),
            "AmendAccountMappingSetRequest" to
                """
                {
                  "row_version": 0,
                  "name": "Segregation probe mapping set",
                  "description": "Segregation probe description"
                }
                """.trimIndent(),
            "AccountMappingReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReplaceClassificationsRequest" to
                """
                {
                  "classifications": []
                }
                """.trimIndent(),
            "RunReconciliationRequest" to
                """
                {
                  "as_of_date": "01-01-2000",
                  "branch_id": "{{BRANCH}}"
                }
                """.trimIndent(),
            "ExchangeRateReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ApproveExchangeRatesRequest" to """{"rate_ids": ["{{EXCHANGE_RATE}}"]}""",
            "RejectExchangeRatesRequest" to
                """
                {
                  "rate_ids": ["{{EXCHANGE_RATE}}"],
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "FiscalPeriodReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "FiscalPeriodCloseActRequest" to
                """
                {
                  "reason": "Segregation probe reason.",
                  "close_before_period_end": false
                }
                """.trimIndent(),
            "AddFiscalPeriodRequest" to
                """
                {
                  "name": "Segregation probe period",
                  "start_date": "01-01-2000",
                  "end_date": "31-01-2000"
                }
                """.trimIndent(),
            "RunFxRevaluationRequest" to
                """
                {
                  "fiscal_period_id": "{{FISCAL_PERIOD}}"
                }
                """.trimIndent(),
            "CreateGlAccountRequest" to
                """
                {
                  "code": "9999",
                  "name": "Segregation probe account",
                  "account_class": "ASSET",
                  "usage": "POSTABLE",
                  "parent_account_id": "{{GL_ACCOUNT}}"
                }
                """.trimIndent(),
            "GlAccountTransitionRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReverseJournalRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "CreateManualJournalRequest" to
                """
                {
                  "title": "Segregation probe title",
                  "narrative": "Segregation probe narrative",
                  "branch_id": "{{BRANCH}}",
                  "transaction_date": "01-01-2000",
                  "value_date": "01-01-2000",
                  "posting_date": "01-01-2000",
                  "lines": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    }
                  ]
                }
                """.trimIndent(),
            "ManualJournalTransitionRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "PostingRuleTransitionRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "PostingRuleDryRunRequest" to
                """
                {
                  "event_code": "SEGREGATION_PROBE",
                  "posting_date": "{{TODAY}}",
                  "facts": [
                    {
                      "code": "PRINCIPAL",
                      "amount": "1.00",
                      "currency_code": "KES",
                      "branch_id": "{{BRANCH}}"
                    }
                  ],
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "PreviewPostingRuleVersionRequest" to
                """
                {
                  "facts": [
                    {
                      "code": "PRINCIPAL",
                      "amount": "1.00",
                      "currency_code": "KES",
                      "branch_id": "{{BRANCH}}"
                    }
                  ],
                  "mode": "STRICT",
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "RetirePostingRuleVersionRequest" to
                """
                {
                  "reason": "Segregation probe reason.",
                  "effective_to": "31-12-2099"
                }
                """.trimIndent(),
            "SubmitPostingRuleVersionRequest" to
                """
                {
                  "preview_facts": [
                    {
                      "code": "PRINCIPAL",
                      "amount": "1.00",
                      "currency_code": "KES",
                      "branch_id": "{{BRANCH}}"
                    }
                  ],
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "CreatePostingRuleVersionRequest" to
                """
                {
                  "effective_from": "01-01-2099",
                  "description": "Segregation probe version",
                  "legs": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    }
                  ]
                }
                """.trimIndent(),
            "ResolveReconciliationRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "CreateBranchRequest" to
                """
                {
                  "branch_code": "SEG-PROBE",
                  "branch_name": "Segregation probe branch",
                  "branch_type": "HEAD_OFFICE",
                  "parent_branch_id": "{{BRANCH}}",
                  "timezone": "Africa/Nairobi"
                }
                """.trimIndent(),
            "ActivateBranchRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReactivateBranchRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "SubmitBranchRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ProposeAuthorityLimitRequest" to
                """
                {
                  "subject_type": "ROLE",
                  "role_id": "{{ROLE}}",
                  "operation_class": "JOURNAL_APPROVE",
                  "currency_code": "KES",
                  "max_amount": "1000.000000",
                  "effective_from": "01-01-2000",
                  "effective_to": "31-12-2099"
                }
                """.trimIndent(),
            "AuthorityLimitReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "AssignBranchRequest" to
                """
                {
                  "user_id": "{{USER}}",
                  "branch_id": "{{BRANCH}}",
                  "assignment_type": "VIEW"
                }
                """.trimIndent(),
            "ProposeClosureRequest" to
                """
                {
                  "branch_id": "{{BRANCH}}",
                  "closure_date": "01-01-2099",
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ProposeSwitchOffRequest" to
                """
                {
                  "setting": "require_maker_checker_for_segregation_probe",
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "RequestEndOfDayOverrideRequest" to """{"reason": "Segregation probe reason."}""",
            "RejectEndOfDayOverrideRequest" to """{"reason": "Segregation probe reason."}""",
            "RejectSwitchOffRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ClosureReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ActivateMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "SuspendMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReactivateMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "RevokeMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "AssignRoleRequest" to
                """
                {
                  "user_id": "{{USER}}",
                  "role_id": "{{ROLE}}",
                  "scope_type": "TENANT"
                }
                """.trimIndent(),
            "AssignPermissionRequest" to
                """
                {
                  "permission_code": "branch.view"
                }
                """.trimIndent(),
            "InviteUserRequest" to
                """
                {
                  "email": "segregation.probe@example.com",
                  "username": "segregation-probe",
                  "display_name": "Segregation probe",
                  "membership_type": "STAFF",
                  "primary_branch_id": "{{BRANCH}}",
                  "branch_assignments": [
                    {
                      "branch_id": "{{BRANCH}}",
                      "assignment_type": "VIEW"
                    }
                  ],
                  "role_assignments": [
                    {
                      "role_id": "{{ROLE}}",
                      "scope_type": "TENANT"
                    }
                  ]
                }
                """.trimIndent(),
        ) + PlatformBodySamples.BODY_SAMPLES + OpeningBodySamples.SAMPLES +
            AppropriationBodySamples.SAMPLES + BylawBodySamples.SAMPLES +
            NotificationBodySamples.SAMPLES + MemberBodySamples.BODY_SAMPLES +
            ShareBodySamples.SAMPLES + PaymentBodySamples.SAMPLES + DepositBodySamples.SAMPLES +
            LendingBodySamples.SAMPLES

    /**
     * A second request body for a route whose schema names more than one subject (review item 1):
     * `ProposeAuthorityLimitRequest` takes a role or a user, never both, so the user subject is
     * sampled here and the role subject by [BODY_SAMPLES]. Each template is probed as a shape of
     * its own route, and the route's path and query probes are made once, with the first.
     */
    val BODY_SAMPLE_VARIANTS: Map<String, List<String>> =
        mapOf(
            // Money comes from a member or from an employer (#581).
            "POST /api/{version}/receipts" to
                listOf(
                    """
                    {
                      "settlement_account_id": "{{SETTLEMENT_ACCOUNT}}",
                      "employer_id": "{{EMPLOYER}}",
                      "amount": "10.00",
                      "reference": "SEG-EMPLOYER"
                    }
                    """.trimIndent(),
                ),
            // A release names the hold it ends (#590).
            "POST /api/{version}/deposits/bosa-accounts/{bosa_account_id}/requests" to
                listOf(releaseHold("BOSA_HOLD")),
            "POST /api/{version}/deposits/savings-accounts/{savings_account_id}/requests" to
                listOf(releaseHold("SAVINGS_HOLD")),
            "POST /api/{version}/suspense-items/{suspense_item_id}/resolutions" to
                listOf(
                    """
                    {"kind": "EMPLOYER", "employer_id": "{{EMPLOYER}}", "reason": "Segregation"}
                    """.trimIndent(),
                ),
            // The amend's mappings name an account: the account is B's in the probe, so the account
            // lookup of an amend is probed. The name-only sample stays the primary shape.
            ACCOUNT_MAPPING_AMEND_ROUTE to
                listOf(
                    """
                    {
                      "row_version": 0,
                      "mappings": [
                        {
                          "account_role": "CASH",
                          "account_id": "{{GL_ACCOUNT}}"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            // An exception is explained by a record of the books, or by a journal (#579).
            "POST /api/{version}/reconciliation-exceptions/{exception_id}/resolve" to
                listOf(
                    """
                    {
                      "resolution": "JOURNAL_POSTED",
                      "journal_id": "{{JOURNAL}}",
                      "note": "Segregation"
                    }
                    """.trimIndent(),
                ),
            // A statement, unidentified money or an exception stays open over the end of a day
            // (#582).
            "POST /api/{version}/day-end-carry-forwards" to
                listOf(
                    """{"suspense_item_id": "{{SUSPENSE_ITEM}}", "reason": "Segregation"}""",
                    """{"settlement_account_id": "{{SETTLEMENT_ACCOUNT}}", "reason": "Seg"}""",
                ),
            // A teller asks for a payout, or for a receipt from a member (#578).
            "POST /api/{version}/till-sessions/{till_session_id}/teller-approvals" to
                listOf(
                    """
                    {
                      "operation": "RECEIPT",
                      "member_id": "{{CHANGED_MEMBER}}",
                      "amount": "10.00"
                    }
                    """.trimIndent(),
                ),
            // Money may also leave an account for a vault (#576).
            "POST /api/{version}/treasury-transfers" to
                listOf(
                    """
                    {
                      "from_settlement_account_id": "{{SETTLEMENT_ACCOUNT}}",
                      "to_till_id": "{{TILL}}",
                      "amount": "10.00",
                      "expected_on": "01-01-2099"
                    }
                    """.trimIndent(),
                ),
            // A branch-scoped role assignment names a branch: the branch is B's in the probe, so
            // the branch-scope lookup of a role assignment is probed (review item 2).
            ROLE_ASSIGNMENTS_ROUTE to
                listOf(
                    """
                    {
                      "user_id": "{{USER}}",
                      "role_id": "{{ROLE}}",
                      "scope_type": "BRANCH",
                      "branch_id": "{{BRANCH}}"
                    }
                    """.trimIndent(),
                ),
            INVITE_USER_ROUTE to
                listOf(
                    """
                    {
                      "email": "segregation.probe@example.com",
                      "username": "segregation-probe",
                      "display_name": "Segregation probe",
                      "membership_type": "STAFF",
                      "primary_branch_id": "{{BRANCH}}",
                      "branch_assignments": [
                        {
                          "branch_id": "{{BRANCH}}",
                          "assignment_type": "VIEW"
                        }
                      ],
                      "role_assignments": [
                        {
                          "role_id": "{{ROLE}}",
                          "scope_type": "BRANCH",
                          "branch_id": "{{BRANCH}}"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            AUTHORITY_LIMITS_ROUTE to
                listOf(
                    """
                    {
                      "subject_type": "USER",
                      "user_id": "{{USER}}",
                      "operation_class": "JOURNAL_APPROVE",
                      "currency_code": "KES",
                      "max_amount": "1000.000000",
                      "effective_from": "01-01-2000",
                      "effective_to": "31-12-2099"
                    }
                    """.trimIndent(),
                ),
        )

    /** The route key of the authority limit proposal, the route with two subject samples. */
    private const val AUTHORITY_LIMITS_ROUTE = "POST /api/{version}/tenant/authority-limits"
    private const val ROLE_ASSIGNMENTS_ROUTE = "POST /api/{version}/tenant/role-assignments"
    private const val ACCOUNT_MAPPING_AMEND_ROUTE =
        "PATCH /api/{version}/accounting/account-mapping-sets/{id}"
    private const val INVITE_USER_ROUTE = "POST /api/{version}/tenant/users"

    private fun releaseHold(hold: String): String =
        """{"kind": "RELEASE_HOLD", "deposit_hold_id": "{{$hold}}", "reason": "Segregation"}"""
}

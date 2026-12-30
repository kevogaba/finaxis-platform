package com.finaxis.platform.lending.application.applications

import org.springframework.stereotype.Component

/** What the acts on an application write with: its row, its route and its status. */
@Component
class LoanApplicationRecords(
    val applications: LoanApplicationStore,
    val reviews: LoanReviewStore,
    val stages: RouteStageStore,
    val states: LoanApplicationStateChange,
)

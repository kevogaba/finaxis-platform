package com.finaxis.platform.segregation

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor

/**
 * The annotations every tenant-segregation test class carries (ADR 0060 D11; #514 decision I), in
 * one place, so every class shares one cached context with one database.
 *
 * Rate limiting stays on, by choice rather than necessity: the filter is absent from the chain
 * while `finaxis.rate-limit.enabled=false`, but every policy's capacity is raised to
 * [SEGREGATION_RATE_LIMIT], far above what the suite sends, so a `429` cannot mask a probe.
 * Segregation, not throttling, is what the suite tests.
 * `SegregationRateLimitRuleTests` fails when a policy is added here without a raise.
 */
@Import(SegregationTestConfiguration::class)
@SpringBootTest(
    properties = [
        "finaxis.rate-limit.policies.auth-selection.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.auth-selection.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.platform-read.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.platform-read.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.platform-command.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.platform-command.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.tenant-read.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.tenant-read.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.tenant-command.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.tenant-command.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.tenant-export.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.tenant-export.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.accounting-report.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.accounting-report.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-search.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-search.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-verification.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-verification.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-change-proposal.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-change-proposal.refill-tokens=" +
            "$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-acknowledgement-code.capacity=" +
            "$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-acknowledgement-code.refill-tokens=" +
            "$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-data-export.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-data-export.refill-tokens=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-document-content.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.member-document-content.refill-tokens=" +
            "$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.unmatched.capacity=$SEGREGATION_RATE_LIMIT",
        "finaxis.rate-limit.policies.unmatched.refill-tokens=$SEGREGATION_RATE_LIMIT",
    ],
)
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
annotation class SegregationTest

/** The capacity and refill every rate-limit policy is raised to in the segregation context. */
internal const val SEGREGATION_RATE_LIMIT = 1_000_000

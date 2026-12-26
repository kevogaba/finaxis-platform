package com.finaxis.platform.common.web.ratelimit

import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.FileSystemResource
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RateLimitPropertiesTests {
    @Test
    fun `application yaml binds distributed rate limit defaults`() {
        val properties = bindApplicationYaml()

        assertTrue(properties.enabled)
        assertEquals(20, properties.policies.getValue(RateLimitPolicyId.AUTH_SELECTION).capacity)
        assertEquals(600, properties.policies.getValue(RateLimitPolicyId.PLATFORM_READ).capacity)
        assertEquals(120, properties.policies.getValue(RateLimitPolicyId.TENANT_COMMAND).capacity)
        assertTrue(
            properties.paths.rules.any { it.policy == RateLimitPolicyId.AUTH_SELECTION },
        )
        assertTrue(properties.paths.excluded.contains("/actuator/health/**"))
    }

    @Test
    fun `application yaml classifies auth and platform routes before tenant catch all`() {
        val rules = bindApplicationYaml().paths.rules

        assertEquals(
            setOf("POST", "PUT", "PATCH", "DELETE"),
            rules
                .filter {
                    it.path == "/api/v1/auth/**" &&
                        it.policy == RateLimitPolicyId.PLATFORM_COMMAND
                }.map { it.method }
                .toSet(),
        )
        assertEquals(
            setOf("POST", "PUT", "PATCH", "DELETE"),
            rules
                .filter {
                    it.path == "/api/v1/platform/**" &&
                        it.policy == RateLimitPolicyId.PLATFORM_COMMAND
                }.map { it.method }
                .toSet(),
        )
        assertRuleBeforeTenantCatchAll(rules, "GET", RateLimitPolicyId.PLATFORM_READ)
        assertRuleBeforeTenantCatchAll(rules, "POST", RateLimitPolicyId.PLATFORM_COMMAND)
        assertRuleBeforeTenantCatchAll(rules, "PUT", RateLimitPolicyId.PLATFORM_COMMAND)
        assertRuleBeforeTenantCatchAll(rules, "PATCH", RateLimitPolicyId.PLATFORM_COMMAND)
        assertRuleBeforeTenantCatchAll(rules, "DELETE", RateLimitPolicyId.PLATFORM_COMMAND)
    }

    @Test
    fun `the audit export has its own policy, five a minute by default`() {
        val yaml = bindApplicationYaml().policies.getValue(RateLimitPolicyId.TENANT_EXPORT)
        val code = RateLimitProperties().policies.getValue(RateLimitPolicyId.TENANT_EXPORT)

        assertEquals("tenant-export", RateLimitPolicyId.TENANT_EXPORT.externalId)
        listOf(yaml, code).forEach {
            assertEquals(5, it.capacity)
            assertEquals(5, it.refillTokens)
            assertEquals(java.time.Duration.ofMinutes(1), it.refillPeriod)
        }
        assertEquals(RateLimitPolicyId.entries.toSet(), RateLimitProperties().policies.keys)
    }

    @Test
    fun `the unmatched policy is the same in yaml and in code`() {
        val yaml = bindApplicationYaml().policies.getValue(RateLimitPolicyId.UNMATCHED)
        val code = RateLimitProperties().policies.getValue(RateLimitPolicyId.UNMATCHED)

        assertEquals("unmatched", RateLimitPolicyId.UNMATCHED.externalId)
        assertEquals(code, yaml)
    }

    @Test
    fun `the export path rule precedes the tenant read catch all in yaml and in code`() {
        val yamlRules = bindApplicationYaml().paths.rules
        listOf(yamlRules, RateLimitPathProperties().rules).forEach { rules ->
            val export =
                rules.indexOfFirst {
                    it.method == "GET" &&
                        it.path == "/api/v1/tenant/audit-events/export" &&
                        it.policy == RateLimitPolicyId.TENANT_EXPORT
                }
            val catchAll = rules.indexOfFirst { it.method == "GET" && it.path == "/api/v1/**" }

            assertTrue(export >= 0, "the export rule exists")
            assertTrue(catchAll >= 0)
            assertTrue(export < catchAll, "first match wins, so the export rule comes first")
            assertEquals(2, rules.count { it.policy == RateLimitPolicyId.TENANT_EXPORT })
        }
    }

    @Test
    fun `the trial balance export rule precedes the accounting reports rule in yaml and code`() {
        val yamlRules = bindApplicationYaml().paths.rules
        listOf(yamlRules, RateLimitPathProperties().rules).forEach { rules ->
            val export =
                rules.indexOfFirst {
                    it.method == "GET" &&
                        it.path == "/api/v1/accounting/reports/trial-balance/export" &&
                        it.policy == RateLimitPolicyId.TENANT_EXPORT
                }
            val reports =
                rules.indexOfFirst {
                    it.method == "GET" && it.path == "/api/v1/accounting/reports/**"
                }

            assertTrue(export >= 0, "the trial balance export rule exists")
            assertTrue(export < reports, "first match wins, so the export rule comes first")
        }
    }

    @Test
    fun `the accounting report policy is sixty a minute and its rules precede the catch all`() {
        val yaml = bindApplicationYaml()
        val code = RateLimitProperties()

        assertEquals("accounting-report", RateLimitPolicyId.ACCOUNTING_REPORT.externalId)
        listOf(yaml, code).forEach { properties ->
            val policy = properties.policies.getValue(RateLimitPolicyId.ACCOUNTING_REPORT)
            assertEquals(60, policy.capacity)
            assertEquals(60, policy.refillTokens)
            assertEquals(java.time.Duration.ofMinutes(1), policy.refillPeriod)
        }
        listOf(yaml.paths.rules, RateLimitPathProperties().rules).forEach { rules ->
            val catchAll = rules.indexOfFirst { it.method == "GET" && it.path == "/api/v1/**" }
            val reports = rules.filter { it.policy == RateLimitPolicyId.ACCOUNTING_REPORT }

            assertEquals(
                listOf(
                    "/api/v1/accounting/reports/**",
                    "/api/v1/accounting/journals",
                ),
                reports.map { it.path },
                "the reports and the journal search only, never a journal's own routes",
            )
            assertTrue(reports.all { it.method == "GET" && rules.indexOf(it) < catchAll })
        }
    }

    @Test
    fun `a member document's content has its own policy ahead of the tenant read rule`() {
        val path = "/api/v1/members/*/documents/*/content"
        assertEquals(
            "member-document-content",
            RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT.externalId,
        )
        listOf(bindApplicationYaml(), RateLimitProperties()).forEach { properties ->
            val policy =
                properties.policies.getValue(RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT)
            assertEquals(120, policy.capacity)
        }
        val rules = bindApplicationYaml().paths.rules
        val content = rules.single { it.path == path }
        assertEquals("GET", content.method)
        assertTrue(
            rules.indexOf(content) <
                rules.indexOfFirst { it.method == "GET" && it.path == "/api/v1/**" },
        )
    }

    @Test
    fun `member guessing routes each have a policy of thirty a minute`() {
        assertEquals("member-search", RateLimitPolicyId.MEMBER_SEARCH.externalId)
        assertEquals("member-verification", RateLimitPolicyId.MEMBER_VERIFICATION.externalId)
        assertEquals(
            "member-change-proposal",
            RateLimitPolicyId.MEMBER_CHANGE_PROPOSAL.externalId,
        )
        assertEquals(
            "member-acknowledgement-code",
            RateLimitPolicyId.MEMBER_ACKNOWLEDGEMENT_CODE.externalId,
        )
        val routes =
            mapOf(
                RateLimitPolicyId.MEMBER_SEARCH to listOf("/api/v1/members/search"),
                // An approval of a change types numbers again, so it shares the check's cap.
                RateLimitPolicyId.MEMBER_VERIFICATION to
                    listOf(
                        "/api/v1/members/*/identifiers/*/verifications",
                        "/api/v1/members/*/changes/*/approve",
                    ),
                RateLimitPolicyId.MEMBER_CHANGE_PROPOSAL to listOf("/api/v1/members/*/changes"),
                RateLimitPolicyId.MEMBER_ACKNOWLEDGEMENT_CODE to
                    listOf("/api/v1/members/*/acknowledgements/*/confirm"),
            )
        listOf(bindApplicationYaml(), RateLimitProperties()).forEach { properties ->
            val rules = properties.paths.rules
            val catchAll = rules.indexOfFirst { it.method == "POST" && it.path == "/api/v1/**" }
            routes.forEach { (id, paths) ->
                val policy = properties.policies.getValue(id)
                assertEquals(30, policy.capacity)
                assertEquals(30, policy.refillTokens)
                assertEquals(Duration.ofMinutes(1), policy.refillPeriod)

                val matching = rules.filter { it.policy == id }
                assertEquals(paths.map { "POST" to it }, matching.map { it.method to it.path })
                assertTrue(matching.all { rules.indexOf(it) < catchAll }, "first match wins")
            }
        }
    }

    @Test
    fun `a member data export has a policy of five a minute ahead of the read catch-all`() {
        listOf(bindApplicationYaml(), RateLimitProperties()).forEach { properties ->
            val id = RateLimitPolicyId.MEMBER_DATA_EXPORT
            assertEquals("member-data-export", id.externalId)
            val policy = properties.policies.getValue(id)
            assertEquals(5, policy.capacity)
            assertEquals(5, policy.refillTokens)
            assertEquals(Duration.ofMinutes(1), policy.refillPeriod)

            val rules = properties.paths.rules
            val catchAll = rules.indexOfFirst { it.method == "GET" && it.path == "/api/v1/**" }
            val matching = rules.filter { it.policy == id }
            assertEquals(
                listOf("GET" to "/api/v1/data-subject-requests/*/export"),
                matching.map { it.method to it.path },
            )
            assertTrue(matching.all { rules.indexOf(it) < catchAll }, "first match wins")
        }
    }

    @Test
    fun `the limiter's Redis timeout defaults to five seconds and must be positive`() {
        assertEquals(Duration.ofSeconds(5), bindApplicationYaml().redisTimeout)
        assertFailsWith<IllegalArgumentException> {
            RateLimitProperties(redisTimeout = Duration.ZERO)
        }
    }

    @Test
    fun `policy configuration requires exactly the external policy set`() {
        assertFailsWith<IllegalArgumentException> {
            RateLimitProperties(
                policies =
                    mapOf(
                        RateLimitPolicyId.PLATFORM_READ to RateLimitPolicy(),
                    ),
            )
        }
    }

    @Test
    fun `invalid rule policy reference fails configuration binding`() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(
            MapPropertySource(
                "invalid-rule",
                mapOf(
                    "finaxis.rate-limit.paths.rules[0].method" to "GET",
                    "finaxis.rate-limit.paths.rules[0].path" to "/api/v1/**",
                    "finaxis.rate-limit.paths.rules[0].policy" to "typo-policy",
                ),
            ),
        )

        assertFailsWith<BindException> {
            Binder
                .get(environment)
                .bind("finaxis.rate-limit", Bindable.of(RateLimitProperties::class.java))
                .get()
        }
    }

    @Test
    fun `arbitrary policy identifier fails configuration binding`() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(
            MapPropertySource(
                "invalid-policy",
                mapOf(
                    "finaxis.rate-limit.policies.arbitrary.capacity" to "10",
                    "finaxis.rate-limit.policies.arbitrary.refill-tokens" to "10",
                    "finaxis.rate-limit.policies.arbitrary.refill-period" to "1m",
                ),
            ),
        )

        assertFailsWith<BindException> {
            Binder
                .get(environment)
                .bind("finaxis.rate-limit", Bindable.of(RateLimitProperties::class.java))
                .get()
        }
    }

    private fun bindApplicationYaml(): RateLimitProperties {
        val environment = StandardEnvironment()
        YamlPropertySourceLoader()
            .load("application", FileSystemResource("src/main/resources/application.yaml"))
            .forEach { source -> environment.propertySources.addLast(source) }

        return Binder
            .get(environment)
            .bind("finaxis.rate-limit", Bindable.of(RateLimitProperties::class.java))
            .get()
    }

    private fun assertRuleBeforeTenantCatchAll(
        rules: List<RateLimitPathRule>,
        method: String,
        expectedPolicy: RateLimitPolicyId,
    ) {
        val platformRuleIndex =
            rules.indexOfFirst { rule ->
                rule.method == method &&
                    rule.path == "/api/v1/platform/**" &&
                    rule.policy == expectedPolicy
            }
        val tenantRuleIndex =
            rules.indexOfFirst { rule ->
                rule.method == method && rule.path == "/api/v1/**"
            }

        assertTrue(platformRuleIndex >= 0)
        assertTrue(tenantRuleIndex >= 0)
        assertTrue(platformRuleIndex < tenantRuleIndex)
    }
}

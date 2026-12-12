package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.ApiProblemWriter
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.idempotency.IdempotencyProperties
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain

/**
 * The security chain and the idempotency filter the accounting `@WebMvcTest` slices share: every
 * request is authenticated, `@PreAuthorize` is on, and a mutation needs its `Idempotency-Key`.
 */
@TestConfiguration
@EnableMethodSecurity
class AccountingWebTestConfiguration {
    /** Authenticates every request; the routes' `@PreAuthorize` does the rest. */
    @Bean
    fun testSecurityFilterChain(http: HttpSecurity): SecurityFilterChain =
        http
            .csrf { it.disable() }
            .authorizeHttpRequests { it.anyRequest().authenticated() }
            .build()

    /** The platform's idempotency-key filter, as the real chain runs it. */
    @Bean
    fun idempotencyKeyFilter(
        problemFactory: ApiProblemFactory,
        jsonCodec: ApiJsonCodec,
    ): FilterRegistrationBean<IdempotencyKeyFilter> =
        FilterRegistrationBean(
            IdempotencyKeyFilter(
                IdempotencyProperties(),
                ApiProblemWriter(problemFactory, jsonCodec),
            ),
        )
}

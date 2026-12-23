package com.finaxis.platform.common.integration

import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.annotation.RegisterReflection
import org.springframework.context.annotation.Configuration

/**
 * Keeps [OpensCircuitPredicate] constructible in a native image: `application.yaml` names it, and
 * Resilience4j creates it by reflection.
 */
@Configuration(proxyBeanMethods = false)
@RegisterReflection(
    classes = [OpensCircuitPredicate::class],
    memberCategories = [MemberCategory.INVOKE_DECLARED_CONSTRUCTORS],
)
class IntegrationConfiguration

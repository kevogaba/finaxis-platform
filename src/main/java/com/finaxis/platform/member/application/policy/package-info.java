/**
 * The by-law read API (ADR 0062 D6, P13, #534): the {@code SocietyPolicy} port and the immutable
 * {@code SocietyPolicySnapshot} it returns. A product module reads a tenant's by-laws only through
 * this named interface.
 */
@org.springframework.modulith.NamedInterface("policy")
package com.finaxis.platform.member.application.policy;

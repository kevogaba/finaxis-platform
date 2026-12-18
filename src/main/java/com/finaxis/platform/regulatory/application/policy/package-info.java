/**
 * The regulatory policy read API (ADR 0060 W3, #510): the {@code RegulatoryPolicy} port and the
 * immutable {@code PolicySnapshot} it returns. Another module reads market rules only through this
 * named interface, and never names a pack, market, regulator or licence class (ADR 0060 D6).
 */
@org.springframework.modulith.NamedInterface("policy")
package com.finaxis.platform.regulatory.application.policy;

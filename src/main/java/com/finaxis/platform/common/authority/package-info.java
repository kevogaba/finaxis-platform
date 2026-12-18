/**
 * Amount authority (#508, ADR 0060 W5 and D10): the port by which a module asks whether an actor's
 * authority limit covers an act's functional amount. {@code iam} implements it; {@code accounting}
 * and later product modules depend on this named interface only, never on {@code iam}.
 */
@org.springframework.modulith.NamedInterface("authority")
package com.finaxis.platform.common.authority;

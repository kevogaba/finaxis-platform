/**
 * Per-tenant maker-checker switches (ADR 0066): a flow declares its switch as a {@code
 * MakerCheckerSwitch} bean and asks {@code MakerCheckerSwitches} whether a second person is
 * required. {@code lifecycle} holds the settings and implements the port, so a module depends on
 * this named interface only, never on {@code lifecycle}.
 */
@org.springframework.modulith.NamedInterface("maker-checker")
package com.finaxis.platform.common.makerchecker;

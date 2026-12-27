/**
 * What must be settled before a tenant's business day may end (#582, ADR 0067 M14). A module
 * contributes its checks through {@code DayEndChecks}, and {@code lifecycle}, which owns the
 * business date, reads them. They live here, so that {@code lifecycle} depends on no module that
 * has work of its own to finish.
 */
@org.springframework.modulith.NamedInterface("day-end")
package com.finaxis.platform.common.dayend;

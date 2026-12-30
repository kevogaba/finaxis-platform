/**
 * What must be settled before a tenant's business day may end (#582, ADR 0067 M14). A module
 * contributes its checks through {@code DayEndChecks}, and {@code lifecycle}, which owns the
 * business date, reads them. What a module does once the day is over it declares as a {@code
 * DayLeftTask} (#592), which {@code lifecycle} runs in a job. Both live here, so that {@code
 * lifecycle} depends on no module that has work of its own to finish.
 */
@org.springframework.modulith.NamedInterface("day-end")
package com.finaxis.platform.common.dayend;

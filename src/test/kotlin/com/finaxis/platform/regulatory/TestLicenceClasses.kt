package com.finaxis.platform.regulatory

import java.util.concurrent.atomic.AtomicLong

/**
 * The licence classes of the regulatory test packs (#513, Assumption 4): one process-wide counter
 * shared by every test that writes a pack, so no two packs of a test JVM ever hold one class. A
 * counter per test class, each seeded from the clock, can hand two classes the same value.
 */
internal object TestLicenceClasses {
    private const val RADIX = 36
    private val counter = AtomicLong(System.currentTimeMillis())

    /**
     * The next licence class: `L` and a base-36 counter, uppercase. It is at most 16 characters, so
     * it satisfies the `^[A-Z][A-Z0-9]{1,15}$` shape of a stored licence class.
     */
    fun next(): String = "L" + counter.incrementAndGet().toString(RADIX).uppercase()
}

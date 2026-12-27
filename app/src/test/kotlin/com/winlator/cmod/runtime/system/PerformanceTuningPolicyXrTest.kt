package com.winlator.cmod.runtime.system

import org.junit.Assert.assertEquals
import org.junit.Test

class PerformanceTuningPolicyXrTest {
    @Test
    fun unsetPrefDefaultsOffWithoutContext() {
        assertEquals(0, PerformanceTuningPolicy.defaultGpuLoadCapPercent(null, null))
    }
}

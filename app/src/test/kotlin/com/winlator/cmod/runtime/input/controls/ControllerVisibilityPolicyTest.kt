package com.winlator.cmod.runtime.input.controls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerVisibilityPolicyTest {
    @Test
    fun fallsBackToGlobalWhenContainerAndGameInherit() {
        val global = ControllerVisibilityPolicy.GlobalConfig("device:xbox-1", "Xbox", true, false)
        val container = ControllerVisibilityPolicy.ScopedConfig("", "", false, false)
        val game = ControllerVisibilityPolicy.ScopedConfig("", "", false, false)

        val effective = ControllerVisibilityPolicy.resolve(global, container, game)
        assertEquals("device:xbox-1", effective.mode)
        assertEquals(ControllerVisibilityPolicy.Source.GLOBAL, effective.source)
        assertTrue(effective.isPhysicalDeviceAllowed("xbox-1"))
        assertFalse(effective.isPhysicalDeviceAllowed("builtin-0"))
        assertFalse(effective.isVirtualGamepadAllowed())
        assertEquals(1, effective.getMaxVisibleSlots(4))
        assertFalse(effective.shouldPrecreateEmptySlots())
    }

    @Test
    fun gameOverridesContainerAndGlobalWhenGlobalOverrideIsOff() {
        val global = ControllerVisibilityPolicy.GlobalConfig("device:xbox-1", "Xbox", true, false)
        val container = ControllerVisibilityPolicy.ScopedConfig("device:ds5-2", "DualSense", true, false)
        val game = ControllerVisibilityPolicy.ScopedConfig(ControllerVisibilityPolicy.MODE_VIRTUAL_ONLY, "", false, false)

        val effective = ControllerVisibilityPolicy.resolve(global, container, game)
        assertEquals(ControllerVisibilityPolicy.MODE_VIRTUAL_ONLY, effective.mode)
        assertEquals(ControllerVisibilityPolicy.Source.GAME, effective.source)
        assertFalse(effective.isPhysicalDeviceAllowed("xbox-1"))
        assertFalse(effective.isPhysicalDeviceAllowed("ds5-2"))
        assertTrue(effective.isVirtualGamepadAllowed())
        assertEquals(1, effective.getMaxVisibleSlots(4))
    }

    @Test
    fun globalOverrideReplacesUnprotectedContainerAndGameSettings() {
        val global = ControllerVisibilityPolicy.GlobalConfig("device:xbox-1", "Xbox", true, true)
        val container = ControllerVisibilityPolicy.ScopedConfig("device:ds5-2", "DualSense", true, false)
        val game = ControllerVisibilityPolicy.ScopedConfig(ControllerVisibilityPolicy.MODE_NONE, "", true, false)

        val effective = ControllerVisibilityPolicy.resolve(global, container, game)
        assertEquals("device:xbox-1", effective.mode)
        assertEquals(ControllerVisibilityPolicy.Source.GLOBAL, effective.source)
        assertFalse(effective.protectedFromOverride)
    }

    @Test
    fun protectedGameSettingIsNeverOverriddenByGlobalOverride() {
        val global = ControllerVisibilityPolicy.GlobalConfig("device:xbox-1", "Xbox", true, true)
        val container = ControllerVisibilityPolicy.ScopedConfig("device:ds5-2", "DualSense", true, false)
        val game = ControllerVisibilityPolicy.ScopedConfig(ControllerVisibilityPolicy.MODE_ALL, "", false, true)

        val effective = ControllerVisibilityPolicy.resolve(global, container, game)
        assertEquals(ControllerVisibilityPolicy.MODE_ALL, effective.mode)
        assertEquals(ControllerVisibilityPolicy.Source.GAME, effective.source)
        assertTrue(effective.protectedFromOverride)
        assertTrue(effective.isPhysicalDeviceAllowed("ds5-2"))
        assertTrue(effective.isPhysicalDeviceAllowed("xbox-1"))
        assertTrue(effective.isVirtualGamepadAllowed())
    }

    @Test
    fun protectedContainerSettingIsNeverOverriddenWhenGameInherits() {
        val global = ControllerVisibilityPolicy.GlobalConfig(ControllerVisibilityPolicy.MODE_NONE, "", true, true)
        val container = ControllerVisibilityPolicy.ScopedConfig("device:ds5-2", "DualSense", true, true)
        val game = ControllerVisibilityPolicy.ScopedConfig("", "", false, false)

        val effective = ControllerVisibilityPolicy.resolve(global, container, game)
        assertEquals("device:ds5-2", effective.mode)
        assertEquals(ControllerVisibilityPolicy.Source.CONTAINER, effective.source)
        assertTrue(effective.protectedFromOverride)
        assertTrue(effective.isPhysicalDeviceAllowed("ds5-2"))
        assertFalse(effective.isPhysicalDeviceAllowed("other"))
        assertFalse(effective.isVirtualGamepadAllowed())
    }

    @Test
    fun hideAllModeHidesBothPhysicalAndVirtualControllers() {
        val global = ControllerVisibilityPolicy.GlobalConfig(ControllerVisibilityPolicy.MODE_NONE, "", false, false)
        val effective = ControllerVisibilityPolicy.resolve(global, null, null)

        assertTrue(effective.isHideAll())
        assertTrue(effective.hideVirtual)
        assertFalse(effective.isVirtualGamepadAllowed())
        assertFalse(effective.isPhysicalDeviceAllowed("any-pad"))
        assertEquals(0, effective.getMaxVisibleSlots(4))
        assertFalse(effective.shouldPrecreateEmptySlots())
    }

    @Test
    fun allModeWithHideVirtualAllowsPhysicalButHidesVirtual() {
        val global = ControllerVisibilityPolicy.GlobalConfig(ControllerVisibilityPolicy.MODE_ALL, "", true, false)
        val effective = ControllerVisibilityPolicy.resolve(global, null, null)

        assertTrue(effective.isPhysicalDeviceAllowed("pad-a"))
        assertTrue(effective.isPhysicalDeviceAllowed("pad-b"))
        assertFalse(effective.isVirtualGamepadAllowed())
        assertEquals(2, effective.getMaxVisibleSlots(2))
        assertFalse(effective.shouldPrecreateEmptySlots())
        assertFalse(effective.shouldKeepSlotAliveOnDisconnect())
    }

    @Test
    fun pinnedSinglePhysicalControllerKeepsSlotAliveAcrossSleep() {
        val global = ControllerVisibilityPolicy.GlobalConfig("device:xbox-p1", "Xbox", true, false)
        val effective = ControllerVisibilityPolicy.resolve(global, null, null)

        assertTrue(effective.isSpecificPhysicalDevice())
        assertTrue(effective.shouldKeepSlotAliveOnDisconnect())
    }
}

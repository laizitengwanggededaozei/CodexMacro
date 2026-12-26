package com.patchself.codexmacro.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothAdvertisingNameTest {
    @Test fun scanResponseUsesByteBudgetWithoutTruncating() {
        assertFalse(BluetoothAdvertisingName.canInclude(null))
        assertFalse(BluetoothAdvertisingName.canInclude(""))
        assertTrue(BluetoothAdvertisingName.canInclude("vivo X100s"))
        assertTrue(BluetoothAdvertisingName.canInclude("x".repeat(29)))
        assertFalse(BluetoothAdvertisingName.canInclude("x".repeat(30)))
        assertTrue(BluetoothAdvertisingName.canInclude("中".repeat(9) + "ab"))
        assertFalse(BluetoothAdvertisingName.canInclude("中".repeat(10)))
        assertTrue(BluetoothAdvertisingName.canInclude("🙂".repeat(7) + "a"))
        assertFalse(BluetoothAdvertisingName.canInclude("🙂".repeat(8)))
    }
}

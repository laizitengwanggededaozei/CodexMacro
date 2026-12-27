package com.patchself.codexmacro.bluetooth

/** A legacy scan response is 31 octets, including the AD length and type. */
internal object BluetoothAdvertisingName {
    fun canInclude(name: String?): Boolean = !name.isNullOrBlank() &&
        name.toByteArray(Charsets.UTF_8).size <= 29
}

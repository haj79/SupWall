package org.supla.android.features.localpanel

internal data class BlePrepared(val raw: ByteArray, val manufacturer: Int, val imageType: Int, val installed: Long, val target: String, val model: String)

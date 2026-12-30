package org.supla.android.features.localpanel

/**
 * Zigbee OTA Upgrade cluster (0x0019), Query Next Image Request (command 0x01).
 * Accept ONLY a complete, standard ZCL command payload. Reject truncated or
 * vendor-specific responses instead of guessing OTA manufacturer/image IDs.
 *
 * Payload is 9 bytes: fieldControl(1), manufacturerCode(2), imageType(2),
 * currentFileVersion(4), plus 2 optional hardwareVersion bytes iff bit 0 set.
 */
internal object ZigbeeOtaQueryDecoder {
  data class Query(
    val manufacturerCode: Int,
    val imageType: Int,
    val fileVersion: Long,
    val hardwareVersion: Int?
  )
  data class Result(val query: Query? = null, val detail: String)

  fun parse(commandData: String?): Result {
    val raw = commandData?.removePrefix("0x")?.removePrefix("0X").orEmpty()
    if (raw.isEmpty() || raw.length % 2 != 0 ||
      !raw.matches(Regex("[0-9a-fA-F]+"))) {
      return Result(detail = "Brak kompletnego szesnastkowego payloadu OTA")
    }
    val bytes = raw.chunked(2).map { it.toInt(16) }
    if (bytes.size < 9) {
      return Result(detail = "Niepełny Query Next Image: ${bytes.size} bajtów (minimum 9)")
    }
    val flags = bytes[0]
    if (flags and 0xFE != 0) {
      return Result(detail = "Nieznany fieldControl OTA: 0x${flags.toString(16)}")
    }
    val requiredSize = if (flags and 1 != 0) 11 else 9
    if (bytes.size != requiredSize) {
      return Result(detail = "Niepoprawna długość OTA: ${bytes.size}, oczekiwano $requiredSize")
    }
    fun u16(at: Int): Int = bytes[at] or (bytes[at + 1] shl 8)
    fun u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
    return Result(
      query = Query(u16(1), u16(3), u32(5), if (requiredSize == 11) u16(9) else null),
      detail = "Poprawny Query Next Image Request"
    )
  }
}

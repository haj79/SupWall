package org.supla.android.features.localpanel

/** Read-only parser for the upstream Z2S C++ device table, following tools/gen_supported_devices.py.
 * The downloaded source is treated as data; it is never compiled or executed.
 */
internal object Z2sCatalogParser {
  data class Entry(val model: String, val manufacturer: String, val driver: String)
  private const val START = "//DEVICES_START"
  private const val END = "//DEVICES_END"
  private const val DESC = "Z2S_DEVICE_DESC_"

  fun version(header: String, release: String): String {
    val result = Regex("""(?m)^\s*#define\s+Z2S_VERSION\s+\x22([^\x22]+)\x22""")
      .find(header)?.groupValues?.get(1) ?: error("Brak wersji w źródłach Z2S.")
    val expected = "Z2S-" + release.removePrefix("v")
    require(result == expected || result.startsWith("$expected-")) { "Wersja źródeł nie odpowiada wydaniu Z2S." }
    return result
  }

  fun parse(source: String): List<Entry> {
    val start = source.indexOf(START)
    val end = source.indexOf(END, (start + START.length).coerceAtLeast(0))
    require(start >= 0 && end > start) { "Brak znaczników bazy urządzeń Z2S." }
    val block = stripComments(source.substring(start + START.length, end))
    val entries = linkedSetOf<Entry>()
    var depth = 0
    var entryStart = 0
    var quoted = false
    var i = 0
    while (i < block.length) {
      val c = block[i]
      if (quoted) {
        if (c == '\\') { i += 2; continue }
        if (c == '"') quoted = false
      } else when (c) {
        '"' -> quoted = true
        '{' -> { if (depth == 0) entryStart = i; depth++ }
        '}' -> {
          require(depth > 0) { "Nieprawidłowa struktura bazy Z2S." }
          depth--
          if (depth == 0) {
            val entry = block.substring(entryStart, i + 1)
            val driver = field(entry, "z2s_device_desc_id")
            if (driver.isNotBlank() && driver != DESC + "NULL") {
              entries.add(Entry(field(entry, "model_name"), field(entry, "manufacturer_name"), driver.removePrefix(DESC)))
            }
          }
        }
      }
      i++
    }
    require(depth == 0 && !quoted) { "Niepełna baza Z2S." }
    return entries.toList()
  }

  private fun field(entry: String, name: String): String {
    val prefix = """\.\s*""" + name + """\s*=\s*"""
    return Regex(prefix + """\x22((?:[^\x22\\]|\\.)*)\x22""").find(entry)?.groupValues?.get(1)
      ?: Regex(prefix + """([A-Za-z0-9_]+)""").find(entry)?.groupValues?.get(1).orEmpty()
  }

  internal fun stripComments(source: String): String {
    val out = StringBuilder(source.length)
    var i = 0
    while (i < source.length) {
      when {
        source[i] == '"' -> {
          val start = i++
          while (i < source.length && source[i] != '"') {
            i += if (source[i] == '\\') 2 else 1
          }
          require(i < source.length) { "Niepełny napis w bazie Z2S." }
          out.append(source, start, ++i)
        }
        source.startsWith("//", i) -> {
          val end = source.indexOf('\n', i + 2)
          i = if (end < 0) source.length else end
          out.append(' ')
        }
        source.startsWith("/*", i) -> {
          val end = source.indexOf("*/", i + 2)
          require(end >= 0) { "Niepełny komentarz w bazie Z2S." }
          i = end + 2
          out.append(' ')
        }
        else -> out.append(source[i++])
      }
    }
    return out.toString()
  }
}

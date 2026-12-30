package org.supla.android.features.localpanel

/** Independent ZCL reference presets. A preset is not proof of device support.
 * Vendor parameters are restricted to known models where IDs can overlap.
 */
internal object ZigbeeExpertCatalog {
  data class Type(val id: String, val name: String, val bytes: Int?, val signed: Boolean = false)
  data class Attribute(val cluster: String, val id: String, val type: String, val name: String,
    val values: List<Pair<String, Long>> = emptyList(), val models: Set<String> = emptySet(),
    val sonoff: Boolean = false)
  val clusters = linkedMapOf(
    "0000" to "Informacje o urządzeniu", "0001" to "Zasilanie / bateria",
    "0003" to "Identyfikacja", "0004" to "Grupy", "0005" to "Sceny",
    "0006" to "Włączanie / wyłączanie", "0007" to "Konfiguracja przełącznika",
    "0008" to "Jasność", "000A" to "Czas", "000C" to "Wejście analogowe",
    "000D" to "Wyjście analogowe", "0012" to "Wejście wielostanowe",
    "0013" to "Wyjście wielostanowe", "0019" to "Aktualizacja firmware",
    "0020" to "Poll Control", "0102" to "Rolety", "0201" to "Termostat",
    "0204" to "Interfejs termostatu", "0300" to "Kolor", "0400" to "Oświetlenie",
    "0402" to "Temperatura", "0403" to "Ciśnienie", "0404" to "Przepływ",
    "0405" to "Wilgotność", "0406" to "Obecność", "0500" to "IAS Zone",
    "0502" to "IAS Warning Device", "0702" to "Licznik energii",
    "0B04" to "Pomiary elektryczne", "E000" to "Tuya", "E001" to "Tuya",
    "EF00" to "Tuya Datapoints", "FC11" to "SONOFF / producent", "FCC0" to "Lumi")
  private fun id(n: Int) = n.toString(16).uppercase().padStart(2, '0')
  val types = buildList {
    add(Type("10", "Boolean", 1))
    for (n in 1..8) {
      add(Type(id(0x07+n), "Data ${n*8} bit", n))
      add(Type(id(0x17+n), "Bitmap ${n*8} bit", n))
      add(Type(id(0x1F+n), "UInt${n*8}", n))
      add(Type(id(0x27+n), "Int${n*8}", n, true))
    }
    add(Type("30", "Enum8", 1)); add(Type("31", "Enum16", 2))
    add(Type("38", "Float16", 2)); add(Type("39", "Float32", 4)); add(Type("3A", "Float64", 8))
    add(Type("41", "Octet string", null)); add(Type("42", "String", null))
    add(Type("43", "Long octet string", null)); add(Type("44", "Long string", null))
    add(Type("E0", "Time of day", 4)); add(Type("E1", "Date", 4)); add(Type("E2", "UTC time", 4))
    add(Type("F0", "IEEE address", 8)); add(Type("F1", "128-bit key", 16))
  }.sortedBy { it.id }
  val binary = listOf("Wyłączone" to 0L, "Włączone" to 1L)
  private val plugs = setOf("S60ZBTPF", "S60ZBTPG")
  private val r2 = setOf("ZBMINIR2")
  private val attributes = listOf(
    Attribute("0000","0000","20","Wersja ZCL"),
    Attribute("0000","0001","20","Wersja aplikacji"),
    Attribute("0000","0003","20","Wersja sprzętu"),
    Attribute("0000","0004","42","Producent"),
    Attribute("0000","0005","42","Model"),
    Attribute("0000","0007","30","Źródło zasilania"),
    Attribute("0000","4000","42","Wersja firmware"),
    Attribute("0001","0020","20","Napięcie baterii (0,1 V)"),
    Attribute("0001","0021","20","Poziom baterii (0,5%)"),
    Attribute("0003","0000","21","Czas identyfikacji (s)"),
    Attribute("0006","0000","10","Stan ON/OFF",binary),
    Attribute("0006","4000","10","Global Scene Control",binary),
    Attribute("0006","4001","21","Czas włączenia (0,1 s)"),
    Attribute("0006","4002","21","Czas wyłączenia (0,1 s)"),
    Attribute("0006","4003","30","Stan po zaniku zasilania",listOf("Wyłącz" to 0L,"Włącz" to 1L,"Odwróć" to 2L,"Przywróć" to 255L)),
    Attribute("0008","0000","20","Jasność"),
    Attribute("0008","0011","20","Jasność po włączeniu"),
    Attribute("0019","0002","23","Aktualna wersja obrazu OTA"),
    Attribute("0102","0008","20","Pozycja rolety (%)"),
    Attribute("0102","0009","20","Pozycja lameli (%)"),
    Attribute("0201","0000","29","Temperatura lokalna (0,01°C)"),
    Attribute("0201","0011","29","Zadana temperatura chłodzenia"),
    Attribute("0201","0012","29","Zadana temperatura grzania"),
    Attribute("0201","001C","30","Tryb termostatu"),
    Attribute("0300","0000","20","Odcień"),
    Attribute("0300","0001","20","Nasycenie"),
    Attribute("0300","0003","21","Kolor X"),
    Attribute("0300","0004","21","Kolor Y"),
    Attribute("0300","0007","21","Temperatura barwowa (mired)"),
    Attribute("0300","0008","30","Tryb koloru"),
    Attribute("0300","400A","19","Możliwości koloru"),
    Attribute("0400","0000","21","Oświetlenie"),
    Attribute("0402","0000","29","Temperatura (0,01°C)"),
    Attribute("0403","0000","29","Ciśnienie"),
    Attribute("0404","0000","21","Przepływ"),
    Attribute("0405","0000","21","Wilgotność (0,01%)"),
    Attribute("0406","0000","18","Obecność"),
    Attribute("0500","0002","19","Stan strefy IAS"),
    Attribute("0702","0000","25","Energia pobrana – licznik"),
    Attribute("0702","0001","25","Energia oddana – licznik"),
    Attribute("0702","0301","22","Mnożnik"),
    Attribute("0702","0302","22","Dzielnik"),
    Attribute("0B04","0505","21","Napięcie RMS"),
    Attribute("0B04","0508","21","Prąd RMS"),
    Attribute("0B04","050B","29","Moc czynna"),
    Attribute("FC11","0001","10","Dioda sieciowa",binary,plugs+r2,true),
    Attribute("FC11","0012","29","Turbo Zigbee",listOf("Wyłączone" to 9L,"Włączone" to 20L),r2,true),
    Attribute("FC11","0016","20","Typ przycisku zewnętrznego",listOf("Bistabilny" to 0L,"Monostabilny" to 1L,"Following OFF" to 2L,"Following ON" to 130L),r2,true),
    Attribute("FC11","0017","10","Detach Relay",binary,r2,true),
    Attribute("FC11","7003","42","Konfiguracja progów przeciążenia",models=plugs,sonoff=true),
    Attribute("FC11","7004","23","Prąd (mA)",models=plugs,sonoff=true),
    Attribute("FC11","7005","23","Napięcie (mV)",models=plugs,sonoff=true),
    Attribute("FC11","7006","23","Moc czynna (mW)",models=plugs,sonoff=true),
    Attribute("FC11","7007","20","Ochrona przed przeciążeniem",binary,plugs,true),
    Attribute("FC11","7009","23","Energia dzisiaj (Wh)",models=plugs,sonoff=true),
    Attribute("FC11","700A","23","Energia w miesiącu (Wh)",models=plugs,sonoff=true),
    Attribute("FC11","700B","23","Energia wczoraj (Wh)",models=plugs,sonoff=true)
  )
  fun attributes(cluster: String, model: String?, manufacturer: String?, all: Boolean = false) =
    attributes.filter { it.cluster == cluster && (all ||
      ((!it.sonoff || manufacturer.equals("SONOFF",true)) &&
        (it.models.isEmpty() || model?.uppercase() in it.models))) }
  fun encodeDecimal(input: String, type: String): String? {
    val t = types.firstOrNull { it.id == type } ?: return null
    val code = type.toIntOrNull(16) ?: return null
    if (code != 0x10 && code !in 0x18..0x2F && code !in 0x30..0x31) return null
    val bytes = t.bytes ?: return null
    val value = input.trim().toBigIntegerOrNull() ?: return null
    val modulus = java.math.BigInteger.ONE.shiftLeft(bytes*8)
    val min = if (t.signed) modulus.shiftRight(1).negate() else java.math.BigInteger.ZERO
    val max = if (t.signed) modulus.shiftRight(1).subtract(java.math.BigInteger.ONE)
      else if (code == 0x10) java.math.BigInteger.ONE else modulus.subtract(java.math.BigInteger.ONE)
    if (value < min || value > max) return null
    return value.mod(modulus).toString(16).padStart(bytes*2,'0').chunked(2).reversed().joinToString("").uppercase()
  }

  /** Reporting changes are numeric ZCL quantities, encoded little endian on the wire. */
  fun decimalReportDelta(type: String): Boolean =
    type.toIntOrNull(16)?.let { it in 0x20..0x2F || it in 0x39..0x3A } == true

  fun encodeReportDelta(input: String, type: String): String? {
    val code = type.toIntOrNull(16) ?: return null
    if (code in 0x20..0x2F) {
      val value = input.trim().toBigIntegerOrNull() ?: return null
      if (value.signum() < 0) return null
      return encodeDecimal(value.toString(), type)
    }
    val value = input.trim().replace(',', '.').toDoubleOrNull()
      ?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    val buffer = when (code) {
      0x39 -> {
        val single = value.toFloat().takeIf { it.isFinite() } ?: return null
        java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(single)
      }
      0x3A -> java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putDouble(value)
      else -> return null
    }
    return buffer.array().joinToString("") { "%02X".format(it.toInt() and 0xFF) }
  }

  fun decodeReportDelta(raw: String, type: String): String? {
    val code = type.toIntOrNull(16) ?: return null
    val size = types.firstOrNull { it.id.equals(type, true) }?.bytes ?: return null
    val clean = raw.removePrefix("0x").removePrefix("0X").replace(" ", "")
    if (clean.length != size * 2 || !clean.matches(Regex("[0-9a-fA-F]+"))) return null
    val bytes = clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    if (code in 0x20..0x2F) {
      val value = if (code in 0x28..0x2F) java.math.BigInteger(bytes.reversedArray())
        else java.math.BigInteger(1, bytes.reversedArray())
      return value.takeIf { it.signum() >= 0 }?.toString()
    }
    val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    return when (code) {
      0x39 -> b.float.takeIf { it.isFinite() && it >= 0f }?.toString()
      0x3A -> b.double.takeIf { it.isFinite() && it >= 0.0 }?.toString()
      else -> null
    }
  }

}

package org.supla.android.features.localpanel

import android.content.Context
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Independent read-only client. Credentials must be authorized for the API.
 * No embedded third-party keys, device commands, cryptographic signature generation for downloads or TLS overrides. */
internal object SonoffOtaSource {
  const val CREDENTIALS = "sonoff_ota_client_v1"
  private const val LIMIT = 16 * 1024 * 1024
  private const val TAG = "SonoffOtaSource"
  class ApiException internal constructor(message: String, val sessionRejected: Boolean = false) : IllegalStateException(message)

  private enum class Stage(val label: String, val path: String) {
    LOGIN("Logowanie", "/v2/user/login"),
    DEVICES("Lista urządzeń", "/v2/device/thing?num=0"),
    OTA("Sprawdzanie aktualizacji", "/v2/device/ota/query")
  }
  data class Session(val region: String, val token: String, val appId: String)
  data class SessionLease(val session: Session, val expiresAt: Long)
  data class Device(val id: String, val name: String, val model: String, val otaModel: String, val version: String)
  data class Offer(val version: String, val url: String, val digest: String)
  data class Archive(val uri: Uri, val path: String, val sha256: String)

  // Bearer token only, process memory only. Do not retain the account password.
  private const val SESSION_TTL_MS = 30 * 60 * 1000L
  private var lease: SessionLease? = null
  private val expiryHandler = Handler(Looper.getMainLooper())
  private val expiryTask = Runnable { expireSession() }

  @Synchronized
  fun rememberSession(session: Session): SessionLease {
    val next = SessionLease(session, SystemClock.elapsedRealtime() + SESSION_TTL_MS)
    lease = next
    expiryHandler.removeCallbacks(expiryTask)
    expiryHandler.postDelayed(expiryTask, SESSION_TTL_MS)
    return next
  }

  @Synchronized
  fun cachedSession(appId: String): SessionLease? {
    expireSession()
    val current = lease ?: return null
    if (current.session.appId != appId) {
      clearSession()
      return null
    }
    return current
  }

  @Synchronized
  fun clearSession() {
    lease = null
    expiryHandler.removeCallbacks(expiryTask)
  }

  @Synchronized
  private fun expireSession() {
    if (lease?.let { SystemClock.elapsedRealtime() >= it.expiresAt } == true) clearSession()
  }

  private fun base(region: String): String {
    require(region in setOf("eu", "as", "us", "cn"))
    return "https://$region-apia.coolkit." + if (region == "cn") "cn" else "cc"
  }

  // Never display or log arbitrary server text: it can contain account data or credentials.
  private fun failure(stage: Stage, region: String, http: Int?, response: JSONObject?, fallback: String? = null): Nothing {
    val code = response?.optInt("error", Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE || it == 0 }
    val reason = response?.optString("msg").orEmpty().ifBlank { response?.optString("message").orEmpty() }.lowercase()
    val hint = when {
      code == 407 || "path of request is not allowed" in reason || "permission" in reason ->
        "Brak uprawnień klienta API."
      "signature" in reason || "sign error" in reason -> "Serwer odrzucił podpis żądania."
      "password" in reason || "credentials" in reason -> "Serwer zgłosił problem z danymi logowania."
      "appid" in reason || "app id" in reason -> "Serwer zgłosił problem z App ID."
      "parameter" in reason || "param error" in reason -> "Serwer zgłosił błąd parametrów."
      else -> fallback
    }
    val message = buildString {
      append(stage.label).append(": ")
      val details = listOfNotNull(http?.let { "HTTP $it" }, code?.let { "Błąd API ($it)" })
      append(details.joinToString(", ").ifBlank { "Błąd odpowiedzi API" })
      if (hint != null) append(" – ").append(hint)
    }
    Log.w(TAG, "$region: $message")
    val sessionRejected = stage != Stage.LOGIN &&
      (http == 401 || code == 401 || ("token" in reason &&
        ("expired" in reason || "invalid" in reason || "not valid" in reason || "unauthorized" in reason)))
    throw ApiException(message, sessionRejected)
  }

  private fun readResponse(input: java.io.InputStream): String = input.use {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
      val n = it.read(buffer)
      if (n < 0) break
      check(out.size() + n <= 4 * 1024 * 1024) { "Za duża odpowiedź" }
      out.write(buffer, 0, n)
    }
    out.toString("UTF-8")
  }

  private fun request(region: String, stage: Stage, auth: String, appId: String? = null, body: ByteArray? = null): JSONObject {
    val c = try {
      URL(base(region) + stage.path).openConnection() as HttpURLConnection
    } catch (_: IOException) {
      failure(stage, region, null, null, "Nie udało się połączyć z serwerem.")
    }
    try {
      c.instanceFollowRedirects = false
      c.connectTimeout = 15000
      c.readTimeout = 20000
      c.setRequestProperty("Authorization", auth)
      // Signed login identifies the client. Account calls use the issued bearer token.
      if (appId != null) c.setRequestProperty("X-CK-Appid", appId)
      c.setRequestProperty("User-Agent", "SUPLA-SONOFF-OTA/1.0")
      if (body != null) {
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body) }
      }
      val http = c.responseCode
      if (http != 200) {
        val error = runCatching { c.errorStream?.let { JSONObject(readResponse(it)) } }.getOrNull()
        failure(stage, region, http, error)
      }
      return try {
        JSONObject(readResponse(c.inputStream))
      } catch (_: org.json.JSONException) {
        failure(stage, region, http, null, "Odpowiedź nie jest poprawnym JSON.")
      }
    } catch (_: IOException) {
      failure(stage, region, null, null, "Nie udało się połączyć z serwerem.")
    } finally { c.disconnect() }
  }

  private fun checked(response: JSONObject, stage: Stage, region: String): JSONObject {
    if (response.optInt("error", -1) != 0) failure(stage, region, null, response)
    return response.optJSONObject("data")
      ?: failure(stage, region, null, response, "Brak danych odpowiedzi.")
  }

  fun login(email: String, password: String, appId: String, secret: String): Session {
    val body = JSONObject().put("password", password).put("countryCode", "+48")
      .put("email", email).toString().toByteArray(Charsets.UTF_8)
    try {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
      val auth = "Sign " + Base64.encodeToString(mac.doFinal(body), Base64.NO_WRAP)
      var region = "eu"
      var response = request(region, Stage.LOGIN, auth, appId, body)
      if (response.optInt("error") == 10004) {
        val nextRegion = response.optJSONObject("data")?.optString("region")
        if (nextRegion !in setOf("eu", "as", "us", "cn"))
          failure(Stage.LOGIN, region, null, response, "Nieobsługiwany region konta.")
        region = requireNotNull(nextRegion)
        response = request(region, Stage.LOGIN, auth, appId, body)
      }
      return Session(region, checked(response, Stage.LOGIN, region).optString("at").takeIf { it.isNotBlank() }
        ?: failure(Stage.LOGIN, region, null, null, "Brak tokenu sesji."), appId)
    } finally { body.fill(0) }
  }

  fun devices(session: Session): List<Device> {
    val list = checked(request(session.region, Stage.DEVICES, "Bearer " + session.token), Stage.DEVICES, session.region)
      .optJSONArray("thingList")
      ?: failure(Stage.DEVICES, session.region, null, null, "Brak listy urządzeń w odpowiedzi.")
    return (0 until list.length()).mapNotNull { i ->
      val d = list.optJSONObject(i)?.optJSONObject("itemData") ?: return@mapNotNull null
      val product = d.optString("productModel").ifBlank { d.optString("model") }
      val otaModel = d.optJSONObject("extra")?.optString("model").orEmpty().ifBlank { d.optString("model").ifBlank { product } }
      val version = d.optJSONObject("params")?.optString("fwVersion").orEmpty()
      val id = d.optString("deviceid")
      if (id.isBlank() || version.isBlank() || otaModel.isBlank()) null
      else Device(id, d.optString("name", product).ifBlank { otaModel }, product.ifBlank { otaModel }, otaModel, version)
    }
  }

  fun offers(session: Session, device: Device): List<Offer> {
    val body = JSONObject().put("deviceInfoList", JSONArray().put(JSONObject()
      .put("deviceid", device.id).put("model", device.otaModel).put("version", device.version)))
      .toString().toByteArray(Charsets.UTF_8)
    val list = checked(request(session.region, Stage.OTA, "Bearer " + session.token, body = body), Stage.OTA, session.region)
      .optJSONArray("otaInfoList") ?: return emptyList()
    val result = mutableListOf<Offer>()
    for (i in 0 until list.length()) {
      val row = list.optJSONObject(i) ?: continue
      if (row.optString("deviceid") != device.id) continue
      val version = row.optString("version")
      val bins = row.optJSONArray("binList") ?: continue
      for (j in 0 until bins.length()) {
        val bin = bins.optJSONObject(j) ?: continue
        val digest = bin.optString("digest").lowercase()
        val url = bin.optString("downloadUrl")
        if (digest.matches(Regex("[0-9a-f]{64}")) && url.isNotBlank())
          result.add(Offer(version, url, digest))
      }
    }
    return result.distinctBy { it.digest }
  }

  // Do not log paths, query strings, response bodies, or bearer credentials.
  private fun safeDownloadHost(url: URL): String =
    url.host.lowercase(java.util.Locale.ROOT).takeIf { it.matches(Regex("[a-z0-9.-]{1,253}")) } ?: "nieznany"

  class DownloadException internal constructor(message: String) : IllegalStateException(message)

  /** Archive original bytes only. Device compatibility is checked later by the local OTA importer. */
  fun downloadOffer(context: Context, offer: Offer, device: Device): Archive {
    var stage = "Adres firmware"
    try {
      val url = URL(offer.url)
      val host = url.host.lowercase(java.util.Locale.ROOT)
      val port = if (url.port == -1) url.defaultPort else url.port
      Log.i(TAG, "OTA download: start host=${safeDownloadHost(url)}, scheme=${url.protocol}, port=$port")
      // The authenticated HTTPS OTA API may return a legacy HTTP ROM URL.
      // Permit only the observed eWeLink OTA endpoint, never attach account credentials
      // or follow redirects, and require the API-provided SHA-256 before publishing bytes.
      val trustedHttps = url.protocol == "https" &&
        (host.endsWith(".coolkit.cc") || host.endsWith(".coolkit.cn"))
      val legacyRom = url.protocol == "http" && host == "52.57.99.135" &&
        port == 8088 && url.path.startsWith("/ota/rom/") &&
        url.path.split('/').none { it == "." || it == ".." }
      require(url.userInfo == null && (trustedHttps || legacyRom)) {
        "Serwer udostępnia nieobsługiwany adres. Pobierz plik zewnętrznym narzędziem i wybierz plik lokalny."
      }
      require(offer.digest.matches(Regex("[0-9a-f]{64}"))) { "Brak prawidłowej sumy SHA-256 firmware." }
      if (legacyRom) Log.i(TAG, "OTA download: dozwolony historyczny endpoint HTTP ROM; obowiązkowa kontrola SHA-256")
      stage = "Przygotowanie pobierania"
      check(Build.VERSION.SDK_INT >= 29) { "Zapis do Download/OTA wymaga Androida 10 lub nowszego." }
      val temp = File.createTempFile("sonoff_ota_", ".bin", context.cacheDir)
      try {
        stage = "Połączenie z serwerem"
        fun openDownload(target: URL): HttpURLConnection =
          (target.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15000
            readTimeout = 60000
          }
        var c = openDownload(url)
        try {
          var http = c.responseCode
          Log.i(TAG, "OTA download: HTTP $http")
          // Fallback documented by firmware-liberator (offered_firmware.py).
          // Only the already allowed legacy ROM endpoint, on HTTP 400, with the
          // ID of the device selected from the authenticated API. ts/sign are
          // legacy compatibility placeholders, not computed authentication.
          // Preserve any parameters supplied by the API; never replace a signature.
          if (http == 400 && legacyRom && url.ref == null &&
            device.id.matches(Regex("[0-9a-fA-F]{10}"))) {
            val original = Uri.parse(url.toExternalForm())
            val reserved = setOf("deviceid", "ts", "sign")
            if (original.queryParameterNames.none { it.lowercase(java.util.Locale.ROOT) in reserved }) {
              val retry = URL(original.buildUpon()
                .appendQueryParameter("deviceid", device.id)
                .appendQueryParameter("ts", "1")
                .appendQueryParameter("sign", "0")
                .build().toString())
              c.disconnect()
              Log.i(TAG, "OTA download: ponowienie ROM z parametrami zgodności urządzenia")
              c = openDownload(retry)
              http = c.responseCode
              Log.i(TAG, "OTA download: HTTP $http (ponowienie ROM)")
            }
          }
          if (http in 300..399) {
            val redirectHost = c.getHeaderField("Location")?.let {
              runCatching { safeDownloadHost(URL(url, it)) }.getOrNull()
            } ?: "nieznany"
            Log.w(TAG, "OTA download: przekierowanie do host=$redirectHost (zablokowane)")
          }
          check(http == 200) { "HTTP $http" }
          stage = "Pobieranie pliku"
          val digest = MessageDigest.getInstance("SHA-256")
          c.inputStream.use { input ->
            temp.outputStream().use { out ->
              val buffer = ByteArray(8192)
              var total = 0L
              while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                check(total <= LIMIT) { "Plik za duży" }
                digest.update(buffer, 0, n)
                out.write(buffer, 0, n)
              }
            }
          }
          stage = "Weryfikacja SHA-256"
          val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
          check(actual == offer.digest) { "Niezgodna suma SHA-256" }
          Log.i(TAG, "OTA download: SHA-256 zgodna, bytes=${temp.length()}")
        } finally { c.disconnect() }
        check(temp.length() > 0) { "Pusty plik firmware" }
        stage = "Zapis do Download/OTA"
        val result = archive(context, temp, device, offer)
        Log.i(TAG, "OTA download: zapis zakończony, bytes=${temp.length()}")
        return result
      } finally { temp.delete() }
    } catch (e: Exception) {
      val message = e.message.orEmpty()
      val detail = when {
        e is java.net.SocketTimeoutException -> "Przekroczono czas oczekiwania na odpowiedź."
        e is javax.net.ssl.SSLException -> "Błąd połączenia TLS."
        e is java.net.UnknownHostException -> "Nie można odnaleźć serwera."
        e is java.net.MalformedURLException -> "Nieprawidłowy adres firmware."
        e is SecurityException -> "Brak uprawnień do wykonania operacji."
        message.matches(Regex("HTTP [0-9]+")) ||
          message in setOf("Serwer udostępnia nieobsługiwany adres. Pobierz plik zewnętrznym narzędziem i wybierz plik lokalny.",
            "Zapis do Download/OTA wymaga Androida 10 lub nowszego.", "Niezgodna suma SHA-256", "Brak prawidłowej sumy SHA-256 firmware.",
            "Plik za duży", "Pusty plik firmware", "Nie można utworzyć pliku w Download/OTA.",
            "Nie można zapisać pliku w Download/OTA.", "Niepełny zapis pliku OTA.",
            "Nie można odczytać nazwy zapisanego pliku OTA.", "Nie można udostępnić pliku OTA.") -> message
        else -> "Nie udało się wykonać operacji (${e.javaClass.simpleName})."
      }
      Log.w(TAG, "OTA download: $stage – $detail")
      throw DownloadException("$stage: $detail")
    }
  }

  private fun archive(context: Context, source: File, device: Device, offer: Offer): Archive {
    fun clean(value: String) = value.trim().lowercase(java.util.Locale.ROOT)
      .replace(Regex("[^a-z0-9._-]+"), "-").trim('-', '.').take(60)
    // Only identify the container extension here; do not strip a BLE wrapper
    // or decide installation eligibility until the user imports the file.
    val header = if (source.length() >= 4) ByteArray(4).also { bytes ->
      java.io.DataInputStream(source.inputStream()).use { it.readFully(bytes) }
    } else ByteArray(0)
    val extension = if (header.contentEquals(byteArrayOf(0x1E, 0xF1.toByte(), 0xEE.toByte(), 0x0B))) "ota" else "bin"
    val model = clean(device.model).ifBlank { "firmware" }
    val version = clean(offer.version).ifBlank { "unknown" }
    val name = "${model}_v${version}_${offer.digest.take(12)}.$extension"
    val resolver = context.contentResolver
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, name)
      put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
      put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/OTA/")
      put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    // Never delete/overwrite an existing archive. MediaStore resolves name conflicts.
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
      ?: error("Nie można utworzyć pliku w Download/OTA.")
    try {
      source.inputStream().use { input ->
        (resolver.openOutputStream(uri, "w") ?: error("Nie można zapisać pliku w Download/OTA.")).use { output ->
          check(input.copyTo(output) == source.length()) { "Niepełny zapis pliku OTA." }
        }
      }
      val actualName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
      } ?: error("Nie można odczytać nazwy zapisanego pliku OTA.")
      val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
      check(resolver.update(uri, published, null, null) == 1) { "Nie można udostępnić pliku OTA." }
      return Archive(uri, "Download/OTA/$actualName", offer.digest)
    } catch (e: Exception) {
      runCatching { resolver.delete(uri, null, null) }
      throw e
    }
  }
}

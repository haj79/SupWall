package org.supla.android.features.supwall

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/** Shares only APKs from the internaltest variant's dedicated update cache. */
class PanelUpdateFileProvider : FileProvider()

internal data class PanelApkRelease(
  val versionCode: Long,
  val versionName: String,
  val tag: String,
  val sizeBytes: Long,
  val sha256: String
)

internal object PanelApkUpdate {
  private const val TEST_PACKAGE = "org.supwall.android.t"
  private const val REPO = "haj79/SupWall-Panel"
  private const val API = "https://api.github.com/repos/$REPO/releases?per_page=100"
  private const val RELEASE_ROOT = "https://github.com/$REPO/releases/download"
  private const val APK = "supwall-lite-internaltest.apk"
  private const val MANIFEST = "supwall-lite-update.json"
  private const val MAX_APK = 500L * 1024 * 1024
  private val testTag = Regex("^lite-test-v([1-9][0-9]{0,9})$")
  private val shaPattern = Regex("^[a-f0-9]{64}$")
  private val allowedHosts = setOf(
    "api.github.com", "github.com", "release-assets.githubusercontent.com",
    "objects.githubusercontent.com", "github-releases.githubusercontent.com"
  )

  @Suppress("DEPRECATION")
  private fun versionOf(info: PackageInfo): Long =
    if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

  @Suppress("DEPRECATION")
  fun installedVersion(context: Context): Long =
    versionOf(context.packageManager.getPackageInfo(context.packageName, 0))

  private fun requireTestPackage(context: Context) {
    check(context.packageName == TEST_PACKAGE) { "Aktualizacje testowe są dostępne tylko w SupWall Panel Lite (test)." }
  }

  /** Only deliberate, published Lite test prereleases are accepted; never Actions artifacts. */
  suspend fun check(context: Context): PanelApkRelease? = withContext(Dispatchers.IO) {
    requireTestPackage(context)
    val current = installedVersion(context)
    val releases = JSONArray(readText(API, 4 * 1024 * 1024))
    val candidates = (0 until releases.length()).mapNotNull { index ->
      val release = releases.optJSONObject(index) ?: return@mapNotNull null
      if (release.optBoolean("draft") || !release.optBoolean("prerelease")) return@mapNotNull null
      val tag = release.optString("tag_name")
      val code = testTag.matchEntire(tag)?.groupValues?.get(1)?.toLongOrNull() ?: return@mapNotNull null
      if (code <= current) return@mapNotNull null
      val assets = release.optJSONArray("assets") ?: return@mapNotNull null
      val names = (0 until assets.length()).mapNotNull { assets.optJSONObject(it)?.optString("name") }
      if (APK !in names || MANIFEST !in names) return@mapNotNull null
      tag to code
    }.sortedByDescending { it.second }
    val (tag, code) = candidates.firstOrNull() ?: return@withContext null
    val manifest = JSONObject(readText("$RELEASE_ROOT/$tag/$MANIFEST", 32 * 1024))
    val hash = manifest.optString("sha256").lowercase(Locale.ROOT)
    val size = manifest.optLong("sizeBytes", -1)
    val name = manifest.optString("versionName")
    check(manifest.optString("applicationId") == TEST_PACKAGE &&
      manifest.optString("apk") == APK && manifest.optLong("versionCode", -1) == code &&
      code > current && shaPattern.matches(hash) && size in 1..MAX_APK &&
      name.isNotBlank() && name.length <= 64
    ) { "Nieprawidłowa informacja o wydaniu testowym." }
    PanelApkRelease(code, name, tag, size, hash)
  }

  suspend fun download(
    context: Context,
    release: PanelApkRelease,
    onProgress: (Int) -> Unit
  ): File = withContext(Dispatchers.IO) {
    requireTestPackage(context)
    check(testTag.matchEntire(release.tag)?.groupValues?.get(1)?.toLongOrNull() == release.versionCode &&
      release.versionCode > installedVersion(context) &&
      release.sizeBytes in 1..MAX_APK && shaPattern.matches(release.sha256)) {
      "Nieprawidłowa wersja aktualizacji."
    }
    val directory = File(context.cacheDir, "panel-updates")
    check(directory.isDirectory || directory.mkdirs()) { "Nie można przygotować pamięci podręcznej." }
    val apk = File(directory, "update-${release.versionCode}.apk")
    val partial = File(directory, "update-${release.versionCode}.part")
    if (apk.isFile) {
      try {
        verify(context, apk, release)
        withContext(Dispatchers.Main) { onProgress(100) }
        return@withContext apk
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (_: Exception) {
        apk.delete()
      }
    }
    if (directory.usableSpace < release.sizeBytes + 8L * 1024 * 1024) {
      throw IOException("Za mało miejsca na pobranie APK.")
    }
    partial.delete()
    val connection = connect("$RELEASE_ROOT/${release.tag}/$APK")
    try {
      val digest = MessageDigest.getInstance("SHA-256")
      var total = 0L
      var lastPercent = -1
      connection.inputStream.use { input ->
        partial.outputStream().buffered().use { output ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            check(total <= release.sizeBytes) { "Rozmiar APK nie zgadza się z wydaniem." }
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            val percent = (total * 100 / release.sizeBytes).toInt()
            if (percent != lastPercent) {
              lastPercent = percent
              withContext(Dispatchers.Main) { onProgress(percent) }
            }
          }
        }
      }
      check(total == release.sizeBytes && hex(digest.digest()) == release.sha256) {
        "Suma kontrolna lub rozmiar APK nie zgadza się z wydaniem."
      }
      check(partial.renameTo(apk)) { "Nie można zapisać pobranego APK." }
      try {
        verify(context, apk, release)
      } catch (e: Exception) {
        apk.delete()
        throw e
      }
      // Only remove obsolete APKs belonging to this feature's private cache.
      directory.listFiles()?.filter { it != apk && it.name.matches(Regex("update-[0-9]+\\.(apk|part)")) }
        ?.forEach { it.delete() }
      apk
    } finally {
      connection.disconnect()
      partial.delete()
    }
  }

  suspend fun verify(context: Context, apk: File, release: PanelApkRelease) = withContext(Dispatchers.IO) {
    requireTestPackage(context)
    check(apk.isFile && apk.length() == release.sizeBytes) { "Pobrany APK jest niekompletny." }
    val digest = MessageDigest.getInstance("SHA-256")
    apk.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        ensureActive()
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    check(hex(digest.digest()) == release.sha256) { "Suma kontrolna APK jest nieprawidłowa." }
    verifyPackage(context, apk, release)
  }

  @Suppress("DEPRECATION")
  private fun verifyPackage(context: Context, apk: File, release: PanelApkRelease) {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(context.packageName, flags)
    val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags)
      ?: error("Android nie rozpoznaje pobranego APK.")
    check(candidate.packageName == context.packageName && candidate.packageName == TEST_PACKAGE &&
      versionOf(candidate) == release.versionCode && versionOf(candidate) > versionOf(installed)) {
      "APK ma inny identyfikator aplikacji lub nieprawidłowy numer wersji."
    }
    val existingSigners = signers(installed)
    val updateSigners = signers(candidate)
    check(existingSigners.isNotEmpty() && existingSigners == updateSigners) {
      "Podpis APK jest inny niż podpis zainstalowanej aplikacji. Aktualizacja została zablokowana."
    }
  }

  @Suppress("DEPRECATION")
  private fun signers(info: PackageInfo): Set<String> {
    val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
    return signatures.orEmpty().map {
      hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
    }.toSet()
  }

  /** Returns false when Android first needs the user's per-app installation permission. */
  fun openInstaller(context: Context, apk: File): Boolean {
    requireTestPackage(context)
    if (!context.packageManager.canRequestPackageInstalls()) {
      context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      return false
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
    context.startActivity(Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "application/vnd.android.package-archive")
      clipData = ClipData.newRawUri("SupWall Panel update", uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    })
    return true
  }

  private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

  private suspend fun readText(url: String, limit: Int): String {
    val connection = connect(url)
    try {
      connection.inputStream.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
          kotlinx.coroutines.currentCoroutineContext().ensureActive()
          val count = input.read(buffer)
          if (count < 0) break
          check(output.size() + count <= limit) { "Odpowiedź serwera jest zbyt duża." }
          output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
      }
    } finally {
      connection.disconnect()
    }
  }

  /** GitHub assets may redirect to its CDN. Never follow cleartext or arbitrary hosts. */
  private fun connect(address: String): HttpURLConnection {
    var url = URL(address)
    repeat(6) {
      check(url.protocol == "https" && url.host.lowercase(Locale.ROOT) in allowedHosts &&
        url.userInfo == null && (url.port == -1 || url.port == 443)) { "Niedozwolony adres aktualizacji." }
      val connection = (url.openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "SupWall-Panel-Lite-Update")
        setRequestProperty("Accept-Encoding", "identity")
        if (url.host == "api.github.com") setRequestProperty("Accept", "application/vnd.github+json")
      }
      val code = try { connection.responseCode } catch (e: Exception) {
        connection.disconnect()
        throw e
      }
      if (code == 200) return connection
      val redirect = connection.getHeaderField("Location")
      connection.disconnect()
      if (code in listOf(301, 302, 303, 307, 308) && redirect != null) {
        url = URL(url, redirect)
      } else {
        throw IOException("GitHub: HTTP $code")
      }
    }
    throw IOException("Zbyt wiele przekierowań pobrania.")
  }
}

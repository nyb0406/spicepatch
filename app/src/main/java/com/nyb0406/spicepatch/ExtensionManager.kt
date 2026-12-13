package com.nyb0406.spicepatch

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

data class TargetAppInfo(
    val appName: String,
    val packageName: String,
    val versionName: String,
    val baseApkPath: String,
    val splitApkPaths: List<String>,
    val isInstalledApp: Boolean
)

data class PatchExtension(
    val id: String,
    val name: String,
    val description: String,
    val targetPackage: String,
    val source: String,
    val filePath: String,
    val enabled: Boolean
)

object ExtensionManager {
    const val SPOTIFY_PACKAGE = "com.spotify.music"
    const val SOURCE_BUILT_IN = "built-in"
    const val SOURCE_FILE = "file"
    const val SOURCE_URL = "url"

    private const val EXTENSIONS_DIR = "extensions"
    private const val REGISTRY_FILE = "registry.json"
    private const val DEFAULT_ADBLOCK_FILE = "spotify_adblock.json"
    private const val DEFAULT_ADBLOCK_ID = "spotify_adblock"
    private const val DEFAULT_ADBLOCK_SCHEMA_VERSION = 3
    private const val PICKED_APK_CACHE_DIR = "picked_apks"
    private const val NETWORK_TIMEOUT_MS = 15_000
    private val SUPPORTED_FILE_EXTENSIONS = setOf("json", "zip", "dex", "jar")

    private val registryLock = Any()

    fun getInstalledApps(context: Context): List<TargetAppInfo> {
        val pm = context.packageManager
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }

        val apps = ArrayList<TargetAppInfo>()
        for (pkgInfo in packages) {
            val appInfo = pkgInfo.applicationInfo ?: continue
            val pkgName = pkgInfo.packageName
            if (pkgName == context.packageName) continue

            val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystemApp && pkgName != SPOTIFY_PACKAGE) continue

            val basePath = appInfo.sourceDir
            if (basePath.isNullOrBlank()) continue

            val label = runCatching { appInfo.loadLabel(pm).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkgName

            apps.add(
                TargetAppInfo(
                    appName = label,
                    packageName = pkgName,
                    versionName = pkgInfo.versionName ?: "unknown",
                    baseApkPath = basePath,
                    splitApkPaths = appInfo.splitSourceDirs?.toList() ?: emptyList(),
                    isInstalledApp = true
                )
            )
        }

        return apps.sortedWith(
            compareBy<TargetAppInfo> { it.packageName != SPOTIFY_PACKAGE }
                .thenBy { it.appName.lowercase(Locale.ROOT) }
        )
    }

    fun inspectStorageApk(context: Context, uri: Uri): TargetAppInfo? {
        val cacheFolder = File(context.cacheDir, PICKED_APK_CACHE_DIR).apply { mkdirs() }
        cacheFolder.listFiles()?.forEach { it.delete() }

        val displayName = resolveDisplayName(context, uri)
            ?.let(::sanitizeFileName)
            ?.takeIf { it.lowercase(Locale.ROOT).endsWith(".apk") }
            ?: "picked_target.apk"

        val destFile = File(cacheFolder, "${System.currentTimeMillis()}_$displayName")
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
                true
            } ?: false
        }.getOrDefault(false)

        if (!copied || !destFile.exists() || destFile.length() == 0L) {
            destFile.delete()
            return null
        }

        val pm = context.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(destFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(destFile.absolutePath, 0)
        }

        if (pkgInfo == null) {
            destFile.delete()
            return null
        }

        val appInfo = pkgInfo.applicationInfo
        val appName = if (appInfo != null) {
            appInfo.sourceDir = destFile.absolutePath
            appInfo.publicSourceDir = destFile.absolutePath
            runCatching { appInfo.loadLabel(pm).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkgInfo.packageName
        } else {
            pkgInfo.packageName
        }

        return TargetAppInfo(
            appName = appName,
            packageName = pkgInfo.packageName,
            versionName = pkgInfo.versionName ?: "unknown",
            baseApkPath = destFile.absolutePath,
            splitApkPaths = emptyList(),
            isInstalledApp = false
        )
    }

    fun loadExtensions(context: Context): List<PatchExtension> = synchronized(registryLock) {
        val dir = ensureExtensionsDir(context)
        val registryFile = File(dir, REGISTRY_FILE)
        if (!registryFile.exists()) {
            return@synchronized initializeDefaultRegistry(dir, registryFile)
        }
        upgradeBuiltInSpotifyAdblockIfNeeded(dir)
        return@synchronized readRegistry(registryFile)
    }

    fun setExtensionEnabled(
        context: Context,
        extensionId: String,
        enabled: Boolean
    ): List<PatchExtension> = synchronized(registryLock) {
        val current = loadExtensions(context)
        val updated = current.map { ext ->
            if (ext.id == extensionId) ext.copy(enabled = enabled) else ext
        }
        writeRegistry(File(ensureExtensionsDir(context), REGISTRY_FILE), updated)
        return@synchronized updated
    }

    fun isCompatible(ext: PatchExtension, target: TargetAppInfo?): Boolean {
        if (target == null) return true
        val ruleTarget = ext.targetPackage.trim()
        return ruleTarget.isEmpty() ||
            ruleTarget == "*" ||
            ruleTarget.equals(target.packageName, ignoreCase = true)
    }

    fun importFromUri(context: Context, uri: Uri): Result<PatchExtension> {
        return runCatching {
            val rawName = resolveDisplayName(context, uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "extension"
            val mimeType = context.contentResolver.getType(uri)
            val extType = detectSupportedExtension(rawName, mimeType)
                ?: throw IllegalArgumentException("Unsupported file type. Select .json, .zip, .dex, or .jar.")

            val dir = ensureExtensionsDir(context)
            val safeName = ensureFileExtension(sanitizeFileName(rawName), extType)
            val destFile = createUniqueExtensionFile(dir, safeName)

            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
                true
            } ?: false

            if (!copied || !destFile.exists() || destFile.length() == 0L) {
                destFile.delete()
                throw IOException("Unable to read selected file.")
            }

            try {
                val metadata = parseExtensionMetadata(destFile, extType)
                registerImportedExtension(
                    context = context,
                    file = destFile,
                    metadata = metadata,
                    source = SOURCE_FILE
                )
            } catch (t: Throwable) {
                destFile.delete()
                throw t
            }
        }
    }

    fun importFromUrl(context: Context, urlString: String): Result<PatchExtension> {
        return runCatching {
            val trimmedUrl = urlString.trim()
            val parsedUri = trimmedUrl.toUri()
            val scheme = parsedUri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("URL must start with http:// or https://")
            }
            if (parsedUri.host.isNullOrBlank()) {
                throw IllegalArgumentException("Invalid URL host.")
            }

            val connection = (URL(trimmedUrl).openConnection() as? HttpURLConnection)
                ?: throw IOException("Failed to open HTTP connection.")

            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = NETWORK_TIMEOUT_MS
                connection.readTimeout = NETWORK_TIMEOUT_MS
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "SpicePatch/1.0")
                connection.connect()

                val code = connection.responseCode
                if (code !in 200..299) {
                    val msg = connection.responseMessage.orEmpty()
                    throw IOException("HTTP $code ${msg.ifBlank { "request failed" }}".trim())
                }

                val dispositionName = parseContentDispositionFileName(
                    connection.getHeaderField("Content-Disposition")
                )
                val urlFileName = parsedUri.lastPathSegment?.substringAfterLast('/')
                val rawName = dispositionName ?: urlFileName ?: "remote_extension"
                val contentType = connection.contentType?.substringBefore(';')?.trim()
                val extType = detectSupportedExtension(rawName, contentType)
                    ?: throw IllegalArgumentException(
                        "Unsupported remote file type. Expected .json, .zip, .dex, or .jar."
                    )

                val dir = ensureExtensionsDir(context)
                val safeName = ensureFileExtension(sanitizeFileName(rawName), extType)
                val destFile = createUniqueExtensionFile(dir, safeName)

                try {
                    connection.inputStream.use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    if (!destFile.exists() || destFile.length() == 0L) {
                        throw IOException("Downloaded file is empty.")
                    }

                    val metadata = parseExtensionMetadata(destFile, extType)
                    registerImportedExtension(
                        context = context,
                        file = destFile,
                        metadata = metadata,
                        source = SOURCE_URL
                    )
                } catch (t: Throwable) {
                    destFile.delete()
                    throw t
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    fun deleteExtension(context: Context, ext: PatchExtension): List<PatchExtension> =
        synchronized(registryLock) {
            val dir = ensureExtensionsDir(context)
            val current = loadExtensions(context)
            val updated = current.filterNot { it.id == ext.id }
            writeRegistry(File(dir, REGISTRY_FILE), updated)

            val targetFile = File(ext.filePath)
            val inExtensionsDir = runCatching {
                targetFile.canonicalPath.startsWith(dir.canonicalPath + File.separator)
            }.getOrDefault(false)
            if (inExtensionsDir &&
                targetFile.name != REGISTRY_FILE &&
                targetFile.name != DEFAULT_ADBLOCK_FILE &&
                targetFile.exists()
            ) {
                targetFile.delete()
            }
            return@synchronized updated
        }

    private fun registerImportedExtension(
        context: Context,
        file: File,
        metadata: ExtensionMetadata,
        source: String
    ): PatchExtension = synchronized(registryLock) {
        val current = loadExtensions(context)
        val extension = PatchExtension(
            id = metadata.id ?: "ext_${UUID.randomUUID().toString().take(8)}",
            name = metadata.name,
            description = metadata.description,
            targetPackage = metadata.targetPackage,
            source = source,
            filePath = file.absolutePath,
            enabled = true
        )
        // Ensure unique ID even if a JSON specifies an existing ID
        val finalExt = if (current.any { it.id == extension.id }) {
            extension.copy(id = "${extension.id}_${UUID.randomUUID().toString().take(4)}")
        } else {
            extension
        }
        val updated = current + finalExt
        writeRegistry(File(ensureExtensionsDir(context), REGISTRY_FILE), updated)
        return@synchronized finalExt
    }

    private fun ensureExtensionsDir(context: Context): File {
        return File(context.filesDir, EXTENSIONS_DIR).apply { mkdirs() }
    }

    private fun initializeDefaultRegistry(dir: File, registryFile: File): List<PatchExtension> {
        val adblockFile = File(dir, DEFAULT_ADBLOCK_FILE)
        adblockFile.writeText(buildDefaultSpotifyAdblockJson().toString(2))

        val defaultExtension = PatchExtension(
            id = DEFAULT_ADBLOCK_ID,
            name = "Spotify Safe AdBlock",
            description = "Blocks Spotify ad endpoints and Google Mobile Ads loaders without modifying account attributes.",
            targetPackage = SPOTIFY_PACKAGE,
            source = SOURCE_BUILT_IN,
            filePath = adblockFile.absolutePath,
            enabled = true
        )
        val initialList = listOf(defaultExtension)
        writeRegistry(registryFile, initialList)
        return initialList
    }

    private fun upgradeBuiltInSpotifyAdblockIfNeeded(dir: File) {
        val adblockFile = File(dir, DEFAULT_ADBLOCK_FILE)
        val needsUpgrade = if (!adblockFile.exists()) {
            true
        } else {
            val schemaVersion = runCatching {
                JSONObject(adblockFile.readText()).optInt("schemaVersion", 0)
            }.getOrDefault(0)
            schemaVersion < DEFAULT_ADBLOCK_SCHEMA_VERSION
        }
        if (needsUpgrade) {
            adblockFile.writeText(buildDefaultSpotifyAdblockJson().toString(2))
        }
    }

    private fun buildDefaultSpotifyAdblockJson(): JSONObject {
        val replaceRules = listOf(
            "ad-logic/prefetch" to "invalid-al/prefetch",
            "ad-logic/state" to "invalid-al/state",
            "/ad-logic/" to "/invalid-al/",
            "ad-logic/" to "invalid-al/",
            "/ads/v1/" to "/inv/v1/",
            "/ads/v2/" to "/inv/v2/",
            "/ads/v3/" to "/inv/v3/",
            "ads/v2/config" to "inv/v2/config",
            "ads/v3/ads" to "inv/v3/ads",
            "gabo-receiver-service" to "invalid-receiver",
            "sponsored-recommendations.spotify.com" to "127.0.0.1",
            "sponsoredplaylist/v1/sponsored" to "invalidplaylist/v1/invalid",
            "ads.spotify.com" to "127.0.0.1",
            "adeventtracker.spotify.com" to "127.0.0.1",
            "ads-fa.spotify.com" to "127.0.0.1",
            "analytics.spotify.com" to "127.0.0.1",
            "audio-ak-spotify-com.akamaized.net/ad/" to "127.0.0.1/",
            "pagead2.googlesyndication.com" to "127.0.0.1",
            "googleads.g.doubleclick.net" to "127.0.0.1",
            "pubads.g.doubleclick.net" to "127.0.0.1"
        )

        val nativeReplaceRules = listOf(
            "ad-logic/prefetch" to "no-logic/prefetch",
            "ad-logic/state/config" to "no-logic/state/config",
            "ad-logic/v3/config" to "no-logic/v3/config",
            "ads/v2/config" to "xxx/v2/config",
            "ads/v3/ads" to "xxx/v3/xxx",
            "https://spclient.wg.spotify.com/gabo-receiver-service" to
                "https://127.0.0.1/invalid-gabo-receiver-service-00000"
        )

        val rulesArray = JSONArray()
        for ((target, replacement) in replaceRules) {
            rulesArray.put(
                JSONObject().apply {
                    put("type", "replace_string")
                    put("find", target)
                    put("replace", replacement)
                }
            )
        }
        for ((target, replacement) in nativeReplaceRules) {
            rulesArray.put(
                JSONObject().apply {
                    put("type", "replace_native_string")
                    put("soName", "liborbit-jni-spotify.so")
                    put("find", target)
                    put("replace", replacement)
                }
            )
        }
        for (method in listOf("loadAd", "load")) {
            rulesArray.put(
                JSONObject().apply {
                    put("type", "method_return_void")
                    put("classContains", "com/google/android/gms/ads/")
                    put("methodName", method)
                }
            )
        }

        return JSONObject().apply {
            put("schemaVersion", DEFAULT_ADBLOCK_SCHEMA_VERSION)
            put("id", DEFAULT_ADBLOCK_ID)
            put("name", "Spotify Safe AdBlock")
            put(
                "description",
                "Blocks Spotify ad endpoints and Google Mobile Ads loaders without modifying account attributes."
            )
            put("targetPackage", SPOTIFY_PACKAGE)
            put("rules", rulesArray)
        }
    }

    private fun readRegistry(registryFile: File): List<PatchExtension> {
        val text = runCatching { registryFile.readText() }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val list = ArrayList<PatchExtension>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val filePath = obj.optString("filePath")
            if (filePath.isBlank() || !File(filePath).exists()) continue
            list.add(
                PatchExtension(
                    id = obj.optString("id"),
                    name = obj.optString("name"),
                    description = obj.optString("description"),
                    targetPackage = obj.optString("targetPackage", "*").ifBlank { "*" },
                    source = obj.optString("source", SOURCE_FILE),
                    filePath = filePath,
                    enabled = obj.optBoolean("enabled", true)
                )
            )
        }
        return list
    }

    private fun writeRegistry(registryFile: File, extensions: List<PatchExtension>) {
        val array = JSONArray()
        for (ext in extensions) {
            array.put(
                JSONObject().apply {
                    put("id", ext.id)
                    put("name", ext.name)
                    put("description", ext.description)
                    put("targetPackage", ext.targetPackage)
                    put("source", ext.source)
                    put("filePath", ext.filePath)
                    put("enabled", ext.enabled)
                }
            )
        }
        registryFile.writeText(array.toString(2))
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun detectSupportedExtension(fileName: String, mimeType: String?): String? {
        val extFromName = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extFromName in SUPPORTED_FILE_EXTENSIONS) {
            return extFromName
        }
        return when (mimeType?.lowercase(Locale.ROOT)) {
            "application/json", "text/json" -> "json"
            "application/zip", "application/x-zip-compressed" -> "zip"
            "application/java-archive" -> "jar"
            else -> null
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
        return cleaned.ifBlank { "extension" }
    }

    private fun ensureFileExtension(fileName: String, extType: String): String {
        return if (fileName.lowercase(Locale.ROOT).endsWith(".$extType")) {
            fileName
        } else {
            "$fileName.$extType"
        }
    }

    private fun createUniqueExtensionFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists() &&
            fileName != REGISTRY_FILE &&
            fileName != DEFAULT_ADBLOCK_FILE
        ) {
            return candidate
        }
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "")
        var index = 1
        while (true) {
            val numberedName = if (ext.isNotEmpty()) "${base}_$index.$ext" else "${base}_$index"
            candidate = File(dir, numberedName)
            if (!candidate.exists()) return candidate
            index++
        }
    }

    private fun parseContentDispositionFileName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename\*?=(?:UTF-8''|"?)([^";]+)""", RegexOption.IGNORE_CASE)
            .find(header)
        return match?.groupValues?.getOrNull(1)?.trim()?.trim('"')
    }

    private data class ExtensionMetadata(
        val id: String?,
        val name: String,
        val description: String,
        val targetPackage: String
    )

    private fun parseExtensionMetadata(file: File, extType: String): ExtensionMetadata {
        val fallbackName = file.nameWithoutExtension
        return when (extType) {
            "json" -> {
                val obj = runCatching { JSONObject(file.readText()) }
                    .getOrElse {
                        throw IllegalArgumentException("Invalid JSON extension file.")
                    }
                ExtensionMetadata(
                    id = obj.optString("id").takeIf { it.isNotBlank() },
                    name = obj.optString("name").ifBlank { fallbackName },
                    description = obj.optString("description")
                        .ifBlank { "Imported JSON patch rules" },
                    targetPackage = obj.optString("targetPackage").ifBlank { "*" }
                )
            }

            "zip" -> {
                val manifestJson = ZipFile(file).use { zip ->
                    val entry = zip.entries().asSequence().firstOrNull { entry ->
                        !entry.isDirectory &&
                            (entry.name.equals("manifest.json", ignoreCase = true) ||
                                entry.name.endsWith("/manifest.json", ignoreCase = true))
                    }
                    entry?.let {
                        val text = zip.getInputStream(it).bufferedReader().use { reader ->
                            reader.readText()
                        }
                        runCatching { JSONObject(text) }.getOrNull()
                    }
                }
                if (manifestJson != null) {
                    ExtensionMetadata(
                        id = manifestJson.optString("id").takeIf { it.isNotBlank() },
                        name = manifestJson.optString("name").ifBlank { fallbackName },
                        description = manifestJson.optString("description")
                            .ifBlank { "Imported ZIP patch bundle" },
                        targetPackage = manifestJson.optString("targetPackage").ifBlank { "*" }
                    )
                } else {
                    ExtensionMetadata(
                        id = null,
                        name = fallbackName,
                        description = "Imported ZIP patch bundle",
                        targetPackage = "*"
                    )
                }
            }

            "dex" -> ExtensionMetadata(
                id = null,
                name = fallbackName,
                description = "Imported DEX bytecode extension",
                targetPackage = "*"
            )

            "jar" -> ExtensionMetadata(
                id = null,
                name = fallbackName,
                description = "Imported JAR patch extension",
                targetPackage = "*"
            )

            else -> throw IllegalArgumentException("Unsupported extension format: $extType")
        }
    }
}

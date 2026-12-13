package com.nyb0406.spicepatch

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import com.android.apksig.ApkSigner
import com.android.apksig.KeyConfig
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.ReferenceType
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.DexFile
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction31c
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.value.AnnotationEncodedValue
import com.android.tools.smali.dexlib2.iface.value.ArrayEncodedValue
import com.android.tools.smali.dexlib2.iface.value.EncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.rewriter.DexRewriter
import com.android.tools.smali.dexlib2.rewriter.EncodedValueRewriter
import com.android.tools.smali.dexlib2.rewriter.InstructionRewriter
import com.android.tools.smali.dexlib2.rewriter.MethodRewriter
import com.android.tools.smali.dexlib2.rewriter.Rewriter
import com.android.tools.smali.dexlib2.rewriter.RewriterModule
import com.android.tools.smali.dexlib2.rewriter.Rewriters
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class PatchOutput(
    val signedApks: List<File>,
    val totalHits: Int,
    val patchedDexCount: Int,
    val nativeHits: Int = 0,
    val patchedSoCount: Int = 0
)

private sealed interface PatchRule {
    data class ReplaceString(
        val find: String,
        val replace: String
    ) : PatchRule

    data class ReplaceNativeString(
        val soName: String,
        val find: String,
        val replace: String
    ) : PatchRule

    data class MethodReturnVoid(
        val classContains: String,
        val methodName: String
    ) : PatchRule

    data class MethodReturnFalse(
        val classContains: String,
        val methodName: String
    ) : PatchRule

    data class MethodWithStringReturnVoid(
        val containsString: String,
        val excludeClassContains: String
    ) : PatchRule

    data class MethodWithStringReturnFalse(
        val containsString: String,
        val excludeClassContains: String
    ) : PatchRule
}

private class NativeByteRule(
    val soName: String,
    val findBytes: ByteArray,
    val replaceBytes: ByteArray
)

private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
    var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        out.write(b)
        bytesWritten++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        bytesWritten += len.toLong()
    }
}

private data class SigningMaterial(
    val privateKey: PrivateKey,
    val certificate: X509Certificate
)

object ApkPatchEngine {
    private const val WORK_DIR_NAME = "spicepatch_work"
    private const val SCAN_DIR_NAME = "spicepatch_scan"
    private const val PATCHED_APKS_DIR = "patched_apks"
    private const val KEYSTORE_FILE = "spicepatch_keystore.p12"
    private const val KEYSTORE_ALIAS = "spicepatch"
    private val KEYSTORE_PASSWORD = "spicepatch".toCharArray()
    private const val MIN_SDK_VERSION = 26
    private const val IO_BUFFER_SIZE = 64 * 1024
    private const val NATIVE_CHUNK_SIZE = 256 * 1024
    private const val ZIP_LOCAL_FILE_HEADER_BASE_BYTES = 30L
    private const val SO_ALIGNMENT_BYTES = 16384L
    private const val DEFAULT_STORED_ALIGNMENT_BYTES = 4L
    private const val TARGET_NATIVE_SO_PATH = "lib/arm64-v8a/liborbit-jni-spotify.so"
    private const val MAX_REPORT_STRING_LEN = 140
    private const val MAX_DEX_REPORT_HITS = 120
    private const val MAX_NATIVE_REPORT_HITS = 60

    private val DEX_AD_KEYWORDS = listOf(
        "ad-logic",
        "ads/v1",
        "ads/v2",
        "ads/v3",
        "ad_slot",
        "adslot",
        "adbreak",
        "ad-event",
        "adevent",
        "gabo-receiver",
        "ads.spotify",
        "ads-fa",
        "sponsored",
        "doubleclick",
        "googlesyndication",
        "preroll",
        "midroll",
        "audio-ak-spotify"
    )

    private val NATIVE_AD_KEYWORDS = listOf(
        "ad-logic",
        "ads/v",
        "ad_slot",
        "gabo-receiver",
        "adevent",
        "ads.spotify",
        "ads-fa"
    )

    fun patchAndSignTarget(
        context: Context,
        target: TargetAppInfo,
        extensions: List<PatchExtension>,
        onProgress: (String) -> Unit
    ): PatchOutput {
        val activeExtensions = extensions.filter {
            it.enabled && ExtensionManager.isCompatible(it, target)
        }
        val parsedRules = parseRulesFromExtensions(activeExtensions)
        val stringRules = parsedRules.filterIsInstance<PatchRule.ReplaceString>()
        val nativeRules = parsedRules
            .filterIsInstance<PatchRule.ReplaceNativeString>()
            .mapNotNull { rule ->
                val findBytes = rule.find.toByteArray(Charsets.UTF_8)
                val replaceBytes = rule.replace.toByteArray(Charsets.UTF_8)
                if (findBytes.isNotEmpty() && findBytes.size == replaceBytes.size) {
                    NativeByteRule(rule.soName, findBytes, replaceBytes)
                } else {
                    null
                }
            }
        val methodRules = parsedRules.filter {
            it !is PatchRule.ReplaceString && it !is PatchRule.ReplaceNativeString
        }

        val workDir = File(context.cacheDir, WORK_DIR_NAME).apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        val safePackageDirName = target.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outDir = File(context.filesDir, "$PATCHED_APKS_DIR/$safePackageDirName").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        try {
            onProgress("Copying base APK to workspace...")
            val rawBaseFile = File(target.baseApkPath)
            if (!rawBaseFile.exists()) {
                throw IllegalStateException("Base APK not found: ${target.baseApkPath}")
            }
            val origBaseCopy = File(workDir, "orig_base.apk")
            copyFileStreaming(rawBaseFile, origBaseCopy)

            val patchedDexFiles = LinkedHashMap<String, File>()
            var totalHits = 0
            var patchedDexCount = 0

            val dexContainer = DexFileFactory.loadDexContainer(origBaseCopy, Opcodes.getDefault())
            val dexEntryNames = dexContainer.dexEntryNames
            val totalDexEntries = dexEntryNames.size

            dexEntryNames.forEachIndexed { index, entryName ->
                onProgress("Inspecting $entryName (${index + 1}/$totalDexEntries)...")
                val dexEntry = dexContainer.getEntry(entryName) ?: return@forEachIndexed
                val dexFile = dexEntry.dexFile

                val hitsInDex = countDexHits(dexFile, stringRules, methodRules)
                if (hitsInDex > 0) {
                    onProgress("Patching $entryName ($hitsInDex hits)...")
                    val rewrittenDex = rewriteDexFile(dexFile, stringRules, methodRules)
                    val outDexFile = File(workDir, "patched_dex_$patchedDexCount.dex")
                    DexFileFactory.writeDexFile(outDexFile.absolutePath, rewrittenDex)
                    patchedDexFiles[entryName] = outDexFile
                    patchedDexCount++
                    totalHits += hitsInDex
                }
            }

            val (basePatchedSoFiles, baseNativeHits) = patchNativeLibrariesInApk(
                sourceApk = origBaseCopy,
                nativeRules = nativeRules,
                workDir = workDir,
                prefix = "base",
                onProgress = onProgress
            )
            var totalNativeHits = baseNativeHits
            var patchedSoCount = basePatchedSoFiles.size

            onProgress("Rebuilding & zip-aligning base APK...")
            val unsignedBase = File(workDir, "unsigned_base.apk")
            rebuildAndAlignApk(
                sourceApk = origBaseCopy,
                outputApk = unsignedBase,
                replacedEntries = patchedDexFiles + basePatchedSoFiles,
                workDir = workDir
            )

            onProgress("Preparing local signing certificate...")
            val signingMaterial = loadOrCreateSigningMaterial(context)

            onProgress("Signing base APK...")
            val signedBase = File(outDir, "base.apk")
            signApk(unsignedBase, signedBase, signingMaterial)

            val signedOutputs = ArrayList<File>(1 + target.splitApkPaths.size)
            signedOutputs.add(signedBase)

            val totalSplits = target.splitApkPaths.size
            target.splitApkPaths.forEachIndexed { index, splitPath ->
                onProgress("Inspecting & aligning split ${index + 1}/$totalSplits...")
                val splitSource = File(splitPath)
                if (!splitSource.exists()) {
                    throw IllegalStateException("Split APK not found: $splitPath")
                }
                val origSplitCopy = File(workDir, "orig_split_$index.apk")
                copyFileStreaming(splitSource, origSplitCopy)

                val (splitPatchedSoFiles, splitNativeHits) = patchNativeLibrariesInApk(
                    sourceApk = origSplitCopy,
                    nativeRules = nativeRules,
                    workDir = workDir,
                    prefix = "split_$index",
                    onProgress = onProgress
                )
                totalNativeHits += splitNativeHits
                patchedSoCount += splitPatchedSoFiles.size

                onProgress("Aligning & signing split ${index + 1}/$totalSplits...")
                val unsignedSplit = File(workDir, "unsigned_split_$index.apk")
                rebuildAndAlignApk(
                    sourceApk = origSplitCopy,
                    outputApk = unsignedSplit,
                    replacedEntries = splitPatchedSoFiles,
                    workDir = workDir
                )

                val signedSplit = File(outDir, "split_$index.apk")
                signApk(unsignedSplit, signedSplit, signingMaterial)
                signedOutputs.add(signedSplit)
            }

            onProgress(
                "Patched & signed! $totalHits DEX hits + $totalNativeHits native .so hits " +
                    "($patchedDexCount DEX, $patchedSoCount .so) • ${signedOutputs.size} APK(s) ready."
            )
            return PatchOutput(
                signedApks = signedOutputs,
                totalHits = totalHits,
                patchedDexCount = patchedDexCount,
                nativeHits = totalNativeHits,
                patchedSoCount = patchedSoCount
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    fun promptUninstallOriginal(context: Context, packageName: String) {
        val intent = Intent(Intent.ACTION_DELETE, "package:$packageName".toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun canInstallUnknownApps(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun openUnknownAppsSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri()
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun installApks(context: Context, apkFiles: List<File>) {
        if (apkFiles.isEmpty()) {
            InstallStatusBus.post("Install failed: no APK files to install.")
            return
        }
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        var session: PackageInstaller.Session? = null
        try {
            val sessionId = packageInstaller.createSession(params)
            session = packageInstaller.openSession(sessionId)

            val buffer = ByteArray(IO_BUFFER_SIZE)
            for (apkFile in apkFiles) {
                session.openWrite(apkFile.name, 0L, apkFile.length()).use { out ->
                    apkFile.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                    session.fsync(out)
                }
            }

            val callbackIntent = Intent(context, InstallResultReceiver::class.java)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                sessionId,
                callbackIntent,
                flags
            )
            session.commit(pendingIntent.intentSender)
            session.close()
        } catch (t: Throwable) {
            runCatching { session?.abandon() }
            runCatching { session?.close() }
            InstallStatusBus.post("Install failed: ${t.message ?: "Unable to start install session"}")
        }
    }

    fun scanTargetAdStrings(
        context: Context,
        target: TargetAppInfo,
        onProgress: (String) -> Unit
    ): String {
        val scanDir = File(context.cacheDir, SCAN_DIR_NAME).apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        try {
            val rawBase = File(target.baseApkPath)
            if (!rawBase.exists()) {
                throw IllegalStateException("Base APK not found: ${target.baseApkPath}")
            }
            onProgress("Copying base APK for ad-string scan...")
            val tempBase = File(scanDir, "scan_base.apk")
            copyFileStreaming(rawBase, tempBase)

            val dexHits = LinkedHashSet<String>()
            val container = DexFileFactory.loadDexContainer(tempBase, Opcodes.getDefault())
            val dexNames = container.dexEntryNames
            val totalDex = dexNames.size

            dexNames.forEachIndexed { idx, entryName ->
                onProgress("Scanning $entryName (${idx + 1}/$totalDex)...")
                val dexEntry = container.getEntry(entryName) ?: return@forEachIndexed
                val dexFile = dexEntry.dexFile
                for (classDef in dexFile.classes) {
                    forEachAnnotationString(classDef.annotations) { str ->
                        recordMatchedScanString(str, DEX_AD_KEYWORDS, dexHits)
                    }
                    for (field in classDef.fields) {
                        forEachAnnotationString(field.annotations) { str ->
                            recordMatchedScanString(str, DEX_AD_KEYWORDS, dexHits)
                        }
                        forEachEncodedValueString(field.initialValue) { str ->
                            recordMatchedScanString(str, DEX_AD_KEYWORDS, dexHits)
                        }
                    }
                    for (method in classDef.methods) {
                        forEachAnnotationString(method.annotations) { str ->
                            recordMatchedScanString(str, DEX_AD_KEYWORDS, dexHits)
                        }
                        for (param in method.parameters) {
                            forEachAnnotationString(param.annotations) { str ->
                                recordMatchedScanString(str, DEX_AD_KEYWORDS, dexHits)
                            }
                        }
                        val impl = method.implementation ?: continue
                        for (instruction in impl.instructions) {
                            if ((instruction is Instruction21c || instruction is Instruction31c) &&
                                instruction.referenceType == ReferenceType.STRING
                            ) {
                                val str = (instruction.reference as? StringReference)?.string
                                    ?: continue
                                recordMatchedScanString(str, DEX_AD_KEYWORDS, dexHits)
                            }
                        }
                    }
                }
            }

            val topDexHits = dexHits
                .sortedWith(
                    compareBy<String> { !(it.contains('/') || it.contains('.')) }
                        .thenBy { it.lowercase(Locale.ROOT) }
                )
                .take(MAX_DEX_REPORT_HITS)

            val nativeHits = LinkedHashSet<String>()
            val apkCandidates = listOf(target.baseApkPath) + target.splitApkPaths
            for (apkPath in apkCandidates) {
                val apkFile = File(apkPath)
                if (!apkFile.exists()) continue
                ZipFile(apkFile).use { zip ->
                    val soEntry = zip.getEntry(TARGET_NATIVE_SO_PATH) ?: return@use
                    onProgress("Scanning $TARGET_NATIVE_SO_PATH...")
                    extractStreamingAsciiHits(
                        input = zip.getInputStream(soEntry),
                        keywords = NATIVE_AD_KEYWORDS,
                        outHits = nativeHits
                    )
                }
            }

            val topNativeHits = nativeHits
                .sortedWith(
                    compareBy<String> { !(it.contains('/') || it.contains('.')) }
                        .thenBy { it.lowercase(Locale.ROOT) }
                )
                .take(MAX_NATIVE_REPORT_HITS)

            return buildString {
                appendLine("Target: ${target.packageName} v${target.versionName}")
                appendLine("=== DEX HITS (${topDexHits.size}) ===")
                if (topDexHits.isEmpty()) {
                    appendLine("(none)")
                } else {
                    topDexHits.forEach { appendLine(it) }
                }
                appendLine()
                appendLine("=== NATIVE .SO HITS (${topNativeHits.size}) ===")
                if (topNativeHits.isEmpty()) {
                    appendLine("(none)")
                } else {
                    topNativeHits.forEach { appendLine(it) }
                }
            }.trimEnd()
        } finally {
            scanDir.deleteRecursively()
        }
    }

    private fun recordMatchedScanString(
        raw: String,
        keywords: List<String>,
        outHits: MutableSet<String>
    ) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val lower = trimmed.lowercase(Locale.ROOT)
        if (keywords.any { lower.contains(it) }) {
            outHits.add(trimmed.take(MAX_REPORT_STRING_LEN))
        }
    }

    private fun extractStreamingAsciiHits(
        input: java.io.InputStream,
        keywords: List<String>,
        outHits: MutableSet<String>
    ) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val token = StringBuilder()
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                for (i in 0 until read) {
                    val c = buffer[i].toInt() and 0xFF
                    if (c in 0x20..0x7E) {
                        if (token.length < 512) {
                            token.append(c.toChar())
                        }
                    } else if (token.length > 0) {
                        if (token.length >= 6) {
                            recordMatchedScanString(token.toString(), keywords, outHits)
                        }
                        token.setLength(0)
                    }
                }
            }
            if (token.length >= 6) {
                recordMatchedScanString(token.toString(), keywords, outHits)
            }
        }
    }

    private fun parseRulesFromExtensions(extensions: List<PatchExtension>): List<PatchRule> {
        val rules = ArrayList<PatchRule>()
        for (ext in extensions) {
            val file = File(ext.filePath)
            if (!file.exists() || !file.name.lowercase(Locale.ROOT).endsWith(".json")) continue
            val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            val array = root.optJSONArray("rules") ?: root.optJSONArray("actions") ?: continue
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                when (obj.optString("type").trim()) {
                    "replace_string" -> {
                        val find = obj.optString("find")
                        val replace = obj.optString("replace")
                        if (find.isNotEmpty()) {
                            rules.add(PatchRule.ReplaceString(find = find, replace = replace))
                        }
                    }

                    "replace_native_string" -> {
                        val soName = obj.optString("soName").ifBlank { "*" }
                        val find = obj.optString("find")
                        val replace = obj.optString("replace")
                        val findBytes = find.toByteArray(Charsets.UTF_8)
                        val replaceBytes = replace.toByteArray(Charsets.UTF_8)
                        if (findBytes.isNotEmpty() && findBytes.size == replaceBytes.size) {
                            rules.add(
                                PatchRule.ReplaceNativeString(
                                    soName = soName,
                                    find = find,
                                    replace = replace
                                )
                            )
                        }
                    }

                    "method_return_void" -> {
                        val classContains = obj.optString("classContains")
                        val methodName = obj.optString("methodName")
                        if (classContains.isNotEmpty() && methodName.isNotEmpty()) {
                            rules.add(
                                PatchRule.MethodReturnVoid(
                                    classContains = classContains,
                                    methodName = methodName
                                )
                            )
                        }
                    }

                    "method_return_false" -> {
                        val classContains = obj.optString("classContains")
                        val methodName = obj.optString("methodName")
                        if (classContains.isNotEmpty() && methodName.isNotEmpty()) {
                            rules.add(
                                PatchRule.MethodReturnFalse(
                                    classContains = classContains,
                                    methodName = methodName
                                )
                            )
                        }
                    }

                    "method_with_string_return_void" -> {
                        val containsString = obj.optString("containsString")
                        val excludeClassContains = obj.optString("excludeClassContains")
                        if (containsString.isNotEmpty()) {
                            rules.add(
                                PatchRule.MethodWithStringReturnVoid(
                                    containsString = containsString,
                                    excludeClassContains = excludeClassContains
                                )
                            )
                        }
                    }

                    "method_with_string_return_false" -> {
                        val containsString = obj.optString("containsString")
                        val excludeClassContains = obj.optString("excludeClassContains")
                        if (containsString.isNotEmpty()) {
                            rules.add(
                                PatchRule.MethodWithStringReturnFalse(
                                    containsString = containsString,
                                    excludeClassContains = excludeClassContains
                                )
                            )
                        }
                    }
                }
            }
        }
        return rules
    }

    private fun findMatchingMethodRule(
        method: Method,
        methodRules: List<PatchRule>
    ): PatchRule? {
        val impl = method.implementation ?: return null
        val definingClass = method.definingClass
        val name = method.name
        val returnType = method.returnType

        val stringFingerprintCandidates = ArrayList<PatchRule>()
        for (rule in methodRules) {
            when (rule) {
                is PatchRule.MethodReturnVoid -> {
                    if (returnType == "V" &&
                        name == rule.methodName &&
                        definingClass.contains(rule.classContains)
                    ) {
                        return rule
                    }
                }

                is PatchRule.MethodReturnFalse -> {
                    if (returnType == "Z" &&
                        name == rule.methodName &&
                        definingClass.contains(rule.classContains)
                    ) {
                        return rule
                    }
                }

                is PatchRule.MethodWithStringReturnVoid -> {
                    if (returnType == "V" &&
                        (rule.excludeClassContains.isEmpty() ||
                            !definingClass.contains(rule.excludeClassContains))
                    ) {
                        stringFingerprintCandidates.add(rule)
                    }
                }

                is PatchRule.MethodWithStringReturnFalse -> {
                    if (returnType == "Z" &&
                        (rule.excludeClassContains.isEmpty() ||
                            !definingClass.contains(rule.excludeClassContains))
                    ) {
                        stringFingerprintCandidates.add(rule)
                    }
                }

                is PatchRule.ReplaceString,
                is PatchRule.ReplaceNativeString -> Unit
            }
        }

        if (stringFingerprintCandidates.isEmpty()) return null

        for (instruction in impl.instructions) {
            if ((instruction is Instruction21c || instruction is Instruction31c) &&
                instruction.referenceType == ReferenceType.STRING
            ) {
                val str = (instruction.reference as? StringReference)?.string ?: continue
                for (candidate in stringFingerprintCandidates) {
                    val needle = when (candidate) {
                        is PatchRule.MethodWithStringReturnVoid -> candidate.containsString
                        is PatchRule.MethodWithStringReturnFalse -> candidate.containsString
                        else -> continue
                    }
                    if (str.contains(needle)) {
                        return candidate
                    }
                }
            }
        }
        return null
    }

    private fun applyStringRules(
        original: String,
        stringRules: List<PatchRule.ReplaceString>
    ): String {
        var current = original
        for (rule in stringRules) {
            if (current.contains(rule.find)) {
                current = current.replace(rule.find, rule.replace)
            }
        }
        return current
    }

    private fun forEachAnnotationString(
        annotations: Set<Annotation>,
        onString: (String) -> Unit
    ) {
        for (annotation in annotations) {
            for (element in annotation.elements) {
                forEachEncodedValueString(element.value, onString)
            }
        }
    }

    private fun forEachEncodedValueString(
        encodedValue: EncodedValue?,
        onString: (String) -> Unit
    ) {
        when (encodedValue) {
            is StringEncodedValue -> onString(encodedValue.value)
            is ArrayEncodedValue -> {
                for (item in encodedValue.value) {
                    forEachEncodedValueString(item, onString)
                }
            }
            is AnnotationEncodedValue -> {
                for (element in encodedValue.elements) {
                    forEachEncodedValueString(element.value, onString)
                }
            }
        }
    }

    private fun countDexHits(
        dexFile: DexFile,
        stringRules: List<PatchRule.ReplaceString>,
        methodRules: List<PatchRule>
    ): Int {
        if (stringRules.isEmpty() && methodRules.isEmpty()) return 0
        var hits = 0
        for (classDef in dexFile.classes) {
            if (stringRules.isNotEmpty()) {
                forEachAnnotationString(classDef.annotations) { original ->
                    if (applyStringRules(original, stringRules) != original) {
                        hits++
                    }
                }
                for (field in classDef.fields) {
                    forEachAnnotationString(field.annotations) { original ->
                        if (applyStringRules(original, stringRules) != original) {
                            hits++
                        }
                    }
                    forEachEncodedValueString(field.initialValue) { original ->
                        if (applyStringRules(original, stringRules) != original) {
                            hits++
                        }
                    }
                }
            }

            for (method in classDef.methods) {
                if (stringRules.isNotEmpty()) {
                    forEachAnnotationString(method.annotations) { original ->
                        if (applyStringRules(original, stringRules) != original) {
                            hits++
                        }
                    }
                    for (param in method.parameters) {
                        forEachAnnotationString(param.annotations) { original ->
                            if (applyStringRules(original, stringRules) != original) {
                                hits++
                            }
                        }
                    }
                }

                val impl = method.implementation ?: continue
                if (methodRules.isNotEmpty() && findMatchingMethodRule(method, methodRules) != null) {
                    hits++
                    continue
                }
                if (stringRules.isEmpty()) continue
                for (instruction in impl.instructions) {
                    if ((instruction is Instruction21c || instruction is Instruction31c) &&
                        instruction.referenceType == ReferenceType.STRING
                    ) {
                        val ref = instruction.reference as? StringReference ?: continue
                        val original = ref.string
                        val updated = applyStringRules(original, stringRules)
                        if (updated != original) {
                            hits++
                        }
                    }
                }
            }
        }
        return hits
    }

    private fun rewriteDexFile(
        dexFile: DexFile,
        stringRules: List<PatchRule.ReplaceString>,
        methodRules: List<PatchRule>
    ): DexFile {
        val rewriter = DexRewriter(object : RewriterModule() {
            override fun getMethodRewriter(rewriters: Rewriters): Rewriter<Method> {
                return object : MethodRewriter(rewriters) {
                    override fun rewrite(value: Method): Method {
                        val matchedRule = findMatchingMethodRule(value, methodRules)
                            ?: return super.rewrite(value)
                        val origImpl = value.implementation ?: return super.rewrite(value)

                        val replacementImpl: MethodImplementation = when (matchedRule) {
                            is PatchRule.MethodReturnVoid,
                            is PatchRule.MethodWithStringReturnVoid -> ImmutableMethodImplementation(
                                origImpl.registerCount,
                                listOf(
                                    ImmutableInstruction10x(
                                        com.android.tools.smali.dexlib2.Opcode.RETURN_VOID
                                    )
                                ),
                                null,
                                null
                            )

                            is PatchRule.MethodReturnFalse,
                            is PatchRule.MethodWithStringReturnFalse -> ImmutableMethodImplementation(
                                maxOf(origImpl.registerCount, 1),
                                listOf(
                                    ImmutableInstruction11n(
                                        com.android.tools.smali.dexlib2.Opcode.CONST_4,
                                        0,
                                        0
                                    ),
                                    ImmutableInstruction11x(
                                        com.android.tools.smali.dexlib2.Opcode.RETURN,
                                        0
                                    )
                                ),
                                null,
                                null
                            )

                            is PatchRule.ReplaceString,
                            is PatchRule.ReplaceNativeString -> return super.rewrite(value)
                        }

                        return object : RewrittenMethod(value) {
                            override fun getImplementation(): MethodImplementation {
                                return replacementImpl
                            }
                        }
                    }
                }
            }

            override fun getEncodedValueRewriter(rewriters: Rewriters): Rewriter<EncodedValue> {
                return object : EncodedValueRewriter(rewriters) {
                    override fun rewrite(encodedValue: EncodedValue): EncodedValue {
                        if (stringRules.isNotEmpty() && encodedValue is StringEncodedValue) {
                            val original = encodedValue.value
                            val updated = applyStringRules(original, stringRules)
                            if (updated != original) {
                                return ImmutableStringEncodedValue(updated)
                            }
                        }
                        return super.rewrite(encodedValue)
                    }
                }
            }

            override fun getInstructionRewriter(rewriters: Rewriters): Rewriter<Instruction> {
                return object : InstructionRewriter(rewriters) {
                    override fun rewrite(instruction: Instruction): Instruction {
                        if (stringRules.isNotEmpty() &&
                            instruction is ReferenceInstruction &&
                            instruction.referenceType == ReferenceType.STRING
                        ) {
                            when (instruction) {
                                is Instruction21c -> {
                                    val original =
                                        (instruction.reference as? StringReference)?.string
                                    if (original != null) {
                                        val updated = applyStringRules(original, stringRules)
                                        if (updated != original) {
                                            return ImmutableInstruction21c(
                                                instruction.opcode,
                                                instruction.registerA,
                                                ImmutableStringReference(updated)
                                            )
                                        }
                                    }
                                }

                                is Instruction31c -> {
                                    val original =
                                        (instruction.reference as? StringReference)?.string
                                    if (original != null) {
                                        val updated = applyStringRules(original, stringRules)
                                        if (updated != original) {
                                            return ImmutableInstruction31c(
                                                instruction.opcode,
                                                instruction.registerA,
                                                ImmutableStringReference(updated)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        return super.rewrite(instruction)
                    }
                }
            }
        })
        return rewriter.dexFileRewriter.rewrite(dexFile)
    }

    private fun patchNativeLibrariesInApk(
        sourceApk: File,
        nativeRules: List<NativeByteRule>,
        workDir: File,
        prefix: String,
        onProgress: (String) -> Unit
    ): Pair<Map<String, File>, Int> {
        if (nativeRules.isEmpty()) return emptyMap<String, File>() to 0
        val patchedSoFiles = LinkedHashMap<String, File>()
        var totalNativeHits = 0
        var soIndex = 0

        ZipFile(sourceApk).use { zipFile ->
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val entryName = entry.name
                if (!entryName.startsWith("lib/") ||
                    !entryName.endsWith(".so", ignoreCase = true)
                ) {
                    continue
                }

                val matchingRules = nativeRules.filter { rule ->
                    rule.soName == "*" ||
                        entryName.endsWith("/${rule.soName}", ignoreCase = true) ||
                        entryName.equals(rule.soName, ignoreCase = true)
                }
                if (matchingRules.isEmpty()) continue

                onProgress("Patching native ${entryName.substringAfterLast('/')}...")
                val tempSoFile = File(workDir, "${prefix}_so_${soIndex++}.so")
                val hits = zipFile.getInputStream(entry).use { input ->
                    patchNativeSoEntryStreaming(input, tempSoFile, matchingRules)
                }
                if (hits > 0) {
                    patchedSoFiles[entryName] = tempSoFile
                    totalNativeHits += hits
                } else {
                    tempSoFile.delete()
                }
            }
        }
        return patchedSoFiles to totalNativeHits
    }

    private fun patchNativeSoEntryStreaming(
        input: java.io.InputStream,
        outputFile: File,
        rules: List<NativeByteRule>
    ): Int {
        if (rules.isEmpty()) return 0
        val maxFindLen = rules.maxOf { it.findBytes.size }
        val overlap = (maxFindLen - 1).coerceAtLeast(0)
        val buffer = ByteArray(overlap + NATIVE_CHUNK_SIZE)
        var carry = 0
        var nextScanStart = 0
        var totalHits = 0

        BufferedOutputStream(FileOutputStream(outputFile), IO_BUFFER_SIZE).use { out ->
            while (true) {
                val spaceAvailable = buffer.size - carry
                val bytesRead = readFullyUpTo(input, buffer, carry, spaceAvailable)
                val validLen = carry + bytesRead
                if (validLen == 0) break

                val isEof = bytesRead < spaceAvailable
                val scanLimit = if (isEof) validLen else (validLen - overlap).coerceAtLeast(0)

                var pos = nextScanStart.coerceAtMost(scanLimit)
                while (pos < scanLimit) {
                    var matchedRule: NativeByteRule? = null
                    for (rule in rules) {
                        val needle = rule.findBytes
                        if (pos + needle.size <= validLen && matchesAt(buffer, pos, needle)) {
                            matchedRule = rule
                            break
                        }
                    }
                    if (matchedRule != null) {
                        System.arraycopy(
                            matchedRule.replaceBytes,
                            0,
                            buffer,
                            pos,
                            matchedRule.replaceBytes.size
                        )
                        totalHits++
                        pos += matchedRule.findBytes.size
                    } else {
                        pos++
                    }
                }

                out.write(buffer, 0, scanLimit)
                if (isEof) break

                val remaining = validLen - scanLimit
                if (remaining > 0) {
                    System.arraycopy(buffer, scanLimit, buffer, 0, remaining)
                }
                carry = remaining
                nextScanStart = (pos - scanLimit).coerceAtLeast(0)
            }
        }
        return totalHits
    }

    private fun readFullyUpTo(
        input: java.io.InputStream,
        buffer: ByteArray,
        offset: Int,
        maxLen: Int
    ): Int {
        var total = 0
        while (total < maxLen) {
            val read = input.read(buffer, offset + total, maxLen - total)
            if (read <= 0) break
            total += read
        }
        return total
    }

    private fun matchesAt(buffer: ByteArray, offset: Int, needle: ByteArray): Boolean {
        for (i in needle.indices) {
            if (buffer[offset + i] != needle[i]) return false
        }
        return true
    }

    private fun rebuildAndAlignApk(
        sourceApk: File,
        outputApk: File,
        replacedEntries: Map<String, File>,
        workDir: File
    ) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        ZipFile(sourceApk).use { zipFile ->
            val countingOut = CountingOutputStream(
                BufferedOutputStream(FileOutputStream(outputApk), IO_BUFFER_SIZE)
            )
            ZipOutputStream(countingOut).use { zos ->
                val entries = zipFile.entries()
                while (entries.hasMoreElements()) {
                    val srcEntry = entries.nextElement()
                    val entryName = srcEntry.name
                    if (isSignatureEntry(entryName)) continue

                    if (srcEntry.isDirectory) {
                        val dirEntry = ZipEntry(entryName)
                        zos.putNextEntry(dirEntry)
                        zos.closeEntry()
                        continue
                    }

                    val replacementFile = replacedEntries[entryName]
                    val shouldStore = entryName == "resources.arsc" ||
                        srcEntry.method == ZipEntry.STORED

                    val outEntry = ZipEntry(entryName)
                    if (shouldStore) {
                        outEntry.method = ZipEntry.STORED
                        var tempFileToDelete: File? = null
                        val dataSize: Long
                        val dataCrc: Long
                        val dataSourceStreamFactory: () -> java.io.InputStream

                        if (replacementFile != null) {
                            val (size, crc) = computeFileSizeAndCrc(replacementFile, buffer)
                            dataSize = size
                            dataCrc = crc
                            dataSourceStreamFactory = { replacementFile.inputStream() }
                        } else if (srcEntry.method == ZipEntry.STORED &&
                            srcEntry.size >= 0L &&
                            srcEntry.crc >= 0L
                        ) {
                            dataSize = srcEntry.size
                            dataCrc = srcEntry.crc
                            dataSourceStreamFactory = { zipFile.getInputStream(srcEntry) }
                        } else {
                            val tempStored = File(workDir, "tmp_stored_${System.nanoTime()}.bin")
                            tempFileToDelete = tempStored
                            val (size, crc) = copyStreamAndComputeCrc(
                                zipFile.getInputStream(srcEntry),
                                tempStored,
                                buffer
                            )
                            dataSize = size
                            dataCrc = crc
                            dataSourceStreamFactory = { tempStored.inputStream() }
                        }

                        try {
                            outEntry.size = dataSize
                            outEntry.compressedSize = dataSize
                            outEntry.crc = dataCrc

                            val nameBytes = entryName.toByteArray(Charsets.UTF_8)
                            val headerStart = countingOut.bytesWritten
                            val headerEndNoExtra =
                                headerStart + ZIP_LOCAL_FILE_HEADER_BASE_BYTES + nameBytes.size
                            val alignment = if (entryName.endsWith(".so", ignoreCase = true)) {
                                SO_ALIGNMENT_BYTES
                            } else {
                                DEFAULT_STORED_ALIGNMENT_BYTES
                            }
                            val remainder = (headerEndNoExtra % alignment).toInt()
                            val padding = if (remainder == 0) 0 else (alignment.toInt() - remainder)
                            outEntry.extra = if (padding > 0) ByteArray(padding) else null

                            zos.putNextEntry(outEntry)
                            dataSourceStreamFactory().use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    zos.write(buffer, 0, read)
                                }
                            }
                            zos.closeEntry()
                        } finally {
                            tempFileToDelete?.delete()
                        }
                    } else {
                        outEntry.method = ZipEntry.DEFLATED
                        outEntry.extra = null
                        zos.putNextEntry(outEntry)
                        val inputStream = replacementFile?.inputStream()
                            ?: zipFile.getInputStream(srcEntry)
                        inputStream.use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                zos.write(buffer, 0, read)
                            }
                        }
                        zos.closeEntry()
                    }
                }
            }
        }
    }

    private fun isSignatureEntry(entryName: String): Boolean {
        val upper = entryName.uppercase(Locale.ROOT)
        if (upper == "META-INF/MANIFEST.MF") return true
        if (!upper.startsWith("META-INF/")) return false
        return upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC")
    }

    private fun computeFileSizeAndCrc(file: File, buffer: ByteArray): Pair<Long, Long> {
        val crc = CRC32()
        var total = 0L
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                crc.update(buffer, 0, read)
                total += read.toLong()
            }
        }
        return total to crc.value
    }

    private fun copyStreamAndComputeCrc(
        input: java.io.InputStream,
        destFile: File,
        buffer: ByteArray
    ): Pair<Long, Long> {
        val crc = CRC32()
        var total = 0L
        input.use { src ->
            destFile.outputStream().use { out ->
                while (true) {
                    val read = src.read(buffer)
                    if (read <= 0) break
                    crc.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    total += read.toLong()
                }
            }
        }
        return total to crc.value
    }

    private fun copyFileStreaming(source: File, dest: File) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        source.inputStream().use { input ->
            dest.outputStream().use { out ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
            }
        }
    }

    private fun loadOrCreateSigningMaterial(context: Context): SigningMaterial {
        val keystoreFile = File(context.filesDir, KEYSTORE_FILE)
        val keyStore = KeyStore.getInstance("PKCS12")

        if (keystoreFile.exists()) {
            val loaded = runCatching {
                keystoreFile.inputStream().use { input ->
                    keyStore.load(input, KEYSTORE_PASSWORD)
                }
                val key = keyStore.getKey(KEYSTORE_ALIAS, KEYSTORE_PASSWORD) as? PrivateKey
                val cert = keyStore.getCertificate(KEYSTORE_ALIAS) as? X509Certificate
                if (key != null && cert != null) SigningMaterial(key, cert) else null
            }.getOrNull()
            if (loaded != null) return loaded
            keystoreFile.delete()
        }

        val bcProvider = BouncyCastleProvider()
        val keyPairGen = KeyPairGenerator.getInstance("RSA", bcProvider)
        keyPairGen.initialize(2048, SecureRandom())
        val keyPair = keyPairGen.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + 25L * 365 * 24 * 60 * 60 * 1000)
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
        val subject = X500Name("CN=SpicePatch, O=SpicePatch, C=IN")

        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public
        )
        val contentSigner = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(keyPair.private)
        val certHolder = certBuilder.build(contentSigner)
        val certificate = JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(certHolder)

        keyStore.load(null, null)
        keyStore.setKeyEntry(
            KEYSTORE_ALIAS,
            keyPair.private,
            KEYSTORE_PASSWORD,
            arrayOf(certificate)
        )
        keystoreFile.outputStream().use { out ->
            keyStore.store(out, KEYSTORE_PASSWORD)
        }

        return SigningMaterial(keyPair.private, certificate)
    }

    private fun signApk(
        inputApk: File,
        outputApk: File,
        signingMaterial: SigningMaterial
    ) {
        val signerConfig = ApkSigner.SignerConfig.Builder(
            "SPICEPATCH",
            KeyConfig.Jca(signingMaterial.privateKey),
            listOf(signingMaterial.certificate)
        ).build()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(inputApk)
            .setOutputApk(outputApk)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setMinSdkVersion(MIN_SDK_VERSION)
            .setAlignmentPreserved(true)
            .setLibraryPageAlignmentBytes(SO_ALIGNMENT_BYTES.toInt())
            .build()
            .sign()
    }
}

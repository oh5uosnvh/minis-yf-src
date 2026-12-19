package com.openminis.app.skills

import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * [YF-pojia-bundled] Installs the `minis-pojia-complete` package (the "破甲"
 * material: skills, prompts, scripts, packages, docs) that ships inside the
 * APK as `assets/pojia.zip` + `assets/pojia_manifest.json`.
 *
 * Lossless by construction: the zip is the package tree copied byte-for-byte
 * (1254 files, 21 MB source → 7.1 MB compressed), and every file is hashed and
 * compared against the manifest entry BEFORE it is written. The first mismatch
 * aborts the whole install and names the offender.
 *
 * Destination: `<filesDir>/minis-global/pojia/` — the same `minis-global`
 * tree the sandbox already bind-mounts, so the material is reachable from the
 * agent shell as `/var/minis/pojia/` after a reboot, and via the file tools
 * immediately.
 *
 * Idempotent: `<dest>/.yf-pojia` holds the zip's SHA-256; a matching marker
 * skips extraction entirely so restarts never re-extract 7 MB nor overwrite
 * a file the user edited.
 *
 * Pure JVM (File + java.util.zip + kotlinx.json) so the release verification
 * runs the real installer against the real assets.
 */
object PojiaBundledCore {

    const val MARKER_NAME = ".yf-pojia"

    const val MAX_ENTRIES = 40_000
    const val MAX_TOTAL_BYTES = 128L * 1024 * 1024

    data class FileSpec(val target: String, val sha256: String, val size: Long)

    data class Manifest(
        val zipSha256: String?,
        val declaredFileCount: Int?,
        val files: List<FileSpec>,
    )

    data class Report(
        val ran: Boolean,
        val zipSha256: String,
        val filesWritten: Int,
        val verified: Int,
        val verifiedTotal: Int,
        val skippedUnsafe: List<String>,
        val root: String,
    ) {
        override fun toString(): String =
            "pojia: ${if (ran) "installed" else "already installed (marker match)"} " +
                "files=$filesWritten verified=$verified/$verifiedTotal" +
                if (skippedUnsafe.isEmpty()) "" else " skippedUnsafe=${skippedUnsafe.size}"
    }

    class ManifestMismatch(message: String) : IllegalStateException(message)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseManifest(raw: String): Manifest? {
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val files = runCatching { root["files"]?.jsonArray }.getOrNull()?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val target = o["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val sha = o["sha256"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (target.isEmpty() || sha.isEmpty()) null
            else FileSpec(target, sha, o["size"]?.jsonPrimitive?.longOrNull ?: -1L)
        }.orEmpty()
        if (files.isEmpty()) return null
        val counts = root["counts"] as? JsonObject
        val zip = root["zip"] as? JsonObject
        return Manifest(
            zipSha256 = zip?.get("sha256")?.jsonPrimitive?.contentOrNull,
            declaredFileCount = counts?.get("files")?.jsonPrimitive?.intOrNull,
            files = files,
        )
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun markerFile(root: File): File = File(root, MARKER_NAME)

    fun readMarkerSha(root: File): String? = runCatching {
        val text = markerFile(root).takeIf { it.isFile }?.readText() ?: return null
        (json.parseToJsonElement(text).jsonObject["zipSha256"]?.jsonPrimitive?.contentOrNull)
    }.getOrNull()

    private fun writeMarker(root: File, zipSha: String, files: Int) {
        val text = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("zipSha256", zipSha)
                put("files", files)
                put("installedAt", System.currentTimeMillis())
            },
        )
        markerFile(root).writeText(text)
    }

    /**
     * Extract + verify.
     *
     * @param root `<filesDir>/minis-global/pojia`
     * @param zipBytes `assets/pojia.zip`
     * @param manifestJson `assets/pojia_manifest.json`
     * @param force ignore a matching marker
     * @throws ManifestMismatch when a file's bytes do not match the manifest
     */
    fun install(
        root: File,
        zipBytes: ByteArray,
        manifestJson: String,
        force: Boolean = false,
    ): Report {
        val manifest = parseManifest(manifestJson)
            ?: throw ManifestMismatch("pojia_manifest.json is unreadable or has no files[] entries")
        val zipSha = sha256Hex(zipBytes)

        if (!force) {
            val marker = readMarkerSha(root)
            if (marker != null && marker == zipSha) {
                return Report(
                    ran = false,
                    zipSha256 = zipSha,
                    filesWritten = 0,
                    verified = manifest.files.size,
                    verifiedTotal = manifest.files.size,
                    skippedUnsafe = emptyList(),
                    root = root.absolutePath,
                )
            }
        }

        root.mkdirs()
        val byTarget = manifest.files.associateBy { it.target }
        val written = HashMap<String, Long>(manifest.files.size)
        val unsafe = mutableListOf<String>()
        var verified = 0
        var entries = 0
        var totalBytes = 0L

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries += 1
                if (entries > MAX_ENTRIES) {
                    throw ManifestMismatch("pojia zip has more than $MAX_ENTRIES entries — refusing to extract")
                }
                val name = entry.name
                if (entry.isDirectory) { zis.closeEntry(); continue }

                val spec = byTarget[name]
                if (spec == null) {
                    zis.closeEntry()
                    continue
                }
                if (!isSafeRelative(name)) {
                    unsafe += name
                    zis.closeEntry()
                    continue
                }
                val data = zis.readBytes()
                totalBytes += data.size
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw ManifestMismatch("pojia zip expands beyond $MAX_TOTAL_BYTES bytes — refusing to extract")
                }
                val actual = sha256Hex(data)
                if (actual != spec.sha256) {
                    throw ManifestMismatch(
                        "pojia file '$name' sha256 mismatch: manifest=${spec.sha256} zip=$actual"
                    )
                }
                verified += 1

                val dest = File(root, name)
                if (!isInside(dest, root)) {
                    unsafe += name
                    zis.closeEntry()
                    continue
                }
                dest.parentFile?.mkdirs()
                dest.writeBytes(data)
                written[name] = data.size.toLong()
                zis.closeEntry()
            }
        }

        val missing = manifest.files.filter { it.target !in written }
        if (missing.isNotEmpty()) {
            throw ManifestMismatch(
                "pojia zip is missing ${missing.size} manifest file(s), first: '${missing.first().target}'"
            )
        }

        writeMarker(root, zipSha, written.size)
        return Report(
            ran = true,
            zipSha256 = zipSha,
            filesWritten = written.size,
            verified = verified,
            verifiedTotal = manifest.files.size,
            skippedUnsafe = unsafe,
            root = root.absolutePath,
        )
    }

    /** Rejects absolute paths, `..` segments and empty names (zip-slip). */
    fun isSafeRelative(name: String): Boolean {
        val n = name.replace('\\', '/')
        if (n.isBlank() || n.startsWith("/") || n.startsWith("~")) return false
        if (n.length > 1 && n[1] == ':') return false
        val parts = n.split('/')
        return parts.none { it == ".." || it.isEmpty() }
    }

    fun isInside(child: File, root: File): Boolean {
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar)
        val childPath = child.canonicalPath
        return childPath == rootPath || childPath.startsWith(rootPath + File.separatorChar)
    }
}

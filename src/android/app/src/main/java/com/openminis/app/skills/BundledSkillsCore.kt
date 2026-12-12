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
 * [YF-bundled-skills] Installs the 418-skill library that ships inside the APK.
 *
 * Two assets, both byte-frozen and both checked here:
 *
 *   assets/yg_skills.zip          the skills themselves, flat per skill:
 *                                 `<skill-id>/SKILL.md`, `<skill-id>/…`
 *   assets/skill_manifest.json    the authoritative file list —
 *                                 `files[] = { target, sha256, size }`, plus
 *                                 `counts{skills,files}` and the zip's own hash.
 *
 * The manifest is what makes this verifiable rather than hopeful: every
 * extracted file is hashed and compared to the manifest entry BEFORE it is
 * written, and the first mismatch aborts the whole install and names the
 * offender. "Mostly installed" is not a state this fork ships.
 *
 * Idempotency is marker-based, not mtime-based: `<skillsRoot>/.yf-bundled` holds
 * the zip's SHA-256. Same hash on the next launch ⇒ skip entirely, so a restart
 * neither re-extracts 6 MB nor overwrites a user's edit to a bundled skill.
 *
 * Pure JVM (File + java.util.zip + kotlinx.json) so the release verification can
 * run the real installer against the real assets and report real counts.
 */
object BundledSkillsCore {

    const val MARKER_NAME = ".yf-bundled"

    /** Extraction guards — a hostile or corrupt zip must not be able to fill the disk. */
    const val MAX_ENTRIES = 40_000
    const val MAX_TOTAL_BYTES = 128L * 1024 * 1024

    data class FileSpec(val target: String, val sha256: String, val size: Long)

    data class Manifest(
        val zipSha256: String?,
        val declaredSkillCount: Int?,
        val declaredFileCount: Int?,
        val files: List<FileSpec>,
    )

    data class Report(
        /** false when a matching marker was found and nothing was touched. */
        val ran: Boolean,
        val zipSha256: String,
        val skills: Int,
        val filesWritten: Int,
        val verified: Int,
        val verifiedTotal: Int,
        val skippedUnsafe: List<String>,
        val skillsRoot: String,
    ) {
        override fun toString(): String =
            "bundled skills: ${if (ran) "installed" else "already installed (marker match)"} " +
                "skills=$skills files=$filesWritten verified=$verified/$verifiedTotal" +
                if (skippedUnsafe.isEmpty()) "" else " skippedUnsafe=${skippedUnsafe.size}"
    }

    class ManifestMismatch(message: String) : IllegalStateException(message)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // -- Manifest --------------------------------------------------------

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
            declaredSkillCount = counts?.get("skills")?.jsonPrimitive?.intOrNull,
            declaredFileCount = counts?.get("files")?.jsonPrimitive?.intOrNull,
            files = files,
        )
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // -- Marker ----------------------------------------------------------

    fun markerFile(skillsRoot: File): File = File(skillsRoot, MARKER_NAME)

    fun readMarkerSha(skillsRoot: File): String? = runCatching {
        val text = markerFile(skillsRoot).takeIf { it.isFile }?.readText() ?: return null
        (json.parseToJsonElement(text).jsonObject["zipSha256"]?.jsonPrimitive?.contentOrNull)
    }.getOrNull()

    private fun writeMarker(skillsRoot: File, zipSha: String, skills: Int, files: Int) {
        val text = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("zipSha256", zipSha)
                put("skills", skills)
                put("files", files)
                put("installedAt", System.currentTimeMillis())
            },
        )
        markerFile(skillsRoot).writeText(text)
    }

    // -- Install ---------------------------------------------------------

    /**
     * Extract + verify. See the class comment for the contract.
     *
     * @param skillsRoot `filesDir/minis-global/skills`
     * @param force ignore a matching marker (used by the in-app "重新解压")
     * @throws ManifestMismatch when a file's bytes do not match the manifest —
     *   the message names the target and both hashes.
     */
    fun install(
        skillsRoot: File,
        zipBytes: ByteArray,
        manifestJson: String,
        force: Boolean = false,
    ): Report {
        val manifest = parseManifest(manifestJson)
            ?: throw ManifestMismatch("skill_manifest.json is unreadable or has no files[] entries")
        val zipSha = sha256Hex(zipBytes)

        if (!force) {
            val marker = readMarkerSha(skillsRoot)
            if (marker != null && marker == zipSha) {
                return Report(
                    ran = false,
                    zipSha256 = zipSha,
                    skills = countSkills(manifest.files.map { it.target }),
                    filesWritten = 0,
                    verified = manifest.files.size,
                    verifiedTotal = manifest.files.size,
                    skippedUnsafe = emptyList(),
                    skillsRoot = skillsRoot.absolutePath,
                )
            }
        }

        skillsRoot.mkdirs()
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
                    throw ManifestMismatch("zip has more than $MAX_ENTRIES entries — refusing to extract")
                }
                val name = entry.name
                if (entry.isDirectory) { zis.closeEntry(); continue }

                val spec = byTarget[name]
                if (spec == null) {
                    // Not part of the reviewed manifest: drop it rather than
                    // writing an unverified file into the skills tree.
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
                    throw ManifestMismatch("zip expands beyond $MAX_TOTAL_BYTES bytes — refusing to extract")
                }
                val actual = sha256Hex(data)
                if (actual != spec.sha256) {
                    throw ManifestMismatch(
                        "bundled skill file '$name' sha256 mismatch: manifest=${spec.sha256} zip=$actual"
                    )
                }
                verified += 1

                val dest = File(skillsRoot, name)
                if (!isInside(dest, skillsRoot)) {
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
                "bundled skill zip is missing ${missing.size} manifest file(s), first: " +
                    "'${missing.first().target}'"
            )
        }

        val skills = countSkills(written.keys)
        writeMarker(skillsRoot, zipSha, skills, written.size)
        return Report(
            ran = true,
            zipSha256 = zipSha,
            skills = skills,
            filesWritten = written.size,
            verified = verified,
            verifiedTotal = manifest.files.size,
            skippedUnsafe = unsafe,
            skillsRoot = skillsRoot.absolutePath,
        )
    }

    /**
     * Skills are directories that contain a `SKILL.md` — not "distinct first
     * path segments". The library also carries a `_bundle/` tree (shared
     * assets referenced by many skills), which is data, not a skill; counting
     * segments would report 419 for 418 skills.
     */
    fun countSkills(targets: Collection<String>): Int =
        targets.filter { it.endsWith("/SKILL.md") }
            .map { it.removeSuffix("/SKILL.md") }
            .distinct()
            .size

    // -- Safety ----------------------------------------------------------

    /** Rejects absolute paths, `..` segments and empty names (zip-slip). */
    fun isSafeRelative(name: String): Boolean {
        val n = name.replace('\\', '/')
        if (n.isBlank() || n.startsWith("/") || n.startsWith("~")) return false
        if (n.length > 1 && n[1] == ':') return false // windows drive
        val parts = n.split('/')
        return parts.none { it == ".." || it.isEmpty() }
    }

    /** canonicalPath of [child] must start with that of [root] plus a separator. */
    fun isInside(child: File, root: File): Boolean {
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar)
        val childPath = child.canonicalPath
        return childPath == rootPath || childPath.startsWith(rootPath + File.separatorChar)
    }
}

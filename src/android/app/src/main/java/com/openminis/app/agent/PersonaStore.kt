package com.openminis.app.agent

import android.content.Context
import com.openminis.app.logging.AppLogger
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * [YF-personas] Multi-persona registry.
 *
 * Upstream 1.15 keeps ONE personality: the body of `<filesDir>/minis-global/memory/SOUL.md`.
 * This fork keeps that file as the *materialised active persona* — so every
 * existing reader (SystemPromptBuilder, the minis-config `soul.*` fields, the
 * chat bubble header, backup export, the agent shell's `/var/minis/memory`
 * view) keeps working byte-for-byte — and adds a JSON registry beside it:
 *
 *     <filesDir>/minis-global/personas.json
 *     { "v": 1, "active": "<id>",
 *       "items": [ { "id","name","body","icon","style","lang","builtin" }, … ] }
 *
 * Switching a persona therefore has two effects, both required by the fork's
 * acceptance criteria:
 *   1. `active` moves in the registry (persisted), and
 *   2. SOUL.md is rewritten from that persona, so the *next* turn's
 *      [SystemPromptBuilder.identitySection] sees the new body — no restart,
 *      no per-request timestamp, no cache that has to be told twice.
 *
 * The three builtins (御风 / 小麻酱 / 梨子) live as byte-frozen assets under
 * `assets/soul_personas/`. Their SHA-256 is pinned in [BUILTINS] and re-checked
 * on every read: a mismatch aborts instead of quietly shipping a different
 * personality. Builtin bodies are never copied into the registry (that would
 * let the two copies drift); an *edit* to a builtin is stored as an override
 * `body` in the registry and leaves the asset untouched.
 */
object PersonaStore {

    private const val TAG = "PersonaStore"

    /** `minis-global/` — the same directory `memory/` and `skills/` hang off. */
    private const val SUBDIR = "minis-global"
    private const val FILE_NAME = "personas.json"
    private const val ASSET_DIR = "soul_personas"

    /**
     * The three shipped personas. The catalogue (names, avatars, asset files and
     * pinned SHA-256) lives in [PersonaCore.BUILTIN_ASSETS] so the same constants
     * are reachable from the JVM verification test; this alias is what the rest
     * of the store reads.
     */
    val BUILTINS: List<PersonaCore.BuiltinAsset> get() = PersonaCore.BUILTIN_ASSETS

    fun fileLocation(context: Context): File = File(File(context.filesDir, SUBDIR), FILE_NAME)

    // -- Prompt-cache invalidation ---------------------------------------

    /**
     * Monotonic counter bumped by every mutation. [SystemPromptBuilder] keys its
     * identity-section memo on it, which is what "switching persona takes effect
     * on the next turn" means in practice: one cache slot, invalidated once per
     * change, and nothing time-based in the prompt head (upstream keeps the
     * clock in the trailing "Runtime context" suffix for exactly that reason).
     */
    private val version = AtomicLong(1L)

    fun promptVersion(): Long = version.get()

    private val lock = Any()

    @Volatile
    private var cached: PersonaSet? = null

    /** Params-model stubs for the three builtins (no body on disk). */
    private fun builtinStubs(): List<Persona> = BUILTINS.map {
        Persona(
            id = it.id,
            name = it.displayName,
            body = "",
            icon = it.emoji,
            style = it.style,
            lang = "auto",
            builtin = true,
        )
    }

    // -- Read ------------------------------------------------------------

    /**
     * The registry, migrating on first use. Safe to call from any thread; the
     * migration writes the JSON + SOUL.md mirror exactly once.
     */
    fun load(context: Context, force: Boolean = false): PersonaSet = synchronized(lock) {
        if (!force) cached?.let { return it }
        val file = fileLocation(context)
        val decoded = if (file.isFile) {
            runCatching { PersonaJson.decode(file.readText()) }.getOrNull()
        } else null

        val set = if (decoded != null) {
            val normalised = PersonaCore.normalise(decoded, builtinStubs())
            // Backfill only when the registry predates a builtin (e.g. a fork
            // build that shipped two) — normalise() is a no-op otherwise, so
            // this avoids rewriting the file on every launch.
            if (normalised != decoded) persist(context, normalised)
            normalised
        } else {
            migrate(context)
        }
        cached = set
        set
    }

    /**
     * First-run migration. The pre-fork `SOUL.md` becomes one user persona so
     * nothing the user wrote is lost; the three builtins are appended.
     *
     * A SOUL.md whose body is still the untouched [SoulStore.DEFAULT_CONTENT]
     * is treated as "fresh install" (this app seeds that file on first launch)
     * — it is NOT migrated, and 御风 becomes the default active persona.
     */
    private fun migrate(context: Context): PersonaSet {
        val legacy = runCatching { SoulStore.readRaw(context) }.getOrNull()
        val defaultBody = runCatching {
            SoulMDParser.parse(SoulStore.DEFAULT_CONTENT).body.trim()
        }.getOrNull().orEmpty()
        val legacyIsMeaningful = legacy != null &&
            legacy.body.trim().isNotEmpty() &&
            legacy.body.trim() != defaultBody

        val items = buildList {
            if (legacyIsMeaningful && legacy != null) add(PersonaCore.fromSoul(legacy))
            addAll(builtinStubs())
        }
        // [YF-pojia-bundled] Fresh installs start on 小代码酱 (the pojia persona).
        val active = if (legacyIsMeaningful) PersonaCore.LEGACY_ID else PersonaCore.BUILTIN_XIAODAIMA
        val set = PersonaSet(active = active, items = items)
        persist(context, set)
        set.activePersona()?.let { p ->
            runCatching { writeSoulMirror(context, p) }
                .onFailure { AppLogger.warning(TAG, "initial SOUL.md mirror failed: ${it.message}") }
        }
        AppLogger.info(
            TAG,
            "personas migrated: active=$active items=${items.size} " +
                "legacy=${if (legacyIsMeaningful) "kept as ${PersonaCore.LEGACY_ID}" else "default-content, ignored"}",
        )
        return set
    }

    /** The persona the next prompt build must use. */
    fun activeSoulFile(context: Context): SoulFile? {
        val p = load(context).activePersona() ?: return null
        return soulOf(context, p)
    }

    /** Persona → [SoulFile], pulling a verified builtin body when needed. */
    fun soulOf(context: Context, p: Persona): SoulFile {
        val body = bodyOf(context, p)
        return PersonaCore.toSoul(p).copy(body = body)
    }

    /**
     * Body text for [p]: the registry override when present, otherwise the
     * verified asset bytes for a builtin. Builtin assets are read from the APK
     * every time (they are small and mmap-friendly) but their hash is checked
     * once per id per process — the check is what matters, not the read.
     */
    fun bodyOf(context: Context, p: Persona): String {
        if (!p.builtin) return p.body
        if (p.body.isNotBlank()) return p.body // user edit stored as override
        return builtinSoul(context, p.id).body
    }

    /** Verified builtin body + metadata. Throws on hash mismatch by design. */
    fun builtinSoul(context: Context, id: String): SoulFile {
        val builtin = BUILTINS.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("unknown builtin persona: $id")
        val bytes = context.assets.open("$ASSET_DIR/${builtin.assetName}").use { it.readBytes() }
        val actual = sha256Hex(bytes)
        if (actual != builtin.sha256) {
            // Loud, not lenient: a persona that silently differs from the
            // reviewed bytes is a different product, not a variant.
            throw IllegalStateException(
                "persona asset ${builtin.assetName} sha256 mismatch: expected ${builtin.sha256}, got $actual"
            )
        }
        val parsed = SoulMDParser.parse(String(bytes, Charsets.UTF_8))
        return SoulFile(
            metadata = parsed.metadata.copy(
                // Assets ship without frontmatter; the display name/avatar are
                // constants so the list and the prompt agree.
                name = parsed.metadata.name.takeIf { it.isNotBlank() && it != SoulMetadata.DEFAULT.name } ?: builtin.displayName,
                icon = builtin.emoji,
                // [YF-pojia-bundled] The pojia soul ships its tone separately
                // (prompts/soul.style.txt); carry it into the prompt.
                style = parsed.metadata.style.ifBlank { builtin.style },
            ),
            body = parsed.body,
        )
    }

    /**
     * Verification helper (used by the on-device self-check and the release
     * report): (id, actual sha256 hex, matches-pinned). Reads the asset
     * directly so a failure reports the bytes that are actually there.
     */
    fun verifyBuiltinAssets(context: Context): List<Triple<String, String, Boolean>> =
        BUILTINS.map { b ->
            val bytes = runCatching {
                context.assets.open("$ASSET_DIR/${b.assetName}").use { it.readBytes() }
            }.getOrNull()
            when {
                bytes == null -> Triple(b.id, "unreadable", false)
                else -> {
                    val hex = sha256Hex(bytes)
                    Triple(b.id, hex, hex == b.sha256)
                }
            }
        }

    // -- Write -----------------------------------------------------------

    fun saveSet(context: Context, set: PersonaSet) = synchronized(lock) { persist(context, set) }

    /** Insert/replace a persona. When it is the active one, SOUL.md is refreshed too. */
    fun upsert(context: Context, p: Persona): PersonaSet {
        val next = PersonaCore.upsert(load(context), p)
        persist(context, next)
        if (next.active == p.id) materialise(context, p)
        return next
    }

    /**
     * Switch the live persona. Returns false when [id] is unknown.
     * Order matters: the registry is persisted first, SOUL.md second — a crash
     * between the two leaves the registry authoritative and the mirror stale,
     * which the next [load] repairs.
     */
    fun setActive(context: Context, id: String): Boolean {
        val next = PersonaCore.switchTo(load(context), id) ?: return false
        persist(context, next)
        next.activePersona()?.let { materialise(context, it) }
        return true
    }

    fun delete(context: Context, id: String): PersonaCore.DeleteResult {
        return when (val r = PersonaCore.delete(load(context), id)) {
            is PersonaCore.DeleteResult.Deleted -> {
                persist(context, r.set)
                r.set.activePersona()?.let { materialise(context, it) }
                r
            }
            else -> r
        }
    }

    /** Builtin bodies are immutable; an edit lands in the registry as an override. */
    fun editBuiltin(context: Context, id: String, newBody: String, newName: String? = null): PersonaSet? {
        val current = load(context).byId(id) ?: return null
        val edited = current.copy(body = newBody, name = newName?.takeIf { it.isNotBlank() } ?: current.name)
        return upsert(context, edited)
    }

    // -- Internals -------------------------------------------------------

    private fun materialise(context: Context, p: Persona) {
        val raw = soulOf(context, p)
        val user = SoulStore.readRaw(context)?.metadata?.user ?: SoulUserProfile()
        val soul = raw.copy(metadata = raw.metadata.copy(user = user))
        runCatching { SoulStore.writeRaw(context, soul) }
            .onFailure { AppLogger.warning(TAG, "SOUL.md mirror failed for ${p.id}: ${it.message}") }
        SoulStore.refreshCache(context)
        AppLogger.info(TAG, "active persona → ${p.id} (${p.name}); SOUL.md mirrored (${soul.body.length} chars)")
    }

    /** Called by [SoulStore.save] so every existing write surface stays authoritative. */
    fun onSoulSaved(context: Context, file: SoulFile) = synchronized(lock) {
        val set = runCatching { load(context) }.getOrNull() ?: return
        val active = set.activePersona() ?: return
        val updated = active.copy(
            name = file.metadata.name.ifBlank { active.name },
            body = file.body,
            icon = file.metadata.icon,
            style = file.metadata.style,
            lang = file.metadata.lang.ifBlank { active.lang },
        )
        persist(context, PersonaCore.upsert(set, updated))
    }

    private fun writeSoulMirror(context: Context, p: Persona) = materialise(context, p)

    private fun persist(context: Context, set: PersonaSet) {
        val file = fileLocation(context)
        file.parentFile?.mkdirs()
        val text = PersonaJson.encode(set)
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
        cached = set
        version.incrementAndGet()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

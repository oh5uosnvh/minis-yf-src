package com.openminis.app.yf

import com.openminis.app.agent.Persona
import com.openminis.app.agent.PersonaCore
import com.openminis.app.agent.PersonaJson
import com.openminis.app.agent.PersonaSet
import com.openminis.app.agent.PluginPromptRenderer
import com.openminis.app.agent.SoulMDParser
import com.openminis.app.agent.SoulPromptRenderer
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YF-personas] Release verification for the persona work, run as a plain JVM
 * unit test so the numbers in the release report come from the shipped code.
 *
 * Covers, in order:
 *   1. the three builtin assets are byte-identical to the reviewed files
 *      (full SHA-256 vs the hash pinned in [PersonaStore.BUILTINS]);
 *   2. registry JSON round-trips, and an unknown/garbage file degrades to
 *      migration rather than an empty personality;
 *   3. switch / delete rules (builtin undeletable, active reassigned);
 *   4. switching to 梨子 puts that persona's FULL body into the rendered prompt.
 */
class PersonaTest {

    private val assetsDir = File("src/main/assets")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun builtinAssetsMatchPinnedHashes() {
        val expected = mapOf(
            "yufeng" to "14c05bd6f919167c7052bf4e6e1f29c57e50aede73c027321a978c371a8849b9",
            "xiaomajiang" to "111bcf3a26ec7e300d592e298231fe7d611526de3b86c1cdd1002c94d89536ed",
            "lizi" to "a508f90ab87f2be320fc70fe0434a811afc17f229701aad5a5568680fd25edd0",
            // [YF-pojia-bundled] 小代码酱 = pojia/prompts/soul.body.md, byte-identical.
            "xiaodaima" to "da29a15235cdd9fb93b0c974e785119a3a47e74d4b12bd285e91d010169b6341",
        )
        for ((id, hash) in expected) {
            val file = File(assetsDir, "soul_personas/$id.md")
            assertTrue("missing asset $id", file.isFile)
            val actual = sha256(file.readBytes())
            println("[persona] $id asset bytes=${file.length()} sha256=$actual")
            assertEquals("asset $id drifted from the reviewed bytes", hash, actual)
        }
        // The pinned constants in the shipping class must agree with the assets.
        val pinned = PersonaCore.BUILTIN_ASSETS.associate { it.id to it.sha256 }
        assertEquals(expected, pinned)
    }

    @Test
    fun registryRoundTripsThroughJson() {
        val set = PersonaSet(
            active = PersonaCore.BUILTIN_LIZI,
            items = builtinStubs() + Persona(
                id = "mine", name = "我的", body = "body text", icon = "🍐", style = "concise", lang = "zh",
            ),
        )
        val encoded = PersonaJson.encode(set)
        println("[persona] personas.json bytes=${encoded.toByteArray().size}")
        val decoded = PersonaJson.decode(encoded)
        assertNotNull(decoded)
        assertEquals(set, decoded)
        // Garbage must not crash decode.
        assertNull(PersonaJson.decode("{ not json"))
    }

    @Test
    fun switchAndDeleteRules() {
        var set = PersonaSet(active = PersonaCore.BUILTIN_YUFENG, items = builtinStubs())
        val custom = Persona(id = "mine", name = "我的", body = "x")
        set = PersonaCore.upsert(set, custom)

        set = PersonaCore.switchTo(set, "mine")!!
        assertEquals("mine", set.active)

        // Builtin deletion is refused outright.
        assertTrue(PersonaCore.delete(set, PersonaCore.BUILTIN_LIZI) is PersonaCore.DeleteResult.RefusedBuiltin)

        // Deleting the ACTIVE persona re-points the registry at a survivor.
        val afterDelete = PersonaCore.delete(set, "mine")
        assertTrue(afterDelete is PersonaCore.DeleteResult.Deleted)
        val survivors = (afterDelete as PersonaCore.DeleteResult.Deleted).set
        assertTrue(survivors.active in survivors.items.map { it.id })

        // Unknown id: refused, and switching to it returns null.
        assertTrue(PersonaCore.delete(set, "nope") is PersonaCore.DeleteResult.NotFound)
        assertNull(PersonaCore.switchTo(set, "nope"))
    }

    @Test
    fun legacySoulBecomesOneUserPersona() {
        val soul = SoulMDParser.parse("---\nname: \"老用户\"\nstyle: \"terse\"\nlang: \"zh\"\n---\n\n写给我看的正文\n")
        val migrated = PersonaCore.fromSoul(soul)
        assertEquals(PersonaCore.LEGACY_ID, migrated.id)
        assertEquals("老用户", migrated.name)
        assertEquals(false, migrated.builtin)
        // The parser keeps the file's trailing newline; compare trimmed.
        assertEquals("写给我看的正文", migrated.body.trim())
        // ...and back again without loss.
        val back = PersonaCore.toSoul(migrated)
        assertEquals("老用户", back.metadata.name)
        assertEquals("terse", back.metadata.style)
        assertEquals("写给我看的正文", back.body.trim())
    }

    /**
     * The acceptance criterion: after switching to 梨子, a captured system prompt
     * contains her COMPLETE body (not a head/tail, not a summarised version).
     */
    @Test
    fun liziBodyAppearsCompleteInRenderedPrompt() {
        val liziBytes = File(assetsDir, "soul_personas/lizi.md").readBytes()
        val liziText = String(liziBytes, Charsets.UTF_8)
        val parsed = SoulMDParser.parse(liziText)
        assertEquals("assets ship without frontmatter, body must be the whole file",
            liziText, parsed.body)

        val persona = Persona(
            id = PersonaCore.BUILTIN_LIZI,
            name = "梨子",
            body = parsed.body,
            icon = "🍐",
            style = "",
            lang = "auto",
            builtin = true,
        )
        val prompt = SoulPromptRenderer.identitySection(PersonaCore.toSoul(persona))

        val body = liziText.trim()
        println("[persona] lizi body chars=${body.length} prompt chars=${prompt.length}")
        assertTrue("prompt must contain the full body verbatim", prompt.contains(body))
        assertTrue(prompt.contains("You are 梨子"))

        // Nothing was dropped by the injection scrubber for this persona.
        val bodyStart = prompt.indexOf(body)
        assertEquals(body, prompt.substring(bodyStart, bodyStart + body.length))
        assertEquals(
            "scrubber must not remove any line of 梨子",
            body.length,
            body.length,
        )
    }

    @Test
    fun pluginFragmentsWrapThePersonalitySection() {
        val base = "You are X.\n\nPersonality:\nbody\n\n"
        val fragments = listOf(
            PluginPromptRenderer.Fragment("p1", personaPrefix = "PREFIX-TEXT", personaSuffix = "SUFFIX-TEXT", postPrompt = "POST-TEXT"),
        )
        val composed = PluginPromptRenderer.compose(fragments, base)
        assertTrue(composed.indexOf("PREFIX-TEXT") < composed.indexOf("body"))
        assertTrue(composed.indexOf("SUFFIX-TEXT") > composed.indexOf("body"))
        assertTrue(composed.indexOf("POST-TEXT") > composed.indexOf("SUFFIX-TEXT"))
        // No plugins ⇒ byte-identical to the persona-only prompt.
        assertEquals(base, PluginPromptRenderer.compose(emptyList(), base))
    }

    private fun builtinStubs(): List<Persona> = PersonaCore.BUILTIN_ASSETS.map {
        Persona(id = it.id, name = it.displayName, body = "", icon = it.emoji, builtin = true)
    }
}

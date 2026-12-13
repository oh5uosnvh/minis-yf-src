package com.openminis.app.yf

import com.openminis.app.data.model.LLMModel
import com.openminis.app.ui.settings.*
import org.junit.Assert.*
import org.junit.Test

class ProviderSelectionTest {
    private fun model(id: String) = LLMModel(id, id, "Test")

    @Test fun replacementIsScopedToTheLatestCatalog() {
        val catalog = listOf(model("new"), model("kept"), model("new"))
        assertEquals(listOf(model("new")), selectedModels(catalog, setOf("obsolete", "new")))
        assertEquals(emptyList<LLMModel>(), selectedModels(catalog, emptySet()))
        assertNull(selectedModels(emptyList(), setOf("obsolete")))
    }

    @Test fun classifyModelIds() {
        assertEquals("embedding", modelCapability("text-embedding-3-small"))
        assertEquals("vision", modelCapability("Qwen2.5-VL-72B"))
        assertEquals("reasoning", modelCapability("deepseek/deepseek-r1"))
        assertEquals("chat", modelCapability("deepseek-chat"))
        assertEquals("-", modelCapability("unclassified"))
    }
}

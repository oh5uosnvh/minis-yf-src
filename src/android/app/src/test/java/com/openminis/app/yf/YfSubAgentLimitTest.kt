package com.openminis.app.yf

import com.openminis.app.ProductionSources
import com.openminis.app.agent.jobs.AgentJobRegistry
import com.openminis.app.agent.jobs.SubAgentConcurrencySetting
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [YF-subagent-limit] Settings › Sub Agents › 子代理任务上限.
 *
 * Default is the minis upstream 3; the user can set 1..16; the value reaches
 * the per-parent admission cap used by canStartChildJob; and the settings page
 * carries the numeric input plus the memory/OOM footer.
 */
class YfSubAgentLimitTest {

    @Before
    fun setUp() {
        AgentJobRegistry.resetForTest()
    }

    @After
    fun tearDown() {
        AgentJobRegistry.setUserMaxConcurrentChildJobs(SubAgentConcurrencySetting.DEFAULT)
        AgentJobRegistry.resetForTest()
    }

    @Test
    fun `default is the upstream 3 and bounds are 1 to 16`() {
        assertEquals(3, SubAgentConcurrencySetting.DEFAULT)
        assertEquals(3, AgentJobRegistry.MAX_CONCURRENT_CHILD_JOBS_PER_PARENT)
        assertEquals(1, SubAgentConcurrencySetting.MIN)
        assertEquals(16, SubAgentConcurrencySetting.MAX)
        assertEquals(1, SubAgentConcurrencySetting.clamp(0))
        assertEquals(1, SubAgentConcurrencySetting.clamp(-5))
        assertEquals(16, SubAgentConcurrencySetting.clamp(99))
        assertEquals(5, SubAgentConcurrencySetting.clamp(5))
    }

    @Test
    fun `setting the limit changes admission immediately and clamps out of range`() {
        AgentJobRegistry.setUserMaxConcurrentChildJobs(5)
        assertEquals(5, AgentJobRegistry.maxConcurrentChildJobsPerParent)
        AgentJobRegistry.setUserMaxConcurrentChildJobs(999)
        assertEquals(16, AgentJobRegistry.maxConcurrentChildJobsPerParent)
        AgentJobRegistry.setUserMaxConcurrentChildJobs(0)
        assertEquals(1, AgentJobRegistry.maxConcurrentChildJobsPerParent)
        AgentJobRegistry.setUserMaxConcurrentChildJobs(3)
        assertEquals(3, AgentJobRegistry.maxConcurrentChildJobsPerParent)
    }

    @Test
    fun `the settings screen has the numeric input and the memory warning footer`() {
        val screen = ProductionSources.read("ui/settings/SubAgentsScreen.kt")
        assertTrue("numeric field", screen.contains("KeyboardType.Number"))
        assertTrue("bounded digits", screen.contains(".filter { it.isDigit() }.take(2)"))
        assertTrue("writes through the setting", screen.contains("SubAgentConcurrencySetting.set(context, n)"))
        assertTrue("row rendered after add", screen.indexOf("SubAgentConcurrencyRow(context)") > screen.indexOf("R.string.sub_agents_add"))
        assertTrue("reads stored value", screen.contains("SubAgentConcurrencySetting.get(context)"))
        assertTrue("section carries the footer", screen.contains("R.string.sub_agents_concurrency_footer"))

        val setting = ProductionSources.read("agent/jobs/SubAgentConcurrencySetting.kt")
        assertTrue("persisted in the shared agent prefs", setting.contains("AgentToolSwitch.PREFS"))
        assertTrue("applied on set", setting.contains("AgentJobRegistry.setUserMaxConcurrentChildJobs(v)"))
        assertTrue("applied at startup", ProductionSources.read("MinisApp.kt").contains("SubAgentConcurrencySetting.applyStored(this)"))

        val reg = ProductionSources.read("agent/jobs/AgentJobRegistry.kt")
        assertTrue("release-honoured setter exists", reg.contains("fun setUserMaxConcurrentChildJobs(n: Int)"))
        assertTrue("admission reads the live cap", reg.contains("runningChildJobCount(parentSessionId) < maxConcurrentChildJobsPerParent"))

        val tools = ProductionSources.read("tools/AgentTools.kt")
        assertTrue("tool text reads the live cap", tools.contains("AgentJobRegistry.maxConcurrentChildJobsPerParent} run at once in this conversation"))
        assertFalse("not the frozen constant", tools.contains("AgentJobRegistry.MAX_CONCURRENT_CHILD_JOBS_PER_PARENT} run at once"))
    }

    @Test
    fun `the memory warning strings exist in base and the covered locales`() {
        val res = java.io.File("src/main/res")
        for (dir in listOf("values", "values-zh", "values-zh-rTW", "values-ja", "values-ko", "values-de", "values-es", "values-fr", "values-hr")) {
            val text = java.io.File(res, "$dir/strings.xml").readText()
            assertTrue("$dir title", text.contains("name=\"sub_agents_concurrency_title\""))
            assertTrue("$dir footer", text.contains("name=\"sub_agents_concurrency_footer\""))
            assertTrue("$dir unit", text.contains("name=\"sub_agents_concurrency_unit\""))
        }
        val zh = java.io.File(res, "values-zh/strings.xml").readText()
        assertTrue("zh title", zh.contains("子代理任务上限"))
        assertTrue("zh warns about memory", zh.contains("内存") && zh.contains("闪退"))
    }
}

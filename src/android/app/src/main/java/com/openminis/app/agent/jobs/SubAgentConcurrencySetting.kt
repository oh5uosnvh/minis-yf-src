package com.openminis.app.agent.jobs

import android.content.Context

/**
 * [YF-subagent-limit] Settings › Sub Agents › 子代理任务上限.
 *
 * The shipped cap (minis upstream default) is 3 sub-agent jobs running at once
 * per parent conversation; further delegations queue. This lets the user raise
 * or lower it, persisted in the same `agent_settings` prefs file the tool
 * switches use.
 *
 * The value is applied to [AgentJobRegistry.maxConcurrentChildJobsPerParent]
 * at app start and whenever the settings field changes, so the admission check
 * (`canStartChildJob`) and the tool text the model reads both follow it.
 *
 * Bounds are deliberate: at least 1 (0 would deadlock every delegation), at
 * most [MAX] (each child is a full model loop holding memory on a phone; the
 * footer warns about OOM).
 */
object SubAgentConcurrencySetting {

    const val KEY = "agent.subagents.max_concurrent"

    /** minis upstream default: 3 concurrent sub-agent tasks per parent. */
    const val DEFAULT = AgentJobRegistry.MAX_CONCURRENT_CHILD_JOBS_PER_PARENT

    const val MIN = 1
    const val MAX = 16

    fun clamp(n: Int): Int = n.coerceIn(MIN, MAX)

    fun get(context: Context): Int {
        val p = context.applicationContext
            .getSharedPreferences(com.openminis.app.tools.AgentToolSwitch.PREFS, Context.MODE_PRIVATE)
        return clamp(p.getInt(KEY, DEFAULT))
    }

    /** Persists [n] (clamped) and applies it to the registry immediately. */
    fun set(context: Context, n: Int): Int {
        val v = clamp(n)
        context.applicationContext
            .getSharedPreferences(com.openminis.app.tools.AgentToolSwitch.PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY, v).apply()
        AgentJobRegistry.setUserMaxConcurrentChildJobs(v)
        return v
    }

    /** Applies the stored value (or the default) to the registry. */
    fun applyStored(context: Context): Int {
        val v = get(context)
        AgentJobRegistry.setUserMaxConcurrentChildJobs(v)
        return v
    }
}

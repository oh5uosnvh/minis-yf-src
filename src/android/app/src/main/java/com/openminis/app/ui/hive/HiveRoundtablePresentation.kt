package com.openminis.app.ui.hive

import android.content.Context
import com.openminis.app.R
import com.openminis.app.ui.hive.HiveRoundtableProtocol.Evidence
import com.openminis.app.ui.hive.HiveRoundtableRunner.Stop

internal class HiveRoundtablePresentation(private val context: Context) {
    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    fun opening(proposal: HiveRoundtableRunner.Proposal): String = buildString {
        appendLine(text(R.string.yf_hive_roundtable_opening, proposal.id))
        appendLine()
        appendLine(inert(proposal.opening.claim))
        append(evidence(proposal.opening.evidence))
    }

    fun discussion(event: HiveRoundtableRunner.Discussion): String = when (event) {
        is HiveRoundtableRunner.Discussion.Challenge -> with(event.item) {
            "**$id · $critic → ${challenge.target}**\n\n${inert(challenge.issue)}\n\n" +
                evidence(challenge.evidence) + "\n\n" + text(R.string.yf_hive_roundtable_invalidate, inert(challenge.wouldChange))
        }
        is HiveRoundtableRunner.Discussion.Reply -> with(event) {
            "**$id · ${body.stance}**\n\n" + text(R.string.yf_hive_roundtable_response, inert(body.explanation)) + "\n\n" + evidence(body.evidence)
        }
        is HiveRoundtableRunner.Discussion.Check -> "**${event.item.id} · ${event.item.reviewer} → ${event.item.proposal}**\n\n" +
            text(findingLabel(event.body.finding)) + "\n\n" + evidence(event.body.evidence)
    }

    private fun findingLabel(finding: HiveRoundtableProtocol.Finding): Int = when (finding) {
        HiveRoundtableProtocol.Finding.SUPPORTS -> R.string.yf_hive_roundtable_supports
        HiveRoundtableProtocol.Finding.CHALLENGES -> R.string.yf_hive_roundtable_challenges
        HiveRoundtableProtocol.Finding.INCONCLUSIVE -> R.string.yf_hive_roundtable_inconclusive
        HiveRoundtableProtocol.Finding.DRAFT -> R.string.yf_hive_roundtable_draft
    }

    fun final(result: HiveRoundtableRunner.Result): String = buildString {
        appendLine("## " + text(R.string.yf_hive_roundtable))
        appendLine()
        appendLine(text(when (result.stop) {
            Stop.REVIEWED -> R.string.yf_hive_roundtable_reviewed
            Stop.STAGNANT -> R.string.yf_hive_roundtable_stagnant
            Stop.BUDGET -> R.string.yf_hive_roundtable_budget
            Stop.TOO_FEW -> R.string.yf_hive_roundtable_too_few
        }))
        if (result.unavailable > 0) appendLine(text(R.string.yf_hive_roundtable_unavailable, result.unavailable))
        appendLine()
        appendLine(result.deliverable?.let(::inert) ?: text(R.string.yf_hive_roundtable_no_summary))
        if (result.board.objections.isNotEmpty()) {
            appendLine()
            appendLine("### " + text(R.string.yf_hive_roundtable_dissent))
            result.board.objections.forEach { d ->
                appendLine()
                appendLine("**${d.id} · ${d.critic} → ${d.challenge.target}**")
                appendLine(inert(d.challenge.issue))
                appendLine(evidence(d.challenge.evidence))
                appendLine(text(R.string.yf_hive_roundtable_invalidate, inert(d.challenge.wouldChange)))
                val response = d.response
                appendLine(if (response == null) text(R.string.yf_hive_roundtable_no_response) else
                    text(R.string.yf_hive_roundtable_response, inert(response.explanation)))
                if (response != null) appendLine(evidence(response.evidence))
            }
        }
        if (result.board.checks.isNotEmpty()) {
            appendLine()
            appendLine("### " + text(R.string.yf_hive_roundtable_checks))
            result.board.checks.forEach { v ->
                appendLine()
                appendLine("**${v.id} · ${v.proposal}** · ${v.request.source}")
                appendLine(inert(v.request.question))
                val report = v.report
                if (report != null) {
                    val finding = when (report.finding) {
                        HiveRoundtableProtocol.Finding.SUPPORTS -> R.string.yf_hive_roundtable_supports
                        HiveRoundtableProtocol.Finding.CHALLENGES -> R.string.yf_hive_roundtable_challenges
                        HiveRoundtableProtocol.Finding.INCONCLUSIVE -> R.string.yf_hive_roundtable_inconclusive
                        HiveRoundtableProtocol.Finding.DRAFT -> R.string.yf_hive_roundtable_draft
                    }
                    appendLine("${v.reviewer} · ${text(finding)}")
                    appendLine(evidence(report.evidence))
                } else appendLine(text(if (v.reviewer == null) R.string.yf_hive_roundtable_pending else R.string.yf_hive_roundtable_no_report))
            }
        }
    }

    private fun evidence(evidence: Evidence): String = if (evidence.source == "NONE")
        text(R.string.yf_hive_roundtable_reasoning, inert(evidence.basis))
    else text(R.string.yf_hive_roundtable_evidence, evidence.source, inert(evidence.basis))

    companion object {
        /** The normal chat renderer automatically loads Markdown media. Keep model text inert. */
        internal fun inert(value: String): String = value.map { c -> when (c) {
            '[' -> '［'
            ']' -> '］'
            '<' -> '＜'
            '>' -> '＞'
            '`' -> '｀'
            else -> c
        } }.joinToString("")
    }
}

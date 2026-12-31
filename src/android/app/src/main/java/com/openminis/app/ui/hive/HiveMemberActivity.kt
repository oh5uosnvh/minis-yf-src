package com.openminis.app.ui.hive

internal enum class HiveMemberPhase { WAITING, PLANNING, ANSWERING, REVIEWING, COMPLETED, FAILED, STOPPED }

/** Keep member identity stable when a seat changes models. */
internal fun replaceHiveModel(
    members: List<HiveMember>, seatId: String, entryId: String, label: String,
): List<HiveMember> {
    if (members.any { it.seatId != seatId && it.entryId == entryId }) return members
    return members.map { if (it.seatId == seatId) it.copy(entryId = entryId, label = label) else it }
}

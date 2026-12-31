package com.openminis.app.ui.hive

import kotlinx.serialization.json.*

/** Pure projection of the DSH Go room event format. No I/O, dispatch, or tool execution. */
internal object DshRoomProjection {
    const val REVISION = "f23b35dda18a5b71d40b1e7041e072a34a5f3569"

    data class Room(
        val order: List<String>,
        val about: JsonObject?,
        val paused: Boolean,
        val deleted: Boolean,
        val seats: List<JsonObject>,
        val activeTasks: List<JsonObject>,
        val allTasks: List<JsonObject>,
        val readyTaskIds: List<String>,
    )

    private data class Event(val id: String, val clock: Long, val fields: JsonObject) {
        val change get() = fields.obj("change")
        val done get() = change?.text("state") == "done"
    }

    private val canonical = compareBy<Event>({ it.clock }, { it.id })
    private val states = setOf("open", "doing", "need", "done")
    private val editableSeatFields = listOf("cwd", "mode", "model", "effort")

    fun derive(records: Iterable<JsonObject>): Room {
        val byId = mutableMapOf<String, Event>()
        for (fields in records) {
            val id = requireNotNull(fields.text("id")?.takeIf(String::isNotEmpty)) { "Missing room event id" }
            val stamp = requireNotNull(fields["at"] as? JsonArray) { "Missing room event timestamp" }
            val clock = requireNotNull((stamp.firstOrNull() as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull)
            require(clock >= 0 && !((stamp.getOrNull(1) as? JsonPrimitive)?.takeIf { it.isString }?.content).isNullOrEmpty()) { "Invalid room event timestamp" }
            val previous = byId.putIfAbsent(id, Event(id, clock, fields))
            require(previous == null || previous.fields == fields) { "Conflicting duplicate room event id" }
        }
        val events = byId.values.sortedWith(canonical)
        val removed = events.mapNotNull { event ->
            event.fields.text("seatRemove") ?: event.fields.obj("seatRemove")?.text("seat")
        }.toSet()
        val seats = linkedMapOf<String, MutableMap<String, JsonElement>>()
        val created = linkedMapOf<String, Event>()
        val children = HashMap<String, MutableList<Event>>()
        val archived = mutableSetOf<String>()
        var paused = false
        var deleted = false
        var about: JsonObject? = null
        for (event in events) {
            val data = event.fields
            if (about == null) about = data.obj("open")
            data.bool("paused")?.let { paused = it }
            if (data.bool("deleted") == true) deleted = true
            data.obj("boardCleared")?.array("ids")?.mapNotNullTo(archived) { it.string() }
            data.obj("add")?.text("id")?.let { created.putIfAbsent(it, event) }
            data.text("on")?.let { children.getOrPut(it, ::mutableListOf).add(event) }

            val seat = data.obj("seat")
            val id = seat?.text("id")?.takeIf(String::isNotEmpty)
            val mode = data.obj("seatMode")
            val binding = data.obj("seatRebind")
            when {
                id != null -> if (id !in removed && id !in seats) {
                    seats[id] = requireNotNull(seat).toMutableMap().apply {
                        editableSeatFields.filter { seat.text(it).isNullOrEmpty() }.forEach { remove(it) }
                    }
                }
                mode != null -> {
                    val value = mode.text("mode")?.takeIf(String::isNotEmpty)
                    if (value != null) seats[mode.text("seat")]?.set("mode", JsonPrimitive(value))
                }
                binding != null -> seats[binding.text("seat")]?.let { target ->
                    for (key in listOf("agent", "node", "label", "name")) {
                        binding.text(key)?.takeIf(String::isNotEmpty)?.let { target[key] = JsonPrimitive(it) }
                    }
                    for (key in editableSeatFields) {
                        val value = binding[key] ?: continue
                        val text = value.string()
                        if (value === JsonNull || text == "") target.remove(key)
                        else if (text != null) target[key] = value
                    }
                }
            }
        }
        val resolved = created.mapValues { (_, first) -> projectTask(first, children) }
        val live = resolved.filterNot { (id, task) -> id in archived && task.text("state") == "done" }
        val ready = live.filter { (_, task) ->
            task.text("state") == "open" && task.array("needs").orEmpty().all { dep ->
                resolved[dep.string()]?.text("state") == "done"
            }
        }
        return Room(events.map(Event::id), about, paused, deleted, seats.values.map(::JsonObject), live.values.toList(), resolved.values.toList(), ready.keys.toList())
    }

    /** Iterative post-order and a branch-local cycle fence keep malformed logs from overflowing the stack. */
    private fun projectTask(root: Event, children: Map<String, List<Event>>): JsonObject {
        data class Reach(val done: Boolean, val length: Int)
        data class Frame(val event: Event, val edges: Iterator<Event>, val continuations: MutableList<Pair<Event, Reach>> = mutableListOf())
        val stack = ArrayDeque<Frame>()
        val visiting = mutableSetOf<String>()
        fun push(event: Event) {
            visiting += event.id
            stack.addLast(Frame(event, children[event.id].orEmpty().iterator()))
        }
        val ranksById = mutableMapOf<String, List<Event>>()
        push(root)
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.edges.hasNext()) {
                val child = frame.edges.next()
                if (child.id !in visiting) push(child)
                continue
            }
            stack.removeLast()
            visiting -= frame.event.id
            val ranked = frame.continuations.sortedWith { left, right ->
                compareValues(right.second.done, left.second.done).takeIf { it != 0 }
                    ?: compareValues(right.second.length, left.second.length).takeIf { it != 0 }
                    ?: canonical.compare(left.first, right.first)
            }
            val winner = ranked.firstOrNull()?.second
            ranksById[frame.event.id] = ranked.map { it.first }
            val reach = Reach(frame.event.done || winner?.done == true, 1 + (winner?.length ?: 0))
            stack.lastOrNull()?.continuations?.add(frame.event to reach)
        }
        val finishes = mutableListOf<Event>()
        // The wire contract orders alternative finishes by ranked branch, then
        // by completion from the leaf back to the branch point.
        val visit = ArrayDeque<Pair<Event, Boolean>>()
        visit.addLast(root to false)
        while (visit.isNotEmpty()) {
            val (event, expanded) = visit.removeLast()
            if (expanded) {
                if (event.done) finishes += event
            } else {
                visit.addLast(event to true)
                ranksById[event.id].orEmpty().asReversed().forEach { visit.addLast(it to false) }
            }
        }
        val task = linkedMapOf<String, JsonElement>(
            "steps" to JsonArray(emptyList()), "needs" to JsonArray(emptyList()), "state" to JsonPrimitive("open"),
            "who" to JsonNull, "step" to JsonPrimitive(0),
        )
        task.putAll(requireNotNull(root.fields.obj("add")))
        root.fields["by"]?.let { task["by"] = it }
        val path = mutableSetOf<String>()
        var at = root
        while (path.add(at.id)) {
            at.change?.let { change ->
                val state = change.text("state")
                if (state == "doing" && "who" in change) at.fields["time"]?.let { task["since"] = it }
                change.forEach { (key, value) -> if (key != "state") task[key] = value }
                if (state != null && state in states) task["state"] = JsonPrimitive(state)
            }
            task["rev"] = JsonPrimitive(at.id)
            at.fields["time"]?.let { task["time"] = it }
            at = ranksById[at.id]?.firstOrNull() ?: break
        }
        task["others"] = JsonArray(finishes.asSequence().filter { it.id !in path }.map { event ->
            buildJsonObject {
                event.fields["by"]?.let { put("who", it) }
                event.change?.get("result")?.let { put("result", it) }
            }
        }.toList())
        return JsonObject(task)
    }

    private fun JsonElement?.string() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.text(key: String) = get(key).string()
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject
    private fun JsonObject.array(key: String) = get(key) as? JsonArray
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
}

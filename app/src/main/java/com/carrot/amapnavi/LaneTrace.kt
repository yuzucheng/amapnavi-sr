package com.carrot.amapnavi

import com.google.gson.Gson
import java.io.File
import java.util.ArrayDeque

/** Only lane observations. No GPS, road names, destination, device id or keys. */
internal object LaneTrace {
    data class Frame(val input: SrLaneStabilizer.Input, val output: SrLaneStabilizer.Output)
    private val ring = ArrayDeque<Frame>()
    @Synchronized fun capture(input: SrLaneStabilizer.Input, output: SrLaneStabilizer.Output) {
        while (ring.size >= 2400 || (ring.isNotEmpty() && input.nowMs - ring.first.input.nowMs > 90_000L))
            ring.removeFirst()
        ring.add(Frame(input, output))
    }

    @Synchronized private fun snapshot() = ring.toList()

    fun save(dir: File): File {
        val frames = snapshot()
        require(frames.isNotEmpty())
        dir.mkdirs()
        val gson = Gson()
        val roads = mutableMapOf<String, String>()
        val ids = mutableMapOf(0 to 0)
        val out = File(dir, "lanes-${System.currentTimeMillis()}.jsonl")
        out.bufferedWriter().use { writer ->
            for ((i, o) in frames) {
                val safe = i.copy(roadName = if (i.roadName.isBlank()) "" else
                    roads.getOrPut(i.roadName) { "road${roads.size}" },
                    mapKey = ids.getOrPut(i.mapKey) { ids.size })
                writer.appendLine(gson.toJson(Frame(safe, o)))
            }
        }
        dir.listFiles()?.filter { it.name.matches(Regex("lanes-[0-9]+[.]jsonl")) }
            ?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }
        return out
    }
}

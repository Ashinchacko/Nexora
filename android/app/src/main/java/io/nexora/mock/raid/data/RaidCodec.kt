package io.nexora.mock.raid.data

import org.json.JSONArray
import org.json.JSONObject

/** Explicit versioned schema: no object deserialization or unbounded collections. */
internal object RaidCodec {
    const val MAX_SERIALIZED = 512 * 1024
    const val MAX_JOBS = 64
    const val MAX_LOGS = 128
    private fun obj(vararg fields: Pair<String, Any?>) = JSONObject().apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }
    private fun JSONObject.stringOrNull(k: String) = if (isNull(k)) null else getString(k)
    private inline fun <reified E: Enum<E>> JSONObject.enum(k: String): E = enumValueOf(getString(k))
    private fun <T> JSONObject.list(k: String, max: Int, read: (JSONObject) -> T): List<T> = getJSONArray(k).let { a -> require(a.length() <= max); (0 until a.length()).map { read(a.getJSONObject(it)) } }
    private fun JSONObject.strings(k: String): List<String> = getJSONArray(k).let { a -> require(a.length() <= 128); (0 until a.length()).map { a.getString(it) } }
    fun encode(s: RaidState): String = obj("v" to 1, "now" to s.now, "rev" to s.revision, "next" to s.nextId,
        "disks" to JSONArray(s.drives.map { d -> obj("id" to d.id, "serial" to d.serial, "device" to d.deviceName, "model" to d.model, "size" to d.capacityBytes, "kind" to d.kind.name, "health" to d.health.name, "connected" to d.connected, "prepared" to d.prepared, "fs" to d.filesystem.name, "removable" to d.removable, "erase" to d.secureEraseSupported, "system" to d.system, "smart" to d.smartSummary, "temp" to d.temperatureC) }),
        "arrays" to JSONArray(s.arrays.map { a -> obj("id" to a.id, "name" to a.name, "level" to a.level.name, "size" to a.componentBytes, "fs" to a.filesystem.name, "spares" to JSONArray(a.spares), "on" to a.assembled, "mount" to a.mountPath, "discovery" to a.discoveredLevel, "members" to JSONArray(a.members.map { obj("disk" to it.driveId, "slot" to it.slot, "status" to it.status.name) })) }),
        "nodes" to JSONArray(s.dependencies.map { obj("id" to it.id, "label" to it.label, "kind" to it.kind.name, "parents" to JSONArray(it.dependsOn.toList()), "active" to it.active, "resolved" to it.resolved) }),
        "jobs" to JSONArray(s.jobs.map { obj("id" to it.id, "target" to it.targetId, "kind" to it.kind.name, "total" to it.totalBytes, "done" to it.completedBytes, "rate" to it.rateBytesPerSecond, "status" to it.status.name, "msg" to it.message) }),
        "logs" to JSONArray(s.logs.map { obj("at" to it.at, "target" to it.targetId, "msg" to it.message) })).toString().also { require(it.length <= MAX_SERIALIZED) }
    fun decode(raw: String): RaidState {
        require(raw.length <= MAX_SERIALIZED)
        val o = JSONObject(raw); require(o.getInt("v") == 1)
        return RaidState(
            o.list("disks", 64) { d -> RaidDrive(d.getString("id"), d.getString("serial"), d.getString("device"), d.getString("model"), d.getLong("size"), d.enum("kind"), d.enum("health"), d.getBoolean("connected"), d.getBoolean("prepared"), d.enum("fs"), d.getBoolean("removable"), d.getBoolean("erase"), d.getBoolean("system"), d.getString("smart"), if (d.isNull("temp")) null else d.getInt("temp")) },
            o.list("arrays", 32) { a -> RaidArray(a.getString("id"), a.getString("name"), a.enum("level"), a.list("members", 64) { RaidMember(it.getString("disk"), it.getInt("slot"), it.enum("status")) }, a.getLong("size"), a.enum("fs"), a.strings("spares"), a.getBoolean("on"), a.stringOrNull("mount"), a.stringOrNull("discovery")) },
            o.list("nodes", 128) { RaidDependency(it.getString("id"), it.getString("label"), it.enum("kind"), it.strings("parents").toSet(), it.getBoolean("active"), it.getBoolean("resolved")) },
            o.list("jobs", MAX_JOBS) { RaidJob(it.getString("id"), it.getString("target"), it.enum("kind"), it.getLong("total"), it.getLong("done"), it.getLong("rate"), it.enum("status"), it.getString("msg")) },
            o.list("logs", MAX_LOGS) { RaidLog(it.getLong("at"), it.getString("target"), it.getString("msg")) }, o.getLong("now"), o.getLong("rev"), o.getLong("next")).also(::validate)
    }
    fun validate(s: RaidState) {
        require(s.now in 0..253402300799000L && s.nextId in 1 until Long.MAX_VALUE && s.revision in 0 until Long.MAX_VALUE)
        require(s.drives.size in 1..64 && s.arrays.size <= 32 && s.dependencies.size <= 128 && s.jobs.size <= MAX_JOBS && s.logs.size <= MAX_LOGS)
        val diskIds = s.drives.map { it.id }; val ids = diskIds + s.arrays.map { it.id }
        require(ids.distinct().size == ids.size && ids.all { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) })
        require(s.drives.all { it.capacityBytes > 0 && it.serial.length in 1..80 } && s.drives.map { it.serial }.distinct().size == diskIds.size)
        val attached = mutableSetOf<String>(); val mounts = mutableSetOf<String>()
        s.arrays.forEach { a ->
            require(a.componentBytes > 0 && a.members.size <= 64 && a.members.map { it.slot }.sorted() == a.members.indices.toList())
            require(a.members.map { it.driveId }.distinct().size == a.members.size)
            if (a.level != RaidLevel.Unsupported) RaidRules.capacity(a.level, a.members.map { a.componentBytes })
            require(a.members.filter { it.status != RaidMemberStatus.Missing }.all { s.drive(it.driveId)?.capacityBytes?.let { bytes -> bytes >= a.componentBytes } == true && attached.add(it.driveId) })
            require(a.spares.all { it in diskIds && attached.add(it) })
            require(a.mountPath == null || (a.assembled && a.filesystem != RaidFilesystem.Unformatted && a.mountPath.matches(Regex("/mnt/[A-Za-z0-9_-]{1,80}")) && mounts.add(a.mountPath)))
        }
        val running = s.jobs.filter { it.status == RaidJobStatus.Running }; require(running.map { it.targetId }.distinct().size == running.size)
        require(s.jobs.map { it.id }.distinct().size == s.jobs.size)
        require(running.all { it.targetId in ids }); require(s.jobs.all { it.totalBytes > 0 && it.completedBytes in 0..it.totalBytes && it.rateBytesPerSecond > 0 })
    }
}

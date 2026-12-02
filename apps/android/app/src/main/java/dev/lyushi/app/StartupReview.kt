package dev.lyushi.app

import android.content.ContentValues
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 检查点只关联当前账户库，含未发队列边界及每个实体的首次修改前快照。 */
internal fun initializeStartupReview(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS startup_before(kind TEXT NOT NULL,id TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(kind,id))")
    db.execSQL("CREATE TABLE IF NOT EXISTS startup_ops(operation TEXT PRIMARY KEY)")
    db.execSQL("CREATE INDEX IF NOT EXISTS sync_active_heads ON sync_heads(id) WHERE kind='record' AND json_extract(payload,'$.deleted')=0 AND json_extract(payload,'$.ended') IS NULL")
}

internal fun Store.beginStartupReview() = transaction {
    // 尚未处理的检查点在关闭应用后继续使用，避免下次启动直接上传待核对操作。
    writableDatabase.execSQL("INSERT OR IGNORE INTO sync_meta(key,value) VALUES('startupReview','1')")
}

private fun remoteHeads(db: SQLiteDatabase, kind: String, id: String): List<JSONObject> =
    db.rawQuery("SELECT payload FROM sync_heads WHERE kind=? AND id=? ORDER BY version",arrayOf(kind,id)).use { cursor ->
        buildList { while(cursor.moveToNext()) add(JSONObject(cursor.getString(0))) }
    }

private fun business(entity: JSONObject): String = canonical(JSONObject(entity.toString()).apply { remove("version"); remove("revision") })

private data class StartupCandidate(val kind: String, val id: String, var latest: JSONObject,
    val operations: MutableList<String> = mutableListOf(), var conflicting: Boolean = false)

/** 先拉齐远端游标，再比较首同步前暂存的操作与远端版本、账本和当前计时。 */
internal fun Store.startupConflicts(): JSONArray {
    val db = readableDatabase
    val bases = mutableMapOf<Pair<String,String>,Set<String>>()
    val alreadyQueued = mutableSetOf<String>()
    val queuedDeletion = mutableMapOf<Pair<String,String>,Boolean>()
    val candidates = sortedMapOf<Pair<String,String>,StartupCandidate>(compareBy({it.first},{it.second}))
    db.rawQuery("SELECT kind,entity_id,payload,id,EXISTS(SELECT 1 FROM startup_ops WHERE operation=outbox.id) FROM outbox WHERE kind!='archive' AND EXISTS(SELECT 1 FROM startup_ops) ORDER BY rowid",null).use { rows ->
        while(rows.moveToNext()) {
            val kind = rows.getString(0); val id = rows.getString(1); val key = kind to id
            val payload = JSONObject(rows.getString(2)); val parents = payload.getJSONArray("parents")
            val entity = payload.getJSONObject("entity")
            bases.putIfAbsent(key,(0 until parents.length()).map { parents.getString(it) }.toSet())
            alreadyQueued.add(rows.getString(3))
            queuedDeletion[key] = entity.getBoolean("deleted")
            if (rows.getInt(4) != 0) {
                val candidate = candidates.getOrPut(key) { StartupCandidate(kind,id,entity) }
                candidate.latest = entity; candidate.operations.add(rows.getString(3))
            }
        }
    }
    if (candidates.isEmpty()) return JSONArray()
    val remoteActive = if (candidates.values.any { it.kind=="record" && !it.latest.getBoolean("deleted") && it.latest.isNull("ended") })
        db.rawQuery("SELECT payload FROM sync_heads WHERE kind='record' AND json_extract(payload,'$.deleted')=0 AND json_extract(payload,'$.ended') IS NULL",null).use { rows ->
            buildList { while(rows.moveToNext()) add(JSONObject(rows.getString(0))) }
        } else emptyList()
    for ((key,candidate) in candidates) {
        val local = candidate.latest
        val remote = remoteHeads(db,candidate.kind,candidate.id)
        candidate.conflicting = remote.any { it.getString("version") !in bases.getValue(key) && it.getString("version") !in alreadyQueued && business(it) != business(local) }
        if (local.getBoolean("deleted")) {
            // 删除确认后从远端出现的新子项，和本次父级删除一起交由用户核对。
            if (candidate.kind=="ledger" || (candidate.kind=="tag" && !local.has("parentId"))) {
                val childKind = if (candidate.kind=="ledger") "record" else "tag"
                val field = if (candidate.kind=="ledger") "ledgerId" else "parentId"
                db.rawQuery("SELECT DISTINCT id FROM sync_heads WHERE kind=? AND json_extract(payload,?)=? AND json_extract(payload,'$.deleted')=0",arrayOf(childKind,"$.$field",candidate.id)).use { rows ->
                    while (rows.moveToNext()) if (queuedDeletion[childKind to rows.getString(0)] != true) candidate.conflicting = true
                }
            }
            continue
        }
        if (candidate.kind == "record") {
            if (remoteHeads(db,"ledger",local.getString("ledgerId")).any { it.getBoolean("deleted") }) candidate.conflicting = true
            if (local.isNull("ended") && remoteActive.any { it.getString("id") != candidate.id }) candidate.conflicting = true
        } else if (candidate.kind == "tag" && local.has("parentId")) {
            if (remoteHeads(db,"tag",local.getString("parentId")).any { it.getBoolean("deleted") }) candidate.conflicting = true
        }
    }
    fun parentKey(candidate: StartupCandidate) = when(candidate.kind) {
        "record" -> "ledger" to candidate.latest.getString("ledgerId")
        "tag" -> "tag" to candidate.latest.optString("parentId")
        else -> null
    }
    fun ordersTag(candidate: StartupCandidate) = candidate.kind=="tag" && !candidate.latest.getBoolean("deleted") && candidate.latest.has("position")
    val conflictedOrders = mutableSetOf<String>()
    for (candidate in candidates.values) if (candidate.conflicting) {
        parentKey(candidate)?.let { candidates[it] }?.let { if (it.latest.getBoolean("deleted")) it.conflicting = true }
        if (ordersTag(candidate)) conflictedOrders.add(candidate.latest.optString("parentId"))
    }
    // 同级排序及父子删除以整组核对，免得一部分被舍弃，剩余动作继续影响数据。
    for (candidate in candidates.values) {
        val parent = parentKey(candidate)
        if (parent != null && candidates[parent]?.conflicting == true) candidate.conflicting = true
        if (ordersTag(candidate) && candidate.latest.optString("parentId") in conflictedOrders) candidate.conflicting = true
    }
    return JSONArray(candidates.values.filter { it.conflicting }.map { candidate ->
        JSONObject().put("kind",candidate.kind).put("id",candidate.id)
            .put("name",candidate.latest.optString(if (candidate.kind == "record") "task" else "name"))
            .put("operations",JSONArray(candidate.operations))
    })
}

private fun clearStartup(db: SQLiteDatabase) {
    db.execSQL("DELETE FROM sync_meta WHERE key='startupReview'")
    db.execSQL("DELETE FROM startup_ops")
    db.execSQL("DELETE FROM startup_before")
}

internal fun Store.hasStartupReview(): Boolean = DatabaseUtils.longForQuery(
    readableDatabase,"SELECT EXISTS(SELECT 1 FROM sync_meta WHERE key='startupReview')",null
) != 0L

/** 在同一写入事务检查当前任务是否仍获准，避免计划任务停用后清理前台待核对操作。 */
internal fun Store.completeStartupReview(keepConflicts: Boolean, permitted: () -> Boolean = { true }): Boolean = transaction {
    if (!permitted()) return@transaction false
    if (!keepConflicts && startupConflicts().length() != 0) return@transaction false
    if (!permitted()) return@transaction false
    clearStartup(writableDatabase); true
}

/** 确认项已变化时拒绝整次舍弃，未受影响的队列和远端记录原样保留。 */
internal fun Store.discardStartupConflicts(confirmed: JSONArray) = transaction {
    check(confirmed.length()>0 && canonical(confirmed)==canonical(startupConflicts())) { "待核对操作已变化，请重新查看" }
    val db = writableDatabase
    for (item in confirmed.objects()) {
        val kind = item.getString("kind"); val id = item.getString("id"); val operations = item.getJSONArray("operations")
        for (i in 0 until operations.length()) {
            val operation = operations.getString(i)
            check(db.delete("outbox","id=? AND EXISTS(SELECT 1 FROM startup_ops WHERE operation=outbox.id)",arrayOf(operation))==1) { "该操作已经发送或不存在" }
            db.delete("conflicts","json_extract(payload,'$.entity.version')=?",arrayOf(operation))
        }
        val snapshot = db.rawQuery("SELECT payload FROM startup_before WHERE kind=? AND id=?",arrayOf(kind,id)).use { rows ->
            check(rows.moveToFirst()) { "本机核对快照缺失，操作已保留" }; rows.getString(0)
        }
        val olderPending = DatabaseUtils.longForQuery(db,"SELECT EXISTS(SELECT 1 FROM outbox WHERE kind=? AND entity_id=?) OR EXISTS(SELECT 1 FROM sync_awaiting WHERE kind=? AND id=?)",arrayOf(kind,id,kind,id)) != 0L
        val authoritative = if (olderPending) null else remoteHeads(db,kind,id).maxByOrNull { head ->
            val deleted = head.getBoolean("deleted")
            (if (kind=="tag" && deleted) 16 else 0) + (if (deleted) 0 else 4) + (if (kind=="record" && head.isNull("ended")) 8 else 0)
        }
        val restored = authoritative?.let(::canonical) ?: snapshot
        if (restored=="null") db.delete("entities","kind=? AND id=?",arrayOf(kind,id))
        else check(db.insertWithOnConflict("entities",null,ContentValues().apply { put("kind",kind); put("id",id); put("payload",restored) },SQLiteDatabase.CONFLICT_REPLACE)!=-1L)
    }
    clearStartup(db)
}

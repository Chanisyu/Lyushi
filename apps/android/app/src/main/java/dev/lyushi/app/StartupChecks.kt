package dev.lyushi.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 开屏核对、旧队列隔离与层级标签使用专用 SQLite 库验证。 */
internal fun runStartupAndTagChecks(context: Context) {
    val database = "startup-review-check.sqlite"
    context.deleteDatabase(database)
    val pending = Store(context,database).use { store ->
        val book = store.addLedger("开屏验收")
        val sent = store.syncRequest().getJSONArray("operations")
        val op = sent.getJSONObject(0)
        fun deliver(seq: Int, kind: String, entity: JSONObject, accepted: JSONArray = JSONArray()) {
            val change = JSONObject().put("seq",seq).put("kind",kind).put("id",entity.getString("id")).put("heads",JSONArray().put(entity))
            val ack = JSONArray(accepted.objects().map { it.getString("id") })
            store.acceptSync(JSONObject().put("serverId","startup-server").put("cursor",seq).put("more",false).put("ack",ack).put("changes",JSONArray().put(change)),accepted)
        }
        deliver(1,"ledger",op.getJSONObject("entity"),sent)
        store.beginStartupReview()
        store.addLedger("不冲突的账本")
        store.start(book,"本机任务")
        check(store.pendingCount()==2L && store.syncRequest(true).getJSONArray("operations").length()==0 && store.syncRequest().getJSONArray("operations").length()==0)
        deliver(2,"record",JSONObject().put("id","remote-active").put("version","remote-version").put("revision",1)
            .put("deleted",false).put("ledgerId",book).put("task","服务器中的计时").put("started",1700000000000L).put("ended",JSONObject.NULL))
        val conflicts = store.startupConflicts()
        check(conflicts.length()==1 && conflicts.getJSONObject(0).getString("kind")=="record" && !store.completeStartupReview(false))
        conflicts
    }
    Store(context,database).use { store ->
        store.beginStartupReview()
        check(canonical(store.startupConflicts())==canonical(pending))
        store.discardStartupConflicts(pending)
        check(store.pendingCount()==1L && store.syncRequest().getJSONArray("operations").length()==1)
        check(store.entities("record").size==1 && store.active()?.getString("id")=="remote-active")
        // 同一远端记录的基线未变化时，点击时刻和正常未发操作都应放行。
        store.beginStartupReview()
        store.finish(1700000001000L, "remote-version", "remote-active")
        check(store.startupConflicts().length()==0 && store.completeStartupReview(false))
        check(store.syncRequest().getJSONArray("operations").length()==2 && store.entities("record").single().getLong("ended")==1700000001000L)
    }
    val tagDb = "hierarchical-tag-check.sqlite"
    val restoreDb = "hierarchical-tag-restore.sqlite"
    context.deleteDatabase(tagDb); context.deleteDatabase(restoreDb)
    Store(context,tagDb).use { tags ->
        val book=tags.addLedger("标签验收")
        tags.addTag("学习"); tags.addTag("项目")
        val group=tags.tagsIn().first { it.getString("name")=="学习" }.getString("id")
        tags.addTag("专业",group); tags.addTag("语言",group)
        val originalOrder=tags.tagsIn(group)
        tags.reorderTags(group,originalOrder.reversed())
        check(tags.tagsIn(group).first().getString("id")==originalOrder.last().getString("id"))
        check(runCatching { tags.reorderTags(group,originalOrder) }.isFailure)
        tags.start(book,"专业阅读","学习","专业")
        val active=checkNotNull(tags.active())
        tags.distract("喝水","",active.getLong("started")+1000,active.getString("version"))
        check(!segmentRecord(checkNotNull(tags.active()),1).has("childTag"))
        tags.finish(active.getLong("started")+2000)
        Store(context,restoreDb).use { restored ->
            restored.importBackup(tags.backup())
            check(restored.tagsIn(group).first().getString("id")==originalOrder.last().getString("id") && restored.entities("record").single().getString("childTag")=="专业")
        }
    }
}

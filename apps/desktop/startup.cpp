#include "store.h"
#include <QJsonDocument>
#include <QDir>
#include <QMap>
#include <QSet>
#include <QSqlError>
#include <QSqlQuery>
#include <algorithm>

namespace {
void run(QSqlQuery &query) { ensure(query.exec(),query.lastError().text()); }

QList<QJsonObject> heads(const QSqlDatabase &db, const QString &kind, const QString &id)
{
    QSqlQuery query(db);
    query.prepare("SELECT payload FROM sync_heads WHERE kind=? AND id=? ORDER BY version");
    query.addBindValue(kind); query.addBindValue(id); run(query);
    QList<QJsonObject> result;
    while (query.next()) result.append(QJsonDocument::fromJson(query.value(0).toByteArray()).object());
    return result;
}

QJsonObject content(QJsonObject entity)
{
    entity.remove("version"); entity.remove("revision"); return entity;
}

struct Candidate {
    QString kind, id;
    QJsonObject latest;
    QJsonArray operations;
    bool conflicting = false;
};
}

void Store::beginStartupReview()
{
    transaction([&] {
        QSqlQuery query(db);
        ensure(query.exec("INSERT OR IGNORE INTO sync_meta(key,value) VALUES('startupReview','1')"),query.lastError().text());
    });
}

bool Store::hasStartupReview() const
{
    QSqlQuery query(db);
    ensure(query.exec("SELECT 1 FROM sync_meta WHERE key='startupReview'"),query.lastError().text());
    return query.next();
}

/** 只读判断未上传版本。拉齐远端游标后调用；不同记录的并发启动也需要用户核对。 */
QJsonArray Store::startupConflicts() const
{
    QSqlQuery query(db);
    ensure(query.exec("SELECT kind,entity_id,payload,id,EXISTS(SELECT 1 FROM startup_ops WHERE operation=outbox.id) FROM outbox WHERE kind!='archive' AND EXISTS(SELECT 1 FROM startup_ops) ORDER BY rowid"),query.lastError().text());
    QMap<QString,QJsonArray> bases;
    QMap<QString,Candidate> candidates;
    QSet<QString> alreadyQueued;
    QMap<QString,bool> queuedDeletion;
    while (query.next()) {
        const auto kind = query.value(0).toString(), id = query.value(1).toString(), key = kind + ':' + id;
        const auto payload = QJsonDocument::fromJson(query.value(2).toByteArray()).object();
        const auto entity = payload["entity"].toObject();
        alreadyQueued.insert(query.value(3).toString());
        queuedDeletion[key] = entity["deleted"].toBool();
        if (!bases.contains(key)) bases[key] = payload["parents"].toArray();
        if (query.value(4).toBool()) {
            auto &candidate = candidates[key]; candidate.kind = kind; candidate.id = id;
            candidate.latest = entity; candidate.operations.append(query.value(3).toString());
        }
    }
    query.finish();
    if (candidates.isEmpty()) return {};
    QList<QJsonObject> remoteActive;
    if (std::any_of(candidates.cbegin(),candidates.cend(),[](const auto &candidate) { return candidate.kind == "record" && !candidate.latest["deleted"].toBool() && candidate.latest["ended"].isNull(); })) {
        ensure(query.exec("SELECT payload FROM sync_heads WHERE kind='record' AND json_extract(payload,'$.deleted')=0 AND json_extract(payload,'$.ended') IS NULL"),query.lastError().text());
        while (query.next()) remoteActive.append(QJsonDocument::fromJson(query.value(0).toByteArray()).object());
        query.finish();
    }
    for (auto it = candidates.begin(); it != candidates.end(); ++it) {
        auto &candidate = it.value();
        for (const auto &head : heads(db,candidate.kind,candidate.id))
            if (!bases[it.key()].contains(head["version"]) && !alreadyQueued.contains(head["version"].toString()) && content(head) != content(candidate.latest)) candidate.conflicting = true;
        if (candidate.latest["deleted"].toBool()) {
            // 远端在删除确认后新增子项时，应核对整次删除，避免只舍弃一半并隐藏服务器内容。
            if (candidate.kind == "ledger" || (candidate.kind == "tag" && !candidate.latest.contains("parentId"))) {
                const QString childKind = candidate.kind == "ledger" ? "record" : "tag";
                const QString field = candidate.kind == "ledger" ? "ledgerId" : "parentId";
                query.prepare("SELECT DISTINCT id FROM sync_heads WHERE kind=? AND json_extract(payload,?)=? AND json_extract(payload,'$.deleted')=0");
                query.addBindValue(childKind); query.addBindValue("$."+field); query.addBindValue(candidate.id); run(query);
                while (query.next()) if (!queuedDeletion.value(childKind+':'+query.value(0).toString())) candidate.conflicting = true;
                query.finish();
            }
            continue;
        }
        if (candidate.kind == "record") {
            for (const auto &head : heads(db,"ledger",candidate.latest["ledgerId"].toString())) if (head["deleted"].toBool()) candidate.conflicting = true;
            if (candidate.latest["ended"].isNull())
                for (const auto &active : remoteActive) if (active["id"].toString() != candidate.id) candidate.conflicting = true;
        } else if (candidate.kind == "tag" && candidate.latest.contains("parentId")) {
            for (const auto &head : heads(db,"tag",candidate.latest["parentId"].toString())) if (head["deleted"].toBool()) candidate.conflicting = true;
        }
    }
    auto parentKey = [](const Candidate &candidate) {
        return candidate.kind == "record" ? "ledger:" + candidate.latest["ledgerId"].toString()
            : candidate.kind == "tag" ? "tag:" + candidate.latest["parentId"].toString() : QString{};
    };
    QSet<QString> conflictedOrders;
    for (auto &candidate : candidates) if (candidate.conflicting) {
        const auto parent = candidates.find(parentKey(candidate));
        if (parent != candidates.end() && parent->latest["deleted"].toBool()) parent->conflicting = true;
        if (candidate.kind == "tag" && !candidate.latest["deleted"].toBool() && candidate.latest.contains("position")) conflictedOrders.insert(candidate.latest["parentId"].toString());
    }
    // 父子删除及同批同级排序作为整体核对，避免仅释放部分操作后留下不完整结果。
    for (auto &candidate : candidates) {
        const auto known = candidates.constFind(parentKey(candidate));
        if (known != candidates.cend() && known->conflicting) candidate.conflicting = true;
        if (candidate.kind == "tag" && !candidate.latest["deleted"].toBool() && candidate.latest.contains("position") && conflictedOrders.contains(candidate.latest["parentId"].toString())) candidate.conflicting = true;
    }
    QJsonArray result;
    for (const auto &candidate : candidates) if (candidate.conflicting) {
        const auto field = candidate.kind == "record" ? "task" : "name";
        result.append(QJsonObject{{"kind",candidate.kind},{"id",candidate.id},{"name",candidate.latest[field]},{"operations",candidate.operations}});
    }
    return result;
}

bool Store::completeStartupReview(bool keepConflicts)
{
    bool complete = false;
    transaction([&] {
        if (!keepConflicts && !startupConflicts().isEmpty()) return;
        QSqlQuery query(db);
        ensure(query.exec("DELETE FROM sync_meta WHERE key='startupReview'"),query.lastError().text());
        ensure(query.exec("DELETE FROM startup_ops"),query.lastError().text());
        ensure(query.exec("DELETE FROM startup_before"),query.lastError().text()); complete = true;
    });
    return complete;
}

/** 拒绝过期确认，仅移除本次核对中尚未发送的操作，并恢复对应实体。 */
void Store::discardStartupConflicts(const QJsonArray &confirmed)
{
    transaction([&] {
        ensure(!confirmed.isEmpty() && startupConflicts() == confirmed,QStringLiteral("待核对操作已变化，请重新查看"));
        QSqlQuery query(db);
        for (const auto &value : confirmed) {
            const auto conflict = value.toObject(); const auto kind = conflict["kind"].toString(), id = conflict["id"].toString();
            for (const auto &operation : conflict["operations"].toArray()) {
                query.prepare("DELETE FROM outbox WHERE id=? AND EXISTS(SELECT 1 FROM startup_ops WHERE operation=outbox.id)"); query.addBindValue(operation.toString()); run(query);
                ensure(query.numRowsAffected() == 1,QStringLiteral("该操作已经发送或不存在"));
                query.prepare("DELETE FROM conflicts WHERE json_extract(payload,'$.entity.version')=?"); query.addBindValue(operation.toString()); run(query);
            }
            query.prepare("SELECT payload FROM startup_before WHERE kind=? AND id=?"); query.addBindValue(kind); query.addBindValue(id); run(query);
            ensure(query.next(),QStringLiteral("本机核对快照缺失，操作已保留"));
            auto restored = QJsonDocument::fromJson(query.value(0).toByteArray()).object(); query.finish();
            query.prepare("SELECT EXISTS(SELECT 1 FROM outbox WHERE kind=? AND entity_id=?) OR EXISTS(SELECT 1 FROM sync_awaiting WHERE kind=? AND id=?)");
            query.addBindValue(kind); query.addBindValue(id); query.addBindValue(kind); query.addBindValue(id); run(query); query.next(); const bool olderPending = query.value(0).toBool(); query.finish();
            if (!olderPending) {
                int best = -1;
                for (const auto &head : heads(db,kind,id)) {
                    const bool deleted = head["deleted"].toBool();
                    const int rank = (kind == "tag" && deleted ? 16 : 0) + (deleted ? 0 : 4) + (kind == "record" && head["ended"].isNull() ? 8 : 0);
                    if (rank > best) { restored = head; best = rank; }
                }
            }
            if (restored.isEmpty()) {
                query.prepare("DELETE FROM entities WHERE kind=? AND id=?"); query.addBindValue(kind); query.addBindValue(id); run(query);
            } else {
                query.prepare("INSERT OR REPLACE INTO entities(kind,id,payload) VALUES(?,?,?)"); query.addBindValue(kind); query.addBindValue(id);
                query.addBindValue(QJsonDocument(restored).toJson(QJsonDocument::Compact)); run(query);
            }
        }
        ensure(query.exec("DELETE FROM sync_meta WHERE key='startupReview'"),query.lastError().text());
        ensure(query.exec("DELETE FROM startup_ops"),query.lastError().text());
        ensure(query.exec("DELETE FROM startup_before"),query.lastError().text());
    });
}

/** 隔离实库用相同同步投影验证开屏舍弃和标签备份，不访问网络或日常账户。 */
void startupAndTagsSelfTest(const QString &directory)
{
    const auto profile = QDir(directory).filePath("startup-review");
    QJsonArray pending;
    {
        Store store(profile);
        const auto book = store.addLedger(QStringLiteral("开屏验收"));
        const auto sent = store.syncRequest()["operations"].toArray();
        const auto op = sent.first().toObject();
        const QJsonObject ledgerChange{{"seq",1},{"kind","ledger"},{"id",book},{"heads",QJsonArray{op["entity"]}}};
        store.acceptSync({{"serverId","startup-server"},{"cursor",1},{"more",false},{"ack",QJsonArray{op["id"]}},{"changes",QJsonArray{ledgerChange}}},sent);
        store.beginStartupReview();
        store.addLedger(QStringLiteral("不冲突的账本"));
        store.start(book,QStringLiteral("本机任务"));
        ensure(store.pendingCount()==2 && store.syncRequest(true)["operations"].toArray().isEmpty() && store.syncRequest()["operations"].toArray().isEmpty(),"startup operation was uploadable");
        const QJsonObject remote{{"id","remote-active"},{"version","remote-version"},{"revision",1},{"deleted",false},{"ledgerId",book},{"task",QStringLiteral("服务器中的计时")},{"started",1700000000000LL},{"ended",QJsonValue::Null}};
        const QJsonObject recordChange{{"seq",2},{"kind","record"},{"id","remote-active"},{"heads",QJsonArray{remote}}};
        store.acceptSync({{"serverId","startup-server"},{"cursor",2},{"more",false},{"ack",QJsonArray{}},{"changes",QJsonArray{recordChange}}},{});
        pending=store.startupConflicts();
        ensure(pending.size()==1 && pending.first().toObject()["kind"]=="record" && !store.completeStartupReview(false),"simultaneous startup timer did not require review");
    }
    {
        Store store(profile); store.beginStartupReview();
        ensure(store.startupConflicts()==pending,"startup review lost across process reopen");
        store.discardStartupConflicts(pending);
        ensure(store.pendingCount()==1 && store.syncRequest()["operations"].toArray().size()==1 && store.entities("record").size()==1 && store.active()["id"]=="remote-active","discard removed unrelated work or server timer");
        // 无冲突的结束操作在核对后放行，并保留原点击时间。
        store.beginStartupReview(); store.finish(1700000001000LL,"remote-version");
        ensure(store.startupConflicts().isEmpty() && store.completeStartupReview(false),"unchanged base required review");
        ensure(store.syncRequest()["operations"].toArray().size()==2 && store.entities("record").first().toObject()["ended"].toInteger()==1700000001000LL,"startup lost original operation timestamp");
    }
    Store tags(QDir(directory).filePath("two-level-tags"));
    const auto book=tags.addLedger(QStringLiteral("标签验收"));
    tags.addTag(QStringLiteral("学习")); tags.addTag(QStringLiteral("项目"));
    const auto roots=tags.tagsIn();
    const auto study=std::find_if(roots.cbegin(),roots.cend(),[](const auto &tag){return tag["name"]==QStringLiteral("学习");});
    const auto group=(*study)["id"].toString();
    tags.addTag(QStringLiteral("专业"),group); tags.addTag(QStringLiteral("语言"),group);
    const auto originalOrder=tags.tagsIn(group); auto revised=originalOrder; std::reverse(revised.begin(),revised.end());
    tags.reorderTags(group,revised);
    ensure(tags.tagsIn(group).first()["id"]==revised.first()["id"],"sibling order did not persist");
    bool rejected=false;
    try { tags.reorderTags(group,originalOrder); } catch (const std::exception &) { rejected=true; }
    ensure(rejected,"stale sibling order was accepted");
    tags.start(book,QStringLiteral("专业阅读"),QStringLiteral("学习"),QStringLiteral("专业"));
    tags.distract(QStringLiteral("喝水"),{},tags.active()["started"].toInteger()+1000,tags.active()["version"].toString());
    ensure(!segmentRecord(tags.active(),1).contains("childTag"),"distraction inherited root child tag");
    tags.finish(tags.active()["started"].toInteger()+2000);
    Store restored(QDir(directory).filePath("two-level-restore")); restored.importBackup(tags.backup());
    ensure(restored.tagsIn(group).first()["id"]==revised.first()["id"] && restored.entities("record").first().toObject()["childTag"]==QStringLiteral("专业"),"hierarchical backup lost order or snapshot");
}

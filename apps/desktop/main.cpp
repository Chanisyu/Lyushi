/**
 * 桌面入口：日常记录只占一个小窗口；账本管理、历史和文件操作集中在非记录页面。
 * 计时刷新只读数据，不每秒写盘；关闭窗口不会隐式结束活动。
 */
#include "store.h"
#include "vault.h"
#include "syncclient.h"
#include "profiles.h"
#include "ui-language.h"
#include "waterui.h"
#include "desktop-session.h"
#include <QtWidgets>
#include <QJsonDocument>
#include <QSaveFile>
#include <QTimeZone>
#include <QSslSocket>
#include <QUuid>
#include <QPointer>
#include <QCryptographicHash>
#include <QDropEvent>
#include <QDesktopServices>
#include <QScopedValueRollback>
#include <algorithm>

/** 固定北京时间；时长独立按总小时数显示，超过一天也不会回绕。 */
static QTimeZone beijing() { return QTimeZone::fromSecondsAheadOfUtc(28800); }
static QString dateText(qint64 ms) { return QDateTime::fromMSecsSinceEpoch(ms, beijing()).toString("yyyy-MM-dd HH:mm:ss"); }
static QString durationText(qint64 ms)
{
    qint64 s = qMax<qint64>(0, ms / 1000);
    return QString("%1:%2:%3").arg(s / 3600, 2, 10, QChar('0')).arg(s / 60 % 60, 2, 10, QChar('0')).arg(s % 60, 2, 10, QChar('0'));
}
/** 写完临时文件后再替换目标，失败保留原文件，不把半份备份当作成功。 */
static void writeFile(const QString &path, const QByteArray &bytes)
{
    QSaveFile file(path); ensure(file.open(QIODevice::WriteOnly), file.errorString());
    ensure(file.write(bytes) == bytes.size() && file.commit(), file.errorString());
}
/** 统一提示保存或校验错误；回调失败时页面维持原有数据库状态。 */
static void safely(QWidget *owner, const std::function<void()> &action)
{
    try { action(); } catch (const std::exception &error) { QMessageBox::warning(owner, QStringLiteral("操作未完成"), QString::fromUtf8(error.what())); }
}

/** 远端开始计时时，连同嵌套的编辑和账本窗口一起关闭，防止只关掉最上层表单。 */
static void closeManagementDialogs(QWidget *owner)
{
    // 独立窗口不保证被 isAncestorOf 或 activeModalWidget 识别，使用 QObject 归属树。
    QList<QPointer<QDialog>> dialogs;
    for (auto *dialog : owner->findChildren<QDialog *>()) dialogs.append(dialog);
    for (auto it = dialogs.crbegin(); it != dialogs.crend(); ++it) {
        if (!*it || !(*it)->isVisible() || (*it)->property("activeMetadataDraft").toBool()) continue;
        // 饮水窗口及其子表单不属于受计时锁定的账本管理页面。
        bool water = false;
        for (QObject *parent = it->data(); parent; parent = parent->parent()) if (parent->property("waterIndependent").toBool()) { water = true; break; }
        if (!water) (*it)->reject();
    }
}
/** 使用系统色彩提示切换三种模式，避免把本机外观同步给其他设备。 */
static void applyTheme()
{
    const int theme = QSettings().value("theme", 0).toInt();
    qApp->styleHints()->setColorScheme(theme == 1 ? Qt::ColorScheme::Light : theme == 2 ? Qt::ColorScheme::Dark : Qt::ColorScheme::Unknown);
}

static void activeEditorSelfTest(Store &store);
/** 只在鼠标或触控放下并实际完成内部移动后通知管理表单保存。 */
class TagDragList : public QListWidget {
public:
    std::function<void()> reordered;
protected:
    void dropEvent(QDropEvent *event) override {
        const auto order = [this] {
            QStringList ids;
            for (int i = 0; i < count(); ++i) ids.append(item(i)->data(Qt::UserRole).toMap().value("id").toString());
            return ids;
        };
        const auto before = order();
        QListWidget::dropEvent(event);
        // 以真实行顺序为准，等 Qt 结束拖放再重建列表，以免移除本次拖动仍引用的行。
        if (before != order()) QTimer::singleShot(0,this,[this] { if (reordered) reordered(); });
    }
};
class Window : public QWidget {
    friend void activeEditorSelfTest(Store &store);
    Store &store;
    SyncClient sync;
    QComboBox *ledgers, *tags;
    QPushButton *manageTagsButton, *editActiveButton;
    QLineEdit *task;
    QLabel *clock, *elapsed, *status;
    QPushButton *action, *details, *add, *distractionButton, *finishAllButton;
    QLabel *focusHint;
    QString selected;
    QString actionRecordAtPress, actionVersionAtPress;
    QUrl openConflictPage;
    QString conflictProfile;
    bool displayingStartupReview = false;

    /** 托盘期间冲突留在本地。恢复窗口后再显示需要用户选择的对话框。 */
    void showEvent(QShowEvent *event) override
    {
        QWidget::showEvent(event);
        QTimer::singleShot(0,this,[this] {
            if (isVisible() && !isMinimized()) safely(this,[this] { showStartupReview(); });
        });
    }

    /** 默认 Caddy 前缀映射到独立后台。通用代理可在同步前缀自身提供内嵌后台。 */
    QUrl conflictPage() const
    {
        QUrl url(accountServer(accountProfile())); auto path = url.path();
        while (path.endsWith('/')) path.chop(1);
        if (path.endsWith("/lyushi-api")) { path.chop(11); path += "/lyushi"; }
        url.setPath(path + "/"); url.setFragment("conflicts");
        return url;
    }

    /** 弹窗由用户选择处理路径。网页选项先确认本机操作上传成功再打开后台。 */
    void showStartupReview()
    {
        if (!sync.reviewPending() || displayingStartupReview) return;
        QScopedValueRollback<bool> guard(displayingStartupReview,true);
        const auto pending = store.startupConflicts();
        if (pending.isEmpty()) { sync.finishStartupReview(pending,false); return; }
        QStringList names;
        for (qsizetype i = 0; i < qMin<qsizetype>(pending.size(),8); ++i) names.append(pending[i].toObject()["name"].toString().left(120));
        if (pending.size() > names.size()) names.append(QStringLiteral("另有 %1 项").arg(pending.size()-names.size()));
        QMessageBox dialog(this); dialog.setWindowTitle(QStringLiteral("首同步冲突")); dialog.setTextFormat(Qt::PlainText);
        dialog.setText(QStringLiteral("以下本机操作与服务器状态冲突：\n%1").arg(names.join('\n')));
        dialog.setInformativeText(QStringLiteral("网页核对会先保留并上传本机操作。舍弃只移除这批尚未发出的冲突操作。"));
        auto *web = dialog.addButton(QStringLiteral("保留并在网页处理"),QMessageBox::AcceptRole);
        auto *discard = dialog.addButton(QStringLiteral("舍弃冲突操作"),QMessageBox::DestructiveRole);
        dialog.addButton(QStringLiteral("稍后"),QMessageBox::RejectRole); dialog.exec();
        if (dialog.clickedButton() == web) {
            const auto url = conflictPage();
            sync.finishStartupReview(pending,false); openConflictPage = url; conflictProfile = accountProfile();
        } else if (dialog.clickedButton() == discard) {
            sync.finishStartupReview(pending,true);
        }
    }

    /** 一级项沿用原始字符串，二级项保存两个独立值，名称中可正常包含分隔符。 */
    static QVariant tagValue(const QString &primary, const QString &child)
    { return child.isEmpty() ? QVariant(primary) : QVariant(QStringList{primary, child}); }
    static QString selectedPrimary(const QComboBox *choice)
    { const auto list = choice->currentData().toStringList(); return list.isEmpty() ? choice->currentData().toString() : list.first(); }
    static QString selectedChild(const QComboBox *choice)
    { const auto list = choice->currentData().toStringList(); return list.size() == 2 ? list.last() : QString{}; }
    void fillTags(QComboBox *choice, const QString &selectedTag, const QString &childTag = {})
    {
        QSignalBlocker blocker(choice); choice->clear(); choice->addItem(QStringLiteral("无标签"), QStringLiteral(""));
        for (const auto &root : store.tagsIn()) {
            const auto name = root["name"].toString();
            if (choice->findData(name) == -1) choice->addItem(name, name);
            for (const auto &child : store.tagsIn(root["id"].toString())) {
                const auto entry = child["name"].toString(); const auto key = tagValue(name, entry);
                if (choice->findData(key) == -1) choice->addItem(QStringLiteral("　%1 › %2").arg(name, entry), key);
            }
        }
        const auto target = tagValue(selectedTag, childTag);
        if (!selectedTag.isEmpty() && choice->findData(target) == -1)
            choice->addItem(displayTaskTag({{"tag",selectedTag},{"childTag",childTag}}) + QStringLiteral("（已删除）"), target);
        choice->setCurrentIndex(qMax(0, choice->findData(target)));
    }
    /** 管理表单只显示当前级，一次拖动作为同级列表更新，不改变父子关系。 */
    void manageTags()
    {
        QDialog dialog(this); dialog.setWindowTitle(QStringLiteral("管理标签")); dialog.resize(440, 380);
        QVBoxLayout form(&dialog); auto *help = new QLabel(QStringLiteral("按住标签后拖动，同级内保存顺序。")); form.addWidget(help);
        QComboBox groups; form.addWidget(&groups);
        TagDragList list; list.setDragDropMode(QAbstractItemView::InternalMove); list.setDefaultDropAction(Qt::MoveAction); form.addWidget(&list);
        auto drawList = [&] {
            list.clear();
            for (const auto &tag : store.tagsIn(groups.currentData().toString())) {
                auto *item = new QListWidgetItem(tag["name"].toString(), &list);
                item->setData(Qt::UserRole, tag.toVariantMap());
                item->setFlags(item->flags() & ~Qt::ItemIsDropEnabled);
            }
        };
        auto rebuild = [&] {
            const auto current = groups.currentData();
            QSignalBlocker blocker(&groups); groups.clear(); groups.addItem(QStringLiteral("一级标签"), QStringLiteral(""));
            for (const auto &root : store.tagsIn()) groups.addItem(root["name"].toString() + QStringLiteral("的二级标签"), root["id"].toString());
            groups.setCurrentIndex(qMax(0, groups.findData(current))); drawList();
        };
        connect(&groups,&QComboBox::currentIndexChanged,&dialog,[&] { drawList(); });
        list.reordered = [&] {
            safely(&dialog,[&] {
                QList<QJsonObject> ordered;
                for (int i = 0; i < list.count(); ++i) ordered.append(QJsonObject::fromVariantMap(list.item(i)->data(Qt::UserRole).toMap()));
                store.reorderTags(groups.currentData().toString(), ordered); reload(); sync.request();
            });
            rebuild();
        };
        QDialogButtonBox actions; form.addWidget(&actions);
        const auto addTag = actions.addButton(QStringLiteral("新增"), QDialogButtonBox::ActionRole);
        const auto deleteTag = actions.addButton(QStringLiteral("删除所选"), QDialogButtonBox::ActionRole);
        actions.addButton(QStringLiteral("关闭"), QDialogButtonBox::RejectRole);
        connect(&actions,&QDialogButtonBox::rejected,&dialog,&QDialog::reject);
        connect(addTag,&QPushButton::clicked,&dialog,[&] { safely(&dialog,[&] {
            const auto parent = groups.currentData().toString(); bool accepted;
            const auto name = QInputDialog::getText(&dialog, parent.isEmpty() ? QStringLiteral("新增一级标签") : QStringLiteral("新增二级标签"), QStringLiteral("标签名称（最多 200 字）"), QLineEdit::Normal, {}, &accepted);
            if (accepted) { store.addTag(name, parent); rebuild(); reload(); sync.request(); }
        }); });
        connect(deleteTag,&QPushButton::clicked,&dialog,[&] { safely(&dialog,[&] {
            auto *item = list.currentItem(); if (!item) return;
            const auto tag = QJsonObject::fromVariantMap(item->data(Qt::UserRole).toMap());
            const auto message = tag.contains("parentId") ? QStringLiteral("删除此二级标签？历史记录将保留名称。") : QStringLiteral("删除此一级标签及其下的二级候选？历史记录将保留名称。");
            if (QMessageBox::question(&dialog,QStringLiteral("删除标签"),message) == QMessageBox::Yes) {
                store.deleteTagById(tag["id"].toString(), tag["version"].toString()); rebuild(); reload(); sync.request();
            }
        }); });
        rebuild(); dialog.exec();
    }
    /** 刷新时保留固定账本编号；同名账本不会因名字相同而混在一起。 */
    void reload()
    {
        const auto current = store.active();
        if (!current.isEmpty()) selected = current["ledgerId"].toString();
        QSignalBlocker blocker(ledgers); ledgers->clear();
        for (const auto &value : store.entities("ledger")) {
            const auto ledger = value.toObject(); ledgers->addItem(ledger["name"].toString(), ledger["id"].toString());
        }
        int index = ledgers->findData(selected); if (index < 0) index = ledgers->count() ? 0 : -1;
        ledgers->setCurrentIndex(index); selected = ledgers->currentData().toString();
        QSettings().setValue("ledger", selected);
        const auto visible = isDistracted(current) ? taskSegments(current).last().toObject() : current;
        const auto tag = current.isEmpty() ? selectedPrimary(tags) : visible["tag"].toString();
        const auto childTag = current.isEmpty() ? selectedChild(tags) : visible["childTag"].toString();
        // 普通新任务不保留被另一设备删除的候选；进行中记录继续展示其历史快照。
        if (!current.isEmpty() || store.canUseTag(tag,childTag)) fillTags(tags,tag,childTag);
        else fillTags(tags,store.canUseTag(tag,{}) ? tag : QString{});
        refresh();
    }
    /** 回调从开始时间重新计算；操作系统暂停回调不会累积丢秒。 */
    void refresh()
    {
        const qint64 now = QDateTime::currentMSecsSinceEpoch();
        clock->setText(dateText(now) + QStringLiteral(" · 北京时间"));
        const auto current = store.active(); const bool running = !current.isEmpty();
        ledgers->setEnabled(!running); details->setEnabled(!running && !selected.isEmpty()); add->setEnabled(!running);
        tags->setEnabled(!running); manageTagsButton->setEnabled(!running);
        task->setEnabled(!running); action->setEnabled(running || !selected.isEmpty());
        editActiveButton->setVisible(running);
        const bool distracted = isDistracted(current);
        action->setText(distracted ? QStringLiteral("结束分心并继续") : running ? QStringLiteral("结束记录") : QStringLiteral("开始记录"));
        distractionButton->setVisible(running && !distracted); finishAllButton->setVisible(distracted);
        focusHint->setText(distracted ? QStringLiteral("分心中 · 待恢复：%1").arg(current["task"].toString()) : running ? QStringLiteral("原任务累计有效时长") : QString{});
        const auto visible = running ? segmentRecord(current, taskSegments(current).size()-1) : QJsonObject{};
        if (running) task->setText(visible["task"].toString());
        elapsed->setText(running ? durationText(distracted ? now - visible["started"].toInteger() : focusDuration(current, now)) : "00:00:00");
        status->setText(running && now < visible["started"].toInteger() ? QStringLiteral("设备时间早于开始时间，请核对系统时间") :
            sync.status + (store.hasConflicts() ? QStringLiteral(" · 已保留冲突版本") : ""));
    }
    /**
     * 草稿使用独立表单，计时刷新只更新主页面，不触碰输入。
     * 远端变化仅显示过期提示，保留草稿；保存继续使用打开时的编号和版本。
     */
    void editActive()
    {
        const auto current = store.active(); ensure(!current.isEmpty(), QStringLiteral("没有进行中的记录"));
        const auto display = segmentRecord(current, taskSegments(current).size()-1);
        QDialog dialog(this); dialog.setObjectName("activeMetadataEditor"); dialog.setProperty("activeMetadataDraft", true);
        dialog.setWindowTitle(isDistracted(current) ? QStringLiteral("修改当前分心") : QStringLiteral("修改当前事项"));
        QFormLayout form(&dialog); QPlainTextEdit text(display["task"].toString()); text.setObjectName("activeTaskDraft"); text.setMinimumWidth(330);
        QComboBox choice; fillTags(&choice, display["tag"].toString(), display["childTag"].toString()); choice.setObjectName("activeTagDraft");
        QLabel hint(isDistracted(current) ? QStringLiteral("仅修改当前分心，原任务和先前分心保持原样。计时继续。") : QStringLiteral("名称与标签应用于本次任务的全部专注区间。计时继续。")); hint.setWordWrap(true);
        form.addRow(&hint); form.addRow(QStringLiteral("事项"), &text); form.addRow(QStringLiteral("标签"), &choice);
        QDialogButtonBox buttons; auto *save = buttons.addButton(QStringLiteral("保存"), QDialogButtonBox::AcceptRole);
        buttons.addButton(QStringLiteral("取消"), QDialogButtonBox::RejectRole); form.addRow(&buttons);
        // 不能把远端状态变化解释为自动取消；用户仍能复制草稿并核对主页面。
        auto checkState = [&] { const auto latest = store.active(); if (latest["id"] != current["id"] || latest["version"] != current["version"]) {
            hint.setText(QStringLiteral("任务状态已更新，输入已保留。请核对主页面，取消后重新打开修改。")); save->setEnabled(false);
        } };
        QTimer monitor; connect(&monitor, &QTimer::timeout, &dialog, checkState); monitor.start(250);
        connect(&buttons, &QDialogButtonBox::rejected, &dialog, &QDialog::reject);
        connect(&buttons, &QDialogButtonBox::accepted, &dialog, [&] { safely(&dialog, [&] {
            store.editActiveMetadata(current["id"].toString(), current["version"].toString(), text.toPlainText(), selectedPrimary(&choice), selectedChild(&choice)); dialog.accept();
        }); });
        if (dialog.exec() == QDialog::Accepted) { reload(); sync.request(); }
    }
    /** 新建和修改共用毫秒精度的北京时间表单，避免只改文字时截断区间边界；保存校验在存储层再次执行。 */
    void edit(QWidget *owner, const QString &ledgerId, const QJsonObject &record = {}, int segment = -1)
    {
        QDialog dialog(owner); dialog.setWindowTitle(record.isEmpty() ? QStringLiteral("补记") : QStringLiteral("修改记录"));
        const auto display = segment < 0 ? record : segmentRecord(record, segment);
        QFormLayout layout(&dialog); QPlainTextEdit text(display["task"].toString()); text.setMinimumWidth(330);
        QComboBox tagChoice; fillTags(&tagChoice, display["tag"].toString(), display["childTag"].toString());
        layout.addRow(QStringLiteral("标签"), &tagChoice);
        QDateTimeEdit begin, end;
        for (auto *input : {&begin, &end}) { input->setTimeZone(beijing()); input->setDisplayFormat("yyyy-MM-dd HH:mm:ss.zzz"); input->setCalendarPopup(true); }
        const qint64 now = QDateTime::currentMSecsSinceEpoch();
        begin.setDateTime(QDateTime::fromMSecsSinceEpoch(record.isEmpty() ? now - 60000 : display["started"].toInteger(), beijing()));
        end.setDateTime(QDateTime::fromMSecsSinceEpoch(record.isEmpty() ? now : display["ended"].toInteger(), beijing()));
        if (segment < 0 && record.contains("segments")) { begin.setEnabled(false); end.setEnabled(false); layout.addRow(new QLabel(QStringLiteral("起止时间请在分段明细中修改；事项与标签应用到全部专注区间。"))); }
        layout.addRow(QStringLiteral("事项"), &text); layout.addRow(QStringLiteral("开始（北京时间）"), &begin); layout.addRow(QStringLiteral("结束（北京时间）"), &end);
        QDialogButtonBox buttons(QDialogButtonBox::Save | QDialogButtonBox::Cancel); layout.addRow(&buttons);
        connect(&buttons, &QDialogButtonBox::rejected, &dialog, &QDialog::reject);
        connect(&buttons, &QDialogButtonBox::accepted, &dialog, [&] { safely(&dialog, [&] {
            if (segment >= 0) store.editSegment(record["id"].toString(), segment, text.toPlainText(), selectedPrimary(&tagChoice), begin.dateTime().toMSecsSinceEpoch(), end.dateTime().toMSecsSinceEpoch(), record["version"].toString(), selectedChild(&tagChoice));
            // 表单使用所属明细的账本编号；同步刷新后的主窗口选项不能作为写入目标。
            else store.editRecord(record["id"].toString(), ledgerId, text.toPlainText(), begin.dateTime().toMSecsSinceEpoch(), end.dateTime().toMSecsSinceEpoch(), record["version"].toString(), selectedPrimary(&tagChoice), selectedChild(&tagChoice)); dialog.accept(); }); });
        dialog.exec();
    }
    /** 展开主任务的时间区间，不额外插入汇总行参与时长统计。 */
    void showSegments(QWidget *owner, const QString &id)
    {
        QDialog dialog(owner); dialog.setWindowTitle(QStringLiteral("分段明细")); dialog.resize(820, 460);
        QVBoxLayout layout(&dialog); QTableWidget table; table.setColumnCount(6);
        table.setHorizontalHeaderLabels({QStringLiteral("类型"),QStringLiteral("事项"),QStringLiteral("开始"),QStringLiteral("结束"),QStringLiteral("时长"),QStringLiteral("标签")});
        table.setSelectionBehavior(QAbstractItemView::SelectRows); table.setSelectionMode(QAbstractItemView::SingleSelection); table.setEditTriggers(QAbstractItemView::NoEditTriggers); layout.addWidget(&table);
        QJsonObject current;
        auto fill = [&] { for (const auto &entry : store.entities("record")) if (entry.toObject()["id"].toString() == id) current = entry.toObject();
            table.setRowCount(taskSegments(current).size());
            for (int i=0; i<table.rowCount(); ++i) { const auto part = segmentRecord(current,i);
                const QStringList values{taskSegments(current)[i].toObject()["kind"] == "focus" ? QStringLiteral("专注") : QStringLiteral("分心"),part["task"].toString(),dateText(part["started"].toInteger()),dateText(part["ended"].toInteger()),durationText(part["ended"].toInteger()-part["started"].toInteger()),displayTaskTag(part)};
                for (int c=0;c<values.size();++c) table.setItem(i,c,new QTableWidgetItem(values[c]));
            } table.resizeColumnsToContents(); };
        QPushButton modify(QStringLiteral("修改所选区间")); layout.addWidget(&modify);
        connect(&modify,&QPushButton::clicked,&dialog,[&] { safely(&dialog,[&] { ensure(table.currentRow()>=0,QStringLiteral("请先选择区间")); edit(&dialog,current["ledgerId"].toString(),current,table.currentRow()); fill(); }); });
        fill(); dialog.exec();
    }
    /** 冲突中的原始版本以只读方式展示，第一版不擅自决定用哪一方覆盖。 */
    void showConflicts(QWidget *owner)
    {
        ensure(store.active().isEmpty(), QStringLiteral("请先结束记录再查看冲突版本"));
        QDialog dialog(owner); dialog.setWindowTitle(QStringLiteral("保留的不同版本")); dialog.resize(620, 440);
        QVBoxLayout layout(&dialog); QLabel note(QStringLiteral("联网或导入时发现的不同内容已保留。这里是存档，查看不会重新开始计时；JSON 备份也包含这些内容。")); note.setWordWrap(true); layout.addWidget(&note);
        QMap<QString,QString> names; for (const auto &entry : store.entities("ledger", true)) { const auto book = entry.toObject(); names[book["id"].toString()] = book["name"].toString(); }
        QStringList lines; int count = 0;
        for (const auto &entry : store.conflicts()) {
            const auto content = entry.toObject(), entity = content["entity"].toObject();
            lines << QStringLiteral("版本 %1%2").arg(++count).arg(entity["deleted"].toBool() ? QStringLiteral(" · 删除状态，原内容仍保留") : QString{});
            if ((content["kind"].toString() == "ledger" || content["kind"].toString() == "tag")) lines << QStringLiteral("名称：%1").arg(entity["name"].toString());
            else lines << entity["task"].toString() << QStringLiteral("标签：%1").arg(displayTaskTag(entity)) << QStringLiteral("账本：%1").arg(names.value(entity["ledgerId"].toString(), QStringLiteral("已删除或未知账本")))
                << QStringLiteral("开始：%1").arg(dateText(entity["started"].toInteger())) << (entity["ended"].isNull() ? QStringLiteral("结束：此版本尚未结束（存档）") : QStringLiteral("结束：%1").arg(dateText(entity["ended"].toInteger())));
            // 冲突分支完整展示其区间，不将不同分支的时长合并到当前任务。
            if (entity.contains("segments")) for (int i=0; i<taskSegments(entity).size(); ++i) { const auto part = segmentRecord(entity,i);
                lines << QStringLiteral("%1 · %2 · %3 → %4 · 标签：%5").arg(taskSegments(entity)[i].toObject()["kind"] == "focus" ? QStringLiteral("专注") : QStringLiteral("分心"),part["task"].toString(),dateText(part["started"].toInteger()),part["ended"].isNull() ? QStringLiteral("尚未结束（存档）") : dateText(part["ended"].toInteger()),displayTaskTag(part)); }
            lines << "";
        }
        QPlainTextEdit text; text.setReadOnly(true); text.setPlainText(lines.isEmpty() ? QStringLiteral("没有保留的冲突。") : lines.join('\n')); layout.addWidget(&text);
        QDialogButtonBox buttons(QDialogButtonBox::Close); layout.addWidget(&buttons); connect(&buttons, &QDialogButtonBox::rejected, &dialog, &QDialog::reject); dialog.exec();
    }
    /** 文件入口只在非记录时开放；读取有体积上限，导入前确认范围与保留规则。 */
    void fileAction(QWidget *owner, int mode, const QString &ledgerId = {})
    {
        ensure(store.active().isEmpty(), QStringLiteral("请先结束记录"));
        if (mode == 0) {
            const auto path = QFileDialog::getOpenFileName(owner, QStringLiteral("导入 JSON 备份"), {}, "JSON (*.json)"); if (path.isEmpty()) return;
            QFile file(path); ensure(file.open(QIODevice::ReadOnly), file.errorString()); ensure(file.size() <= 32 * 1024 * 1024, QStringLiteral("文件超过 32 MiB，请分批处理"));
            QJsonParseError error; const auto document = QJsonDocument::fromJson(file.readAll(), &error);
            ensure(error.error == QJsonParseError::NoError && document.isObject(), QStringLiteral("不是有效 JSON 备份"));
            if (QMessageBox::question(owner, QStringLiteral("合并导入"), QStringLiteral("将合并文件中的账本和记录。相同内容去重，不同版本另存为冲突，不覆盖本机。继续？")) != QMessageBox::Yes) return;
            const auto result = store.importBackup(document.object());
            QMessageBox::information(owner, QStringLiteral("导入完成"), QStringLiteral("新增 %1，重复 %2，另存冲突 %3。")
                .arg(result["added"].toInt()).arg(result["duplicate"].toInt()).arg(result["conflicts"].toInt()));
        } else {
            const bool json = mode == 1;
            // 单账本模式须有明确编号，不能把缺失编号解释为导出全部账本。
            if (mode == 2) {
                ensure(!ledgerId.isEmpty(), QStringLiteral("请重新选择导出的账本"));
                store.liveLedger(ledgerId);
            }
            const auto path = QFileDialog::getSaveFileName(owner, QStringLiteral("导出"), json ? "柳时备份.json" : "时间记录.csv", json ? "JSON (*.json)" : "CSV (*.csv)"); if (path.isEmpty()) return;
            writeFile(path, json ? QJsonDocument(store.backup()).toJson() : store.csv(mode == 2 ? ledgerId : QString{}).toUtf8());
            QMessageBox::information(owner, QStringLiteral("导出完成"), QStringLiteral("文件已保存。"));
        }
    }
    /** 账本页面的表格严格按账本编号筛选，删除与改名均再次向存储层校验。 */
    void showDetails()
    {
        if (!store.active().isEmpty()) return;
        // 明细生命周期固定账本编号；模态窗口的事件循环内，后台同步仍可能重选主窗口账本。
        const auto ledgerId = selected;
        QDialog dialog(this); dialog.resize(780, 540); QVBoxLayout layout(&dialog);
        QTableWidget table; table.setColumnCount(5); table.setHorizontalHeaderLabels({QStringLiteral("事项"), QStringLiteral("开始"), QStringLiteral("结束"), QStringLiteral("有效时长"), QStringLiteral("标签")});
        table.setSelectionBehavior(QAbstractItemView::SelectRows); table.setSelectionMode(QAbstractItemView::SingleSelection); table.setEditTriggers(QAbstractItemView::NoEditTriggers);
        table.horizontalHeader()->setSectionResizeMode(QHeaderView::ResizeToContents); table.horizontalHeader()->setSectionResizeMode(0, QHeaderView::Stretch); layout.addWidget(&table);
        QJsonArray records;
        auto fill = [&] {
            dialog.setWindowTitle(store.liveLedger(ledgerId)["name"].toString());
            records = {}; QList<QJsonObject> sorted;
            for (const auto &value : store.entities("record")) if (value.toObject()["ledgerId"].toString() == ledgerId) sorted.append(value.toObject());
            std::sort(sorted.begin(), sorted.end(), [](const auto &a, const auto &b) { return a["started"].toInteger() > b["started"].toInteger(); });
            table.setRowCount(sorted.size()); int row = 0;
            for (const auto &record : sorted) { records.append(record);
                const QStringList columns{record["task"].toString(), dateText(record["started"].toInteger()), dateText(record["ended"].toInteger()), durationText(focusDuration(record, record["ended"].toInteger())), displayTaskTag(record)};
                for (int c = 0; c < columns.size(); ++c) table.setItem(row, c, new QTableWidgetItem(columns[c])); ++row; }
        };
        auto chosen = [&] { ensure(table.currentRow() >= 0, QStringLiteral("请先选择一条记录")); return records.at(table.currentRow()).toObject(); };
        auto *row = new QHBoxLayout; layout.addLayout(row);
        auto button = [&](const QString &text, const std::function<void()> &callback) { auto *b = new QPushButton(text); row->addWidget(b); connect(b, &QPushButton::clicked, &dialog, [&, callback] { safely(&dialog, callback); }); };
        button(QStringLiteral("补记"), [&] { store.liveLedger(ledgerId); edit(&dialog,ledgerId); fill(); });
        button(QStringLiteral("查看分段"), [&] { showSegments(&dialog, chosen()["id"].toString()); fill(); });
        button(QStringLiteral("修改"), [&] { edit(&dialog, ledgerId, chosen()); fill(); });
        button(QStringLiteral("删除记录"), [&] { const auto record = chosen(); if (QMessageBox::question(&dialog, QStringLiteral("删除记录"), record["task"].toString() + QStringLiteral("\n确认删除整个任务及全部专注、分心区间？")) == QMessageBox::Yes) { store.deleteRecord(record["id"].toString()); fill(); } });
        button(QStringLiteral("改名"), [&] {
            const auto ledger = store.liveLedger(ledgerId); bool ok;
            const auto name = QInputDialog::getText(&dialog, QStringLiteral("账本改名"), QStringLiteral("账本名称"), QLineEdit::Normal, ledger["name"].toString(), &ok);
            if (ok) { store.renameLedger(ledgerId, name, ledger["version"].toString()); reload(); fill(); }
        });
        button(QStringLiteral("删除账本"), [&] {
            const auto ledger = store.liveLedger(ledgerId); bool ok; const auto name = ledger["name"].toString();
            const auto answer = QInputDialog::getText(&dialog, QStringLiteral("删除整个账本"), QStringLiteral("将删除该账本及其全部记录。输入账本名“%1”确认：").arg(name), QLineEdit::Normal, {}, &ok);
            if (ok) {
                ensure(answer == name, QStringLiteral("名称不一致，未删除"));
                store.deleteLedger(ledgerId, ledger["version"].toString()); dialog.accept();
            }
        });
        auto *files = new QHBoxLayout; layout.addLayout(files); row = files;
        button(QStringLiteral("导入 JSON"), [&] { fileAction(&dialog, 0); reload(); fill(); });
        button(QStringLiteral("备份全部 JSON"), [&] { fileAction(&dialog, 1); });
        button(QStringLiteral("导出本账本 CSV"), [&] { fileAction(&dialog, 2, ledgerId); });
        button(QStringLiteral("导出全部 CSV"), [&] { fileAction(&dialog, 3); });
        button(QStringLiteral("查看冲突"), [&] { showConflicts(&dialog); });
        fill(); dialog.exec(); reload();
    }
    /** 外观属于本机设置；密钥单独进入系统安全存储，记录时锁定连接配置。 */
    void settings() { if(showAccountSettings(this,store,sync)){ selected.clear(); reload(); applyTheme(); } }

public:
    explicit Window(Store &storage, bool configureNetwork = true) : store(storage), sync(storage, this)
    {
        selected = QSettings().value("ledger").toString(); setWindowTitle(QStringLiteral("柳时")); resize(460, 440);
        auto *layout = new QVBoxLayout(this); layout->setContentsMargins(28, 24, 28, 24); layout->setSpacing(16);
        auto *header = new QHBoxLayout; auto *title = new QLabel(QStringLiteral("柳时")); title->setStyleSheet("font-size:26px;font-weight:600"); header->addWidget(title); header->addStretch();
        auto *syncButton = new QPushButton(QStringLiteral("同步")); header->addWidget(syncButton);
        auto *settingsButton = new QPushButton(QStringLiteral("设置")); header->addWidget(settingsButton); layout->addLayout(header);
        auto *waterButton = new QPushButton(QStringLiteral("饮水记录")); layout->addWidget(waterButton);
        connect(waterButton,&QPushButton::clicked,this,[this] { safely(this,[this] { showWater(this,store,sync); }); });
        if (configureNetwork) sync.waterUpdated = [] {};
        clock = new QLabel; layout->addWidget(clock); auto *ledgerRow = new QHBoxLayout;
        ledgers = new QComboBox; ledgers->setPlaceholderText(QStringLiteral("请先新建时间账本")); ledgers->setMinimumContentsLength(12); ledgerRow->addWidget(ledgers, 1);
        add = new QPushButton(QStringLiteral("新建账本")); ledgerRow->addWidget(add); layout->addLayout(ledgerRow);
        auto *taskRow = new QHBoxLayout;
        task = new QLineEdit; task->setPlaceholderText(QStringLiteral("现在正在做什么？")); task->setMaxLength(10000); task->setMinimumHeight(40); taskRow->addWidget(task, 1);
        editActiveButton = new QPushButton(QStringLiteral("修改")); editActiveButton->setObjectName("editActiveMetadata"); taskRow->addWidget(editActiveButton); layout->addLayout(taskRow);
        connect(editActiveButton, &QPushButton::clicked, this, [this] { safely(this, [this] { editActive(); }); });
        // 标签选择紧邻事项，管理入口集中处理两级的新增、删除和排序。
        auto *tagRow = new QHBoxLayout; tagRow->addWidget(new QLabel(QStringLiteral("标签")));
        tags = new QComboBox; tags->setObjectName("taskTag"); tagRow->addWidget(tags, 1);
        manageTagsButton = new QPushButton(QStringLiteral("管理标签")); tagRow->addWidget(manageTagsButton); layout->addLayout(tagRow);
        connect(tags, &QComboBox::currentIndexChanged, this, [this] { refresh(); });
        connect(manageTagsButton, &QPushButton::clicked, this, [this] { safely(this, [this] { manageTags(); }); });
        elapsed = new QLabel; elapsed->setStyleSheet("font-size:40px"); elapsed->setAlignment(Qt::AlignCenter); layout->addWidget(elapsed);
        action = new QPushButton; action->setMinimumHeight(48); layout->addWidget(action);
        focusHint = new QLabel; focusHint->setWordWrap(true); layout->addWidget(focusHint);
        distractionButton = new QPushButton(QStringLiteral("分心一下")); layout->addWidget(distractionButton);
        finishAllButton = new QPushButton(QStringLiteral("结束全部")); layout->addWidget(finishAllButton);
        connect(distractionButton,&QPushButton::clicked,this,[this] { safely(this,[this] {
            const auto current = store.active(); ensure(!current.isEmpty() && !isDistracted(current),QStringLiteral("当前无法分心"));
            QDialog dialog(this); dialog.setWindowTitle(QStringLiteral("分心一下")); QFormLayout form(&dialog);
            QLineEdit name; name.setMaxLength(10000); name.setPlaceholderText(QStringLiteral("留空记为分心")); QComboBox choice; fillTags(&choice,QStringLiteral(""));
            form.addRow(QStringLiteral("分心事项"),&name); form.addRow(QStringLiteral("标签"),&choice);
            QDialogButtonBox buttons(QDialogButtonBox::Ok|QDialogButtonBox::Cancel); form.addRow(&buttons);
            connect(&buttons,&QDialogButtonBox::rejected,&dialog,&QDialog::reject);
            connect(&buttons,&QDialogButtonBox::accepted,&dialog,[&] { safely(&dialog,[&] { store.distract(name.text(),selectedPrimary(&choice),QDateTime::currentMSecsSinceEpoch(),current["version"].toString(),selectedChild(&choice)); dialog.accept(); }); });
            if (dialog.exec()==QDialog::Accepted) { reload(); sync.request(); }
        }); });
        connect(finishAllButton,&QPushButton::clicked,this,[this] { safely(this,[this] {
            const auto version=store.active()["version"].toString();
            if (QMessageBox::question(this,QStringLiteral("结束全部"),QStringLiteral("结束分心和本次任务？已记录的所有时间区间将保留。"))==QMessageBox::Yes) { store.finish(QDateTime::currentMSecsSinceEpoch(),version); task->clear(); reload(); sync.request(); }
        }); });
        details = new QPushButton(QStringLiteral("账本明细与管理")); layout->addWidget(details);
        auto *importButton = new QPushButton(QStringLiteral("从 JSON 备份恢复")); layout->addWidget(importButton);
        status = new QLabel; status->setWordWrap(true); layout->addWidget(status);
        connect(add, &QPushButton::clicked, this, [&] { safely(this, [&] { bool ok; const auto name = QInputDialog::getText(this, QStringLiteral("新建账本"), QStringLiteral("账本名称"), QLineEdit::Normal, {}, &ok); if (ok) { selected = store.addLedger(name); reload(); } }); });
        connect(ledgers, &QComboBox::currentIndexChanged, this, [&] { selected = ledgers->currentData().toString(); QSettings().setValue("ledger", selected); });
        // 按下和释放按钮之间若远端改变了状态，拒绝把“结束”误解释成“开始”。
        connect(action, &QPushButton::pressed, this, [this] { actionRecordAtPress = store.active()["id"].toString(); actionVersionAtPress = store.active()["version"].toString(); });
        connect(action, &QPushButton::clicked, this, [&] { safely(this, [&] {
            ensure(actionRecordAtPress == store.active()["id"].toString(), QStringLiteral("计时状态已由其他设备改变，请核对页面后再操作"));
            if (store.active().isEmpty()) store.start(selected, task->text(), selectedPrimary(tags), selectedChild(tags)); else if (isDistracted(store.active())) store.resumeFocus(QDateTime::currentMSecsSinceEpoch(),actionVersionAtPress); else { store.finish(QDateTime::currentMSecsSinceEpoch(),actionVersionAtPress); task->clear(); } reload(); sync.request();
        }); });
        connect(details, &QPushButton::clicked, this, [&] { safely(this, [&] { showDetails(); }); });
        connect(settingsButton, &QPushButton::clicked, this, [&] { settings(); });
        connect(syncButton, &QPushButton::clicked, this, [&] { safely(this,[&] { if (sync.reviewPending()) showStartupReview(); else sync.request(); }); });
        auto *conflictButton = new QPushButton(QStringLiteral("查看保留的冲突版本")); layout->addWidget(conflictButton);
        connect(conflictButton, &QPushButton::clicked, this, [&] { safely(this, [&] { showConflicts(this); }); });
        connect(importButton, &QPushButton::clicked, this, [&] { safely(this, [&] { fileAction(this, 0); reload(); }); });
        auto *timer = new QTimer(this); connect(timer, &QTimer::timeout, this, [this, importButton, conflictButton] { safely(this, [&] { refresh(); importButton->setEnabled(store.active().isEmpty()); conflictButton->setEnabled(store.active().isEmpty()); }); }); timer->start(1000);
        reload(); importButton->setEnabled(store.active().isEmpty());
        // 收到另一设备的进行中状态后关闭管理窗口，立即执行记录期间的查看限制。
        sync.updated = [this](bool changed, bool reconnected) {
            if (changed) { if (!store.active().isEmpty()) closeManagementDialogs(this); reload(); }
            refresh();
            if (reconnected && isVisible() && !isMinimized())
                QMessageBox::information(this, QStringLiteral("已重新连接"), QStringLiteral("已重新连接服务器，双方内容均已保留。发现的冲突可在主页面查看。"));
        };
        if (configureNetwork) {
            // 在窗口可交互前确定检查点，随后安排认证和拉取，不等待网络结果。
            if (!accountServer(accountProfile()).isEmpty()) store.beginStartupReview();
            sync.startupReview = [this](const QJsonArray &) { QTimer::singleShot(0,this,[this] {
                if (isVisible() && !isMinimized()) safely(this,[this] { showStartupReview(); });
            }); };
            sync.startupOffline = [this] { QTimer::singleShot(0,this,[this] {
                if (!isVisible() || isMinimized()) return;
                QMessageBox dialog(this); dialog.setWindowTitle(QStringLiteral("暂未连上服务器"));
                dialog.setText(QStringLiteral("首同步未完成，本机操作已保留。重新连接后仍会先核对服务器状态。"));
                dialog.addButton(QStringLiteral("继续离线记录"),QMessageBox::AcceptRole); dialog.exec();
            }); };
            sync.settled = [this](bool success) {
                if (!success || openConflictPage.isEmpty()) return;
                const auto url = openConflictPage; openConflictPage = QUrl{};
                if (accountProfile() != conflictProfile) return;
                if (!QDesktopServices::openUrl(url)) QMessageBox::information(this,QStringLiteral("打开网页核对"),url.toString());
            };
        }
        if (configureNetwork) QTimer::singleShot(0, this, [this] { try { sync.configure(accountServer(accountProfile()), Vault::read(accountProfile())); refresh(); }
            catch (const std::exception &error) { sync.status = QString::fromUtf8(error.what()); refresh(); } });
    }
};

/** 隔离窗口验证关闭、重复打开和显式退出。独立名称不会唤醒日常实例。 */
static int desktopSessionSelfTest(QApplication &app,Store &store,const QString &directory)
{
    const auto ledger = store.addLedger(QStringLiteral("托盘验收"));
    store.start(ledger,QStringLiteral("保留计时"));
    const auto original = store.active();
    const auto address = activationSocketName(directory);
    Window window(store,false);
    DesktopSession session(window,address);
    const bool trayAvailable = QSystemTrayIcon::isSystemTrayAvailable();
    window.show();
    QTimer::singleShot(0,&window,[&] {
        window.close();
        if ((trayAvailable ? window.isVisible() : !window.isMinimized()) || !activateDesktopInstance(address)) {
            app.exit(1);
            return;
        }
        QTimer::singleShot(150,&window,[&] {
            if (!window.isVisible() || window.isMinimized() || store.active()!=original) {
                app.exit(1);
                return;
            }
            puts("PASS: main window close, single-instance activation and preserved timer");
            if (trayAvailable) {
                const auto *menu = window.findChild<QMenu *>();
                if (menu && !menu->actions().isEmpty()) { menu->actions().last()->trigger(); return; }
            } else {
                for (auto *button : window.findChildren<QPushButton *>()) {
                    if (button->text()==QStringLiteral("退出柳时")) { button->click(); return; }
                }
            }
            app.exit(1);
        });
    });
    QTimer::singleShot(5000,&app,[&] { app.exit(1); });
    return app.exec();
}

/** 真实表单在离线隔离目录内验证保存、取消及远端更新后的草稿保留，不访问密钥。 */
static void activeEditorSelfTest(Store &store)
{
    const auto book=store.addLedger("表单验收"); store.addTag("学习"); store.start(book,"初始事项");
    Window window(store,false); window.show(); QString failure;
    auto run = [&](bool remoteFinish, bool save) {
        const auto before=store.active();
        QTimer::singleShot(0,&window,[&,before,remoteFinish,save] {
            auto *dialog=window.findChild<QDialog *>("activeMetadataEditor");
            try {
                ensure(dialog && dialog->isVisible(),"active editor not visible");
                auto *text=dialog->findChild<QPlainTextEdit *>("activeTaskDraft"); ensure(text,"missing task draft"); text->setPlainText("未提交草稿");
                auto *box=dialog->findChild<QDialogButtonBox *>(); ensure(box,"missing editor buttons");
                if (save) { for (auto *button : box->buttons()) if (box->buttonRole(button)==QDialogButtonBox::AcceptRole) button->click(); return; }
                if (remoteFinish) store.finish(before["started"].toInteger()+1000,before["version"].toString());
                else store.editActiveMetadata(before["id"].toString(),before["version"].toString(),"另一设备更正",{});
                closeManagementDialogs(&window); window.reload();
                ensure(dialog->isVisible() && text->toPlainText()=="未提交草稿","remote update discarded draft");
                QTimer::singleShot(350,dialog,[&,dialog,text,box] {
                    try { ensure(text->toPlainText()=="未提交草稿","timer overwrote draft");
                        for (auto *button : box->buttons()) if (box->buttonRole(button)==QDialogButtonBox::AcceptRole) ensure(!button->isEnabled(),"stale save remained enabled");
                    } catch(const std::exception &error) { failure=QString::fromUtf8(error.what()); }
                    dialog->reject();
                });
            } catch(const std::exception &error) { failure=QString::fromUtf8(error.what()); if(dialog)dialog->reject(); }
        });
        window.editActive(); ensure(failure.isEmpty(),failure);
    };
    run(false,false); ensure(store.active()["task"]=="另一设备更正","cancel saved stale draft");
    const auto before=store.active(); const auto pending=store.pendingCount();
    run(false,true); auto expected=before; expected["task"]="未提交草稿"; auto saved=store.active(); expected.remove("version");expected.remove("revision");saved.remove("version");saved.remove("revision");
    ensure(expected==saved && store.pendingCount()==pending+1,"editor save changed timeline");
    run(true,false); ensure(store.active().isEmpty(),"stale editor restarted stopped task");
}

/** 自检使用调用者指定的隔离目录，覆盖跨进程恢复、账本隔离、删除传播数据与导入回滚。 */
void focusSelfTest(const QString &directory);
void startupAndTagsSelfTest(const QString &directory);
void activeMetadataSelfTest(const QString &directory);
static void selfTest(Store &store, const QString &directory)
{
    focusSelfTest(directory);
    startupAndTagsSelfTest(directory);
    activeMetadataSelfTest(directory);
    // 模拟提交确认期间原账本被重命名或删除，过期操作不能改变另一账本及其待上传记录。
    {
        Store books(QDir(directory).filePath("ledger-target-check"));
        const auto a = books.addLedger("甲"), b = books.addLedger("乙");
        books.editRecord({}, b, "只属于乙的任务", 1700000000000LL, 1700000001000LL);
        const auto stale = books.liveLedger(a)["version"].toString();
        books.renameLedger(a, "更新后的甲", stale);
        const auto pending = books.pendingCount();
        auto expectRejected = [](const std::function<void()> &attempt) {
            bool rejected = false; try { attempt(); } catch (const std::exception &) { rejected = true; }
            ensure(rejected, "stale ledger action unexpectedly succeeded");
        };
        expectRejected([&] { books.renameLedger(a, "过期改名", stale); });
        expectRejected([&] { books.deleteLedger(a, stale); });
        ensure(books.pendingCount() == pending && books.liveLedger(a)["name"] == "更新后的甲", "stale ledger action changed data");
        books.deleteLedger(a, books.liveLedger(a)["version"].toString());
        expectRejected([&] { books.deleteLedger(a); });
        expectRejected([&] { books.editRecord({}, a, "过期补记", 1700000000000LL, 1700000001000LL); });
        expectRejected([&] { books.csv(a); });
        ensure(books.entities("record").size() == 1 && books.csv(b).contains("只属于乙的任务"), "another ledger was changed");
    }
    { Store profiles(QDir(directory).filePath("profile-a")); profiles.addLedger("账户甲"); profiles.bindAccount(QString(64,'a'),QString(64,'1'));
      bool rejected=false;try{profiles.bindAccount(QString(64,'b'),QString(64,'2'));}catch(...){rejected=true;}ensure(rejected,"foreign account binding accepted");
      profiles.useDirectory(QDir(directory).filePath("profile-b"));ensure(profiles.entities("ledger").isEmpty(),"account data mixed");profiles.bindAccount(QString(64,'b'),QString(64,'2'));
      profiles.useDirectory(QDir(directory).filePath("profile-a"));ensure(profiles.entities("ledger").size()==1,"account switch lost data"); }

    ensure(QCoreApplication::translate("QPlatformTheme", "Save") == QStringLiteral("保存"), "Chinese standard buttons unavailable");
    // 标签自检独立于既有记录计数，覆盖删候选保历史、去重、重建及 v1 备份读取。
    Store tagged(QDir(directory).filePath("tag-check")); const auto taggedBook = tagged.addLedger("标签测试");
    tagged.addTag(" 学习 "); tagged.addTag("学习"); ensure(tagged.entities("tag").size() == 1, "tag dedup failed");
    tagged.start(taggedBook, "带标签任务", "学习"); tagged.finish(tagged.active()["started"].toInteger() + 1000);
    tagged.deleteTag("学习"); ensure(tagged.entities("tag").isEmpty(), "tag deletion failed");
    ensure(tagged.entities("record")[0].toObject()["tag"].toString() == "学习" && tagged.csv().contains("学习"), "historical tag lost");
    const auto taggedBackup = tagged.backup(); Store restored(QDir(directory).filePath("tag-restored")); restored.importBackup(taggedBackup);
    ensure(restored.entities("tag").isEmpty() && restored.entities("record")[0].toObject()["tag"].toString() == "学习", "tag backup lost");
    restored.addTag("学习"); ensure(restored.entities("tag").size() == 1, "tag re-add failed");
    const auto savedRecord = restored.entities("record")[0].toObject();
    restored.editRecord(savedRecord["id"].toString(), taggedBook, "清空标签", savedRecord["started"].toInteger(), savedRecord["ended"].toInteger(), {}, QStringLiteral(""));
    ensure(!restored.entities("record")[0].toObject().contains("tag"), "explicit tag clear failed");
    auto oldBackup = taggedBackup; oldBackup["formatVersion"] = 1; oldBackup.remove("tags");
    auto oldRecords = oldBackup["records"].toArray(); auto oldRecord = oldRecords[0].toObject(); oldRecord.remove("tag"); oldRecords[0] = oldRecord; oldBackup["records"] = oldRecords;
    Store legacy(QDir(directory).filePath("tag-legacy")); legacy.importBackup(oldBackup); ensure(!legacy.entities("record")[0].toObject().contains("tag"), "v1 backup compatibility failed");
    const auto one = store.addLedger(QStringLiteral("工作")), two = store.addLedger(QStringLiteral("生活"));
    store.start(one, QStringLiteral("中文，逗号\n下一行"));
    bool blocked = false; try { store.addLedger("不允许"); } catch (...) { blocked = true; } ensure(blocked, "active lock failed");
    const auto active = store.active(); store.finish(active["started"].toInteger() + 90061000);
    store.editRecord({}, two, "=表格公式内容", 1700000000000LL, 1700000001000LL);
    const auto backup = store.backup(); ensure(backup["records"].toArray().size() == 2, "ledger isolation failed");
    ensure(store.importBackup(backup)["added"].toInt() == 0, "duplicate import failed");
    auto bad = backup; auto rows = backup["records"].toArray(); auto changed = rows[0].toObject(); changed["id"] = "new-valid"; rows.append(changed); rows.append(QJsonObject{{"id", "bad"}}); bad["records"] = rows;
    bool rejected = false; try { store.importBackup(bad); } catch (...) { rejected = true; }
    ensure(rejected && store.entities("record").size() == 2, "import rollback failed");
    auto unsupported = backup; auto unsupportedRows = backup["records"].toArray();
    auto future = unsupportedRows.first().toObject(); future["futureField"] = "unsupported"; unsupportedRows[0] = future; unsupported["records"] = unsupportedRows;
    rejected = false; try { store.importBackup(unsupported); } catch (...) { rejected = true; }
    ensure(rejected && store.entities("record").size() == 2, "unknown field was accepted");
    // 空白编号出现在最后处理的冲突存档时，之前新增的有效记录也必须从数据库和待上传队列回滚。
    const auto queueBeforeIdentityCheck = store.syncRequest();
    for (const auto field : {"id", "ledgerId", "version"}) {
        auto blankBackup = backup;
        auto imported = backup["records"].toArray().first().toObject();
        imported["id"] = "valid-before-bad-archive";
        blankBackup["records"] = QJsonArray{imported};
        auto archived = imported;
        archived[field] = QStringLiteral("\t\u0085\u3000");
        blankBackup["conflicts"] = QJsonArray{QJsonObject{{"kind", "record"}, {"entity", archived}, {"archived", true}}};
        rejected = false; try { store.importBackup(blankBackup); } catch (...) { rejected = true; }
        ensure(rejected && store.entities("record").size() == 2 && store.syncRequest() == queueBeforeIdentityCheck,
               "blank archive identity was accepted or import did not roll back");
    }
    auto conflicted = backup; rows = backup["records"].toArray(); changed = rows[0].toObject(); changed["task"] = "另一版本"; rows[0] = changed; conflicted["records"] = rows;
    ensure(store.importBackup(conflicted)["conflicts"].toInt() == 1, "conflict preservation failed");
    ensure(store.importBackup(conflicted)["conflicts"].toInt() == 0, "conflict dedup failed");
    store.deleteLedger(one); ensure(store.entities("record").size() == 1, "ledger delete isolation failed");
    store.importBackup(backup); ensure(store.entities("record").size() == 1, "deleted record resurrected");
    ensure(durationText(90061000) == "25:01:01", "long duration failed");
    ensure(store.csv(two).contains("'=表格公式内容"), "CSV escaping failed");
    // 使用需要 JSON 转义的长文字，验证批次按真实字节数拆分，不能堵在服务器大小上限。
    Store batch(QDir(directory).filePath("batch-check")); const auto book = batch.addLedger("批次检查");
    QJsonArray largeRows; const auto longTask = "a" + QString(9999, QChar(1));
    for (int i = 0; i < 50; ++i) largeRows.append(QJsonObject{{"id", QUuid::createUuid().toString(QUuid::WithoutBraces)}, {"ledgerId", book}, {"task", longTask}, {"started", 1700000000000LL}, {"ended", 1700000001000LL}, {"deleted", false}, {"revision", 1}});
    batch.importBackup({{"format", "lyushi.backup"}, {"formatVersion", 1}, {"ledgers", batch.entities("ledger")}, {"records", largeRows}, {"conflicts", QJsonArray{}}});
    const auto request = batch.syncRequest();
    ensure(request["operations"].toArray().size() < 50 && request["operations"].toArray().size() > 0 && QJsonDocument(request).toJson(QJsonDocument::Compact).size() < 2 * 1024 * 1024, "large operation batch exceeds request limit");
}

int main(int argc, char **argv)
{
    QApplication app(argc, argv); app.setOrganizationName("Lyushi"); app.setApplicationName("Lyushi"); app.setApplicationVersion(QStringLiteral(LYUSHI_VERSION));
    // 所有 Qt 窗口继承内置图案，Linux 桌面使用相同标识关联 lyushi.desktop。
    app.setWindowIcon(QIcon(QStringLiteral(":/branding/lyushi_icon.png")));
#ifdef Q_OS_LINUX
    app.setDesktopFileName(QStringLiteral("lyushi"));
#endif
    QLocale::setDefault(QLocale(QLocale::Chinese, QLocale::China));
    SimplifiedChineseTranslator translator; app.installTranslator(&translator);
    // 命令行检查和截图的设置也使用隔离目录，不覆盖日常使用时选择的账本或主题。
    if (app.arguments().size() > 2 && app.arguments().value(1) != "--configure") { QSettings::setDefaultFormat(QSettings::IniFormat); QSettings::setPath(QSettings::IniFormat, QSettings::UserScope, QDir(app.arguments().at(2)).filePath("settings")); QStandardPaths::setTestModeEnabled(true); }
    applyTheme();
    try {
        const auto args = app.arguments(); const auto mode = args.value(1);
        if (mode == "--configure") {
            // 命令行配置与日常窗口共用实例锁，避免后台修改另一个窗口正在使用的账户选择。
            const auto root=QStandardPaths::writableLocation(QStandardPaths::AppLocalDataLocation);QDir().mkpath(root);QLockFile configurationLock(root+"/application.lock");ensure(configurationLock.tryLock(0),QStringLiteral("请先关闭柳时窗口再通过命令行配置账户"));
            QFile key(args.value(3)); ensure(key.open(QIODevice::ReadOnly) && key.size() <= 256, "cannot read device key");
            const auto secret = QString::fromUtf8(key.readAll()).trimmed(); const QUrl address(args.value(2));
            ensure(address.scheme() == "https" && !address.host().isEmpty() && address.userInfo().isEmpty(), "invalid server address");
            auto url=address.toString();while(url.endsWith('/'))url.chop(1);const auto info=identifyAccount(url,secret);
            const auto id=QString::fromLatin1(QCryptographicHash::hash((url+"\n"+info["userId"].toString()+"\n"+info["serverId"].toString()).toUtf8(),QCryptographicHash::Sha256).toHex());
            Store target(accountDirectory(id));target.bindAccount(info["userId"].toString(),info["serverId"].toString());Vault::write(secret,id);QSettings settings;auto known=settings.value("accountProfiles").toStringList();if(!known.contains(id))known.append(id);settings.setValue("accountProfiles",known);settings.setValue("accounts/"+id+"/server",url);settings.setValue("accounts/"+id+"/name",info["displayName"].toString()+" · "+info["username"].toString());settings.setValue("accountProfile",id);return 0;
        }
        const auto directory = args.value(2, accountDirectory(accountProfile()));
        const auto applicationData = QStandardPaths::writableLocation(QStandardPaths::AppLocalDataLocation);
        const auto socketName = activationSocketName(applicationData);
        QDir().mkpath(applicationData); QDir().mkpath(directory);
        QLockFile lock(mode.isEmpty() ? applicationData+"/application.lock" : QDir(directory).filePath("instance.lock"));
        if (!lock.tryLock(0)) {
            // 自启动和快捷方式使用同一入口。已有托盘实例时唤醒窗口，保持唯一的数据所有者。
            if (mode.isEmpty() && activateDesktopInstance(socketName)) return 0;
            ensure(false,QStringLiteral("此数据目录已由另一个柳时进程打开"));
        }
        Store store(directory);
        if (mode == "--desktop-session-test") return desktopSessionSelfTest(app,store,directory);
        if (mode == "--self-test") { selfTest(store, directory); puts("PASS: startup review, tag hierarchy and order, ledgers, active lock, backup, tombstones, CSV, bounded batches"); return 0; }
        if (mode == "--water-self-test") { waterSelfTest(store,args.value(3)); puts("PASS: water controls, timer isolation, validation, undo and backup"); return 0; }
        if (mode == "--active-editor-test") {
            // 窗口自检的账本选择也隔离到测试目录，避免改变日常 QSettings。
            QSettings::setDefaultFormat(QSettings::IniFormat); QSettings::setPath(QSettings::IniFormat,QSettings::UserScope,directory+"/settings");
            activeEditorSelfTest(store); puts("PASS: active editor save, draft retention and stale-state guard"); return 0;
        }
        if (mode == "--ui-lock-test") {
            QWidget owner; QDialog outer(&owner), inner(&outer); outer.setModal(true); inner.setModal(true);
            outer.show(); inner.show(); QCoreApplication::processEvents();
            ensure(outer.isVisible() && inner.isVisible(), "test dialogs did not open");
            closeManagementDialogs(&owner);
            ensure(!outer.isVisible() && !inner.isVisible(), "nested management dialogs remained open");
            puts("PASS: nested edit and ledger dialogs close on remote active state"); return 0;
        }
        if (mode == "--seed-active") { const auto id = store.addLedger("恢复检查"); store.start(id, "跨进程恢复"); return 0; }
        if (mode == "--resume-active") { ensure(store.active()["task"].toString() == "跨进程恢复", "restore failed"); store.finish(QDateTime::currentMSecsSinceEpoch()); return 0; }
        // 互通检查使用隔离目录，验证安卓与桌面的真实备份文件可以互相读取。
        if (mode == "--import") {
            QFile input(args.value(3)); ensure(input.open(QIODevice::ReadOnly) && input.size() <= 32 * 1024 * 1024, "cannot read backup");
            QJsonParseError error; const auto document = QJsonDocument::fromJson(input.readAll(), &error);
            ensure(error.error == QJsonParseError::NoError && document.isObject(), "invalid JSON");
            puts(QJsonDocument(store.importBackup(document.object())).toJson(QJsonDocument::Compact).constData()); return 0;
        }
        if (mode == "--export") { writeFile(args.value(3), QJsonDocument(store.backup()).toJson()); return 0; }
        if (mode == "--inspect") { writeFile(args.value(3), QJsonDocument(QJsonObject{{"tags", store.entities("tag", true)}, {"ledgers", store.entities("ledger", true)}, {"records", store.entities("record", true)}, {"conflicts", store.conflicts()}, {"pending", store.pendingCount()}}).toJson()); return 0; }
        // 本地依赖检查不访问网络、不读取设备密钥，可在整理后的安装包中直接执行。
        if (mode == "--capabilities") {
            writeFile(args.value(3), QJsonDocument(QJsonObject{{"appVersion", QCoreApplication::applicationVersion()}, {"qt", qVersion()}, {"tls", QSslSocket::supportsSsl()}, {"tlsBackend", QSslSocket::activeBackend()}, {"tlsBackends", QJsonArray::fromStringList(QSslSocket::availableBackends())}}).toJson()); return QSslSocket::supportsSsl() ? 0 : 1;
        }
        // 隔离测试和自动化入口仍通过领域方法修改，不能绕过记录期间限制或时间校验。
        if (mode == "--command") {
            QFile input(args.value(3)); ensure(input.open(QIODevice::ReadOnly) && input.size() <= 1024 * 1024, "invalid command file");
            const auto command = QJsonDocument::fromJson(input.readAll()).object(); const auto action = command["action"].toString();
            if (action == "edit") store.editRecord(command["id"].toString(), command["ledgerId"].toString(), command["task"].toString(), command["started"].toInteger(), command["ended"].toInteger());
            else if (action == "edit-active") store.editActiveMetadata(command["id"].toString(), command["expectedVersion"].toString(), command["task"].toString(), command["tag"].toString());
            else if (action == "delete") store.deleteRecord(command["id"].toString());
            else if (action == "add-tag") store.addTag(command["name"].toString(),command["parentId"].toString());
            else if (action == "delete-tag") store.deleteTag(command["name"].toString());
            else if (action == "tag-record") store.editRecord(command["id"].toString(), command["ledgerId"].toString(), command["task"].toString(), command["started"].toInteger(), command["ended"].toInteger(), {}, command["tag"].toString(),command["childTag"].toString());
            else if (action == "delete-ledger") store.deleteLedger(command["id"].toString());
            // 验收入口仍调用正式存储接口，版本与时间校验不会在测试模式中绕过。
            else if (action == "distract") store.distract(command["task"].toString(), command["tag"].toString(), command["now"].toInteger(QDateTime::currentMSecsSinceEpoch()), store.active()["version"].toString());
            else if (action == "resume-focus") store.resumeFocus(command["now"].toInteger(QDateTime::currentMSecsSinceEpoch()), store.active()["version"].toString());
            else if (action == "finish") store.finish(command["now"].toInteger(QDateTime::currentMSecsSinceEpoch()));
            else ensure(false, "unsupported command"); return 0;
        }
        // 独立验收读取专用目录，通过正式存储与网络入口执行操作。
        if (mode == "--water-inspect") { writeFile(args.value(3),QJsonDocument(store.waterView()).toJson()); return 0; }
        if (mode == "--water-export") { writeFile(args.value(3),QJsonDocument(store.waterBackup()).toJson()); return 0; }
        if (mode == "--water-command" || mode == "--water-import") {
            QFile input(args.value(3)); ensure(input.open(QIODevice::ReadOnly) && input.size() <= 32*1024*1024,"invalid water command file");
            const auto doc = QJsonDocument::fromJson(input.readAll()); ensure(doc.isObject(),"invalid water JSON");
            if (mode == "--water-import") store.waterImport(doc.object()); else store.waterSubmit(doc.object());
            return 0;
        }
        if (mode == "--sync-once" || mode == "--water-sync-once") {
            QFile file(args.value(4)); ensure(file.open(QIODevice::ReadOnly) && file.size() <= 256, "cannot read test device key");
            SyncClient sync(store);
            if (mode == "--water-sync-once") sync.waterSettled = [&](bool success) { puts(sync.waterStatus.toUtf8().constData()); app.exit(success ? 0 : 1); };
            else sync.settled = [&](bool success) { puts(sync.status.toUtf8().constData()); app.exit(success ? 0 : 1); };
            QTimer::singleShot(0, [&] { try { sync.configure(args.value(3), QString::fromUtf8(file.readAll()).trimmed(), true); } catch (...) { app.exit(1); } });
            QTimer::singleShot(60000, [&] { app.exit(2); }); return app.exec();
        }
        Window window(store);
        if (mode.isEmpty()) {
            DesktopSession session(window,socketName);
            window.show();
            return app.exec();
        }
        window.show();
        if (mode == "--snapshot") QTimer::singleShot(700, [&] { app.exit(window.grab().save(args.value(3)) ? 0 : 1); });
        return app.exec();
    } catch (const std::exception &error) { fprintf(stderr, "%s\n", error.what()); return 1; }
}

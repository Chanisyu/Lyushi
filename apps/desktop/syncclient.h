#pragma once
#include "store.h"
#include <QNetworkAccessManager>
#include <QObject>
#include <QTimer>

// 协议 5 的两级标签随记录与排序一起同步，服务端拒绝旧能力的客户端写入。
inline constexpr char lyushiSyncProtocol[] = "5";

/** 异步 HTTPS 协调器：单次请求、退避重试、稳定操作编号，失败保持本地队列。 */
class SyncClient : public QObject {
    Store &store;
    QNetworkAccessManager network;
    QTimer timer;
    QString base, key;
    QString verifiedServer;
    bool waterInFlight = false;
    qint64 nextWaterAttempt = 0;
    bool inFlight = false, failed = false, identified = false;
    bool startupPull = false, waitingForReview = false, reportedOffline = false;
    int backoff = 5000;
    void reportStartupFailure();
public:
    QString status = QStringLiteral("尚未配置同步");
    std::function<void(bool, bool)> updated;
    std::function<void(bool)> settled;
    std::function<void(const QJsonArray &)> startupReview;
    std::function<void()> startupOffline;
    QString waterStatus = QStringLiteral("本机记录");
    std::function<void()> waterUpdated;
    std::function<void(bool)> waterSettled;
    explicit SyncClient(Store &storage, QObject *parent = nullptr);
    void configure(const QString &url, const QString &deviceKey, bool allowLoopback = false);
    void request();
    void requestWater(bool force = false);
    /** 用户明确选择时才释放本期队列；舍弃基于弹窗中的未发送版本。 */
    void finishStartupReview(const QJsonArray &confirmed, bool discard);
    bool reviewPending() const { return waitingForReview; }
    bool canConfigure() const { return !inFlight && !waterInFlight; }
};

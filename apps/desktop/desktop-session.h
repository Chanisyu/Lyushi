#pragma once

#include <QLocalServer>
#include <QObject>
#include <QString>

class QPushButton;
class QSystemTrayIcon;
class QWidget;

/** 登录项只影响当前用户，读取与保存均使用平台的实际自启动配置。 */
bool startsAtLogin();
void setStartsAtLogin(bool enabled);

/** 由已持有应用锁的进程监听。第二次启动只请求恢复窗口，不再打开账户库。 */
QString activationSocketName(const QString &dataDirectory);
bool activateDesktopInstance(const QString &socketName);

class DesktopSession : public QObject {
    QWidget &window;
    QLocalServer server;
    QSystemTrayIcon *tray;
    QPushButton *fallbackExit;
    bool leaving = false;

    void showWindow();
    void quit();
    void refreshTray();
    bool eventFilter(QObject *object, QEvent *event) override;

public:
    DesktopSession(QWidget &window, const QString &socketName);
};

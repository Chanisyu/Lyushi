#include "desktop-session.h"
#include "store.h"

#include <QApplication>
#include <QCloseEvent>
#include <QCryptographicHash>
#include <QDeadlineTimer>
#include <QDir>
#include <QFileInfo>
#include <QLocalSocket>
#include <QMenu>
#include <QPushButton>
#include <QSaveFile>
#include <QSettings>
#include <QStandardPaths>
#include <QSystemTrayIcon>
#include <QThread>
#include <QTimer>
#include <QVBoxLayout>

namespace {
#ifdef Q_OS_WIN
const auto runKey = QStringLiteral("HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Run");
#elif defined(Q_OS_LINUX)
QString autostartPath()
{
    return QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation) + "/autostart/lyushi.desktop";
}
#endif
}

bool startsAtLogin()
{
#ifdef Q_OS_WIN
    return !QSettings(runKey,QSettings::NativeFormat).value("Lyushi").toString().isEmpty();
#elif defined(Q_OS_LINUX)
    QFile item(autostartPath());
    return item.open(QIODevice::ReadOnly) && !item.readAll().contains("Hidden=true");
#else
    return false;
#endif
}

void setStartsAtLogin(bool enabled)
{
#ifdef Q_OS_WIN
    // 为 ZIP 解压安装记录当前绝对路径。双引号保证安装目录包含空格时仍能启动。
    QSettings run(runKey,QSettings::NativeFormat);
    if (enabled) run.setValue("Lyushi", '"' + QDir::toNativeSeparators(qApp->applicationFilePath()) + '"');
    else run.remove("Lyushi");
    run.sync();
    ensure(run.status()==QSettings::NoError,QStringLiteral("无法保存 Windows 登录启动设置"));
#elif defined(Q_OS_LINUX)
    const QString path = autostartPath();
    if (!enabled) {
        ensure(!QFile::exists(path) || QFile::remove(path),QStringLiteral("无法移除柳时的桌面自启动项"));
        return;
    }
    ensure(QDir().mkpath(QFileInfo(path).absolutePath()),QStringLiteral("无法创建桌面自启动目录"));
    // DEB 使用系统路径。源码构建也可注册实际二进制文件，按 Desktop Entry 规范保护 Exec 字符。
    QString executable = qApp->applicationFilePath();
    executable.replace("\\","\\\\\\\\").replace("\"","\\\\\"").replace("`","\\\\`").replace("$","\\\\$").replace("%","%%");
    ensure(!executable.contains('\n') && !executable.contains('\r'),QStringLiteral("程序路径不能用于桌面自启动"));
    const auto entry = QStringLiteral("[Desktop Entry]\nType=Application\nName=柳时\nExec=\"%1\"\nTerminal=false\n").arg(executable).toUtf8();
    QSaveFile item(path);
    ensure(item.open(QIODevice::WriteOnly) && item.write(entry)==entry.size() && item.commit(),QStringLiteral("无法写入柳时的桌面自启动项"));
#else
    ensure(!enabled,QStringLiteral("当前系统不支持柳时自启动"));
#endif
}

QString activationSocketName(const QString &dataDirectory)
{
    // 每个用户使用独立端点，保持 Unix 套接字名短于系统路径限制。
    const auto digest = QCryptographicHash::hash(dataDirectory.toUtf8(),QCryptographicHash::Sha256).toHex().left(32);
    return "lyushi-" + QString::fromLatin1(digest);
}

bool activateDesktopInstance(const QString &socketName)
{
    // 新进程可能在首个进程持锁、但尚未创建窗口时到达，短暂重试后才返回错误。
    QDeadlineTimer deadline(1800);
    do {
        QLocalSocket socket;
        socket.connectToServer(socketName);
        if (socket.waitForConnected(150)) return true;
        QThread::msleep(60);
    } while (!deadline.hasExpired());
    return false;
}

DesktopSession::DesktopSession(QWidget &window,const QString &socketName)
    : window(window), tray(new QSystemTrayIcon(qApp->windowIcon(),this)),
      fallbackExit(new QPushButton(QStringLiteral("退出柳时"),&window))
{
    qApp->setQuitOnLastWindowClosed(false);
    window.installEventFilter(this);
    window.layout()->addWidget(fallbackExit);
    QObject::connect(fallbackExit,&QPushButton::clicked,this,&DesktopSession::quit);
    auto *menu = new QMenu(&window);
    auto *open = menu->addAction(QStringLiteral("打开柳时"),this,&DesktopSession::showWindow);
    menu->setDefaultAction(open);
    menu->addAction(QStringLiteral("退出柳时"),this,&DesktopSession::quit);
    tray->setContextMenu(menu);
    tray->setToolTip(QStringLiteral("柳时"));
    QObject::connect(tray,&QSystemTrayIcon::activated,this,[this](QSystemTrayIcon::ActivationReason reason) {
        if (reason==QSystemTrayIcon::Trigger || reason==QSystemTrayIcon::DoubleClick) showWindow();
    });
    tray->show();
    refreshTray();
    auto *check = new QTimer(this);
    QObject::connect(check,&QTimer::timeout,this,&DesktopSession::refreshTray);
    check->start(3000);

    // 只有应用锁的所有者可清理上次异常结束留下的端点。连接本身即为唤醒信号。
    server.setSocketOptions(QLocalServer::UserAccessOption);
    QLocalServer::removeServer(socketName);
    ensure(server.listen(socketName),QStringLiteral("无法建立柳时的窗口唤醒入口"));
    QObject::connect(&server,&QLocalServer::newConnection,this,[this] {
        while (auto *connection = server.nextPendingConnection()) {
            connection->disconnectFromServer();
            connection->deleteLater();
        }
        showWindow();
    });
}

void DesktopSession::refreshTray()
{
    const bool available = QSystemTrayIcon::isSystemTrayAvailable();
    fallbackExit->setVisible(!available);
    // 桌面托盘在运行期间消失时，让已隐藏的柳时重新出现在任务栏。
    if (!available && !window.isVisible() && window.testAttribute(Qt::WA_WState_ExplicitShowHide)) window.showMinimized();
}

void DesktopSession::showWindow()
{
    if (window.isMinimized()) window.showNormal();
    else window.show();
    auto *target = QApplication::activeModalWidget();
    if (!target) target = &window;
    target->raise();
    target->activateWindow();
}

void DesktopSession::quit()
{
    leaving = true;
    tray->hide();
    qApp->quit();
}

bool DesktopSession::eventFilter(QObject *object,QEvent *event)
{
    // 系统注销或关机关闭的是整个会话，正常完成后仍由下次登录启动。
    if (object != &window || event->type() != QEvent::Close || leaving || qApp->isSavingSession()) return false;
    // 只隐藏主窗口，账户库、同步计时器和进行中的记录继续由同一进程持有。
    static_cast<QCloseEvent *>(event)->ignore();
    if (QSystemTrayIcon::isSystemTrayAvailable()) window.hide();
    else window.showMinimized();
    return true;
}

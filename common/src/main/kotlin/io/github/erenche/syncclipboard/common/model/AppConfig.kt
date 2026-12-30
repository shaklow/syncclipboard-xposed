package io.github.erenche.syncclipboard.common.model

import kotlinx.serialization.Serializable

/**
 * 应用配置 — 持久化的完整配置（端口自 TypeScript AppConfig）
 */
@Serializable
data class AppConfig(
    /** 服务器配置列表 */
    val servers: List<ServerConfig> = emptyList(),
    /** 当前激活的服务器索引 */
    val activeServerIndex: Int = -1,
    /** 同步间隔（毫秒） */
    val syncInterval: Long = 5000,
    /** 是否启用自动同步（总开关）。关闭后不轮询远程、不上传本地，子开关也会被置为 false */
    val enableAutoSync: Boolean = true,
    /** 冲突解决策略 */
    val conflictResolution: ConflictResolution = ConflictResolution.Newest,
    /** 是否同步大文件 */
    val syncLargeFiles: Boolean = true,
    /** 大文件阈值（字节） */
    val largeFileThreshold: Long = 10 * 1024 * 1024, // 10MB
    /** 是否在后台时下载远程剪贴板 */
    val enableBackgroundDownload: Boolean = true,
    /** 是否在后台时上传本地剪贴板 */
    val enableBackgroundUpload: Boolean = true,
    /** 检测到新屏幕截图时自动上传到服务器（不覆盖本机剪贴板）。
     *  受自动同步、后台上传及移动网络/省电暂停策略约束。 */
    val enableScreenshotUpload: Boolean = false,
    /** 是否启用历史记录同步 */
    val enableHistorySync: Boolean = false,
    /** 自动下载最大文件大小（字节），默认 5MB */
    val autoDownloadMaxSize: Long = 5 * 1024 * 1024,
    /** 远程轮询间隔（毫秒），用于 WebDAV/S3 回退 */
    val remotePollingInterval: Long = 3000,
    /** 轮询间隔（秒）。优先使用此字段，<=0 时回退到 [remotePollingInterval] */
    val pollingIntervalSec: Int = 3,
    /** 省电模式下停止远程轮询 */
    val stopPollingOnBatterySaver: Boolean = false,
    /** 熄屏时停止远程轮询 */
    val stopPollingOnScreenOff: Boolean = false,
    /** 息屏后断开 SignalR 推送连接的延迟（秒）。
     *  仅 SyncClipboard 官方服务器模式生效：
     *  0 = 不启用（息屏保持连接）；>0 = 息屏 N 秒后断开推送连接并暂停轮询，
     *  亮屏时自动重连并补拉一次。WebDAV/S3 模式忽略此字段。 */
    val screenOffDisconnectDelaySec: Int = 0,
    /** 移动网络下断开连接/停止轮询。
     *  SyncClipboard 官方服务器模式：断开 SignalR 推送连接；
     *  WebDAV/S3 模式：停止远程轮询。
     *  回到 WiFi 时自动恢复并补拉一次。 */
    val disconnectOnMobileData: Boolean = false,
    /** 是否启用详细日志（Debug/Info 级别），关闭时仅输出 Warn/Error */
    val enableLogging: Boolean = true,
    /** 日志等级 */
    val logLevel: LogLevel = LogLevel.Info,
    /** 内存日志缓冲区最大行数 */
    val logBufferSize: Int = 2000,
    /** 历史记录最大保留条数 */
    val maxHistoryItems: Int = 1000,
    /** 自动同步时是否将图片/文件自动保存到相册/下载目录 */
    val enableAutoSave: Boolean = false,
    /** 自动上传短信验证码：收到含验证码的短信时自动提取并上传到服务器 */
    val enableSmsUpload: Boolean = false,
    /** 自动上传通知验证码：由 system_server 截获通知正文，提取验证码后上传到服务器。
     *  不需要用户授予通知访问权限。独立于 [enableSmsUpload]。 */
    val enableNotificationUpload: Boolean = false,
    /** 验证码上传成功 60 秒后，自动删除对应历史记录并同步服务器。
     *  仅影响由短信/通知自动提取的验证码，不影响手动复制或分享的普通文本。 */
    val enableVerificationCodeAutoCleanup: Boolean = false,
    /** 是否启用 SignalR 推送（仅 SyncClipboard 官方服务器模式生效）。
     *  开启后通过 WebSocket 长连接接收服务器推送，轮询降级为 60s 兜底；
     *  WebDAV/S3 模式忽略此选项，始终走轮询。 */
    val enableSignalRPush: Boolean = true,
    /** Android 17 局域网兼容：为 SystemUI 补充网络权限。 */
    val enableSystemUiLocalNetworkAccess: Boolean = true,
    /** 使用安装在 KernelSU / Magisk 中的后台同步组件。 */
    val useRootNetworkModule: Boolean = false
)

/**
 * 冲突解决策略
 */
@Serializable
enum class ConflictResolution {
    /** 以最新为准 */
    Newest,
    /** 以本地为准 */
    Local,
    /** 以远程为准 */
    Remote
}

/**
 * 默认应用配置
 */
val DEFAULT_APP_CONFIG = AppConfig()

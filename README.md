# SyncClipboard Xposed

**简体中文** | [English](README_EN.md)

一个 LSPosed/Xposed 模块，通过 [SyncClipboard Server](https://github.com/Jeric-X/SyncClipboard)、WebDAV 或 S3 兼容存储在设备间同步剪贴板。

> 两种模式都需要 LSPosed 提供剪贴板访问能力。普通模式无需额外安装 Root 联网模块。

## 功能

- **自动同步** —— 本地剪贴板变化自动上传；远端变化经轮询 / SignalR 推送自动下载
- **分享接收** —— 从任何应用分享文件/文本到本应用，即可上传到服务器（逐文件进度）
- **剪贴板历史** —— 浏览/搜索/置顶/收藏，服务端分页，本地文件磁盘 LRU（200MB / 400 文件）
- **验证码提取** —— 短信与通知验证码自动提取上传（可选）
- **快捷磁贴** —— 一键开关自动同步，长按进入应用
- **多后端** —— SyncClipboard 服务器（SignalR 推送）、WebDAV、S3 兼容存储
- **省电策略** —— 退避重试，可按息屏、省电模式或移动网络状态暂停同步
- **全景首页** —— 左侧是时钟与导航，点壁纸上的箭头可以收起侧栏。进入「设置 → 外观设置 → 配色」选择系统配色、首页壁纸取色或自选颜色。关闭全景首页后，可选择底栏、侧栏或按窗口宽度自动切换。
- **热重载** —— LSPosed API 102：更新模块无需重启 SystemUI

在「设置 → 外观设置」选择背景后，可以拖动、双指缩放或用滑块调整取景。点「保存」应用，之后可从「重新裁切」调整。App 保留一份本地底图，不修改相册原图。Android 14 及以上可在「预测性返回样式」中选择「系统默认」或「接续」。选择「接续」后，新打开的应用内页面随手势同步滑动、缩放和淡入淡出。滑回边缘可取消。

## 要求

- Android 10+（API 29+）
- LSPosed（热重载需 LSPosed 2.0+，支持 API 102）
- 一个剪贴板同步服务器（[SyncClipboard](https://github.com/Jeric-X/SyncClipboard) / WebDAV / S3）

## 模块作用域

为 **`com.android.systemui`** 启用本模块。

## 选择同步方式

- **普通模式**由 SystemUI 运行同步引擎和网络客户端。
- **Root 联网模式**适用于限制 SystemUI 联网的设备。请安装同一次构建的 APK 和 [KernelSU / Magisk 模块](root-module/README.md)，启动守护进程后，在「设置 → 兼容性设置」中开启「使用 Root 联网模块」。配套 v0.3.1 模块接管轮询、SignalR、上传队列、附件缓存和历史同步。SystemUI 负责读写剪贴板、授予文件访问权限和上报设备状态。

两种模式共用剪贴板和设备状态监听。切换模式时先停止旧会话，再启动所选模式。Root 模块不可用时，SystemUI 不会自动切换到普通模式联网。

首次启用时先升级模块，再安装配套 APK。旧历史按服务器迁入模块，核对成功后清理 SystemUI 中相应的旧库和缓存。切回普通模式将使用独立的 Room 库，不会自动取回已迁移的本地历史。卸载 Root 模块会删除模块私有数据，请先确认待上传和待删除数量为零。

SyncClipboard Server 支持实时推送和历史同步，兼容服务端 v3.3.5 的历史更新响应。WebDAV 和 S3 使用轮询。

## 查看同步状态

点击首页「详情」查看 Root 版本、服务器连接、SignalR、历史同步和待处理数量。日志页支持按来源、级别和功能筛选。查看正常同步事件时请选择 Info 或 Debug 采集级别，分享导出文件前请检查内容。

## 构建

**环境：** JDK 17+；Android SDK（API 37，经 `ANDROID_HOME` 或 `local.properties` 的 `sdk.dir` 配置）；调试密钥库由构建自动生成。

```bash
./gradlew shell:assembleRelease   # Linux / macOS
gradlew.bat shell:assembleRelease # Windows
```

> 发布版使用 Android 调试密钥签名（侧载用）；自定义密钥库见 `shell/build.gradle.kts`。

推送到 `main` 或 `root-module` 后，[Build APK](https://github.com/shaklow/syncclipboard-xposed/actions/workflows/build.yml) 会同时生成 APK 和模块 ZIP。手动构建模块请参考[模块构建说明](root-module/README.md)。

## 许可证

Apache 2.0

## 致谢

- **[SyncClipboard](https://github.com/Jeric-X/SyncClipboard)**（MIT）—— 剪贴板同步服务器协议与参考实现
- **[InstallerX-Revived](https://github.com/wxxsfxyzm/InstallerX-Revived)**（GPLv3）—— 液态玻璃底栏实现参考
- **[MIUIX](https://github.com/Yukon123/Compose-Miuix)**（Apache 2.0）—— UI 组件库与 Monet 动态配色管线（`ThemeController`）
- **[materialKolor](https://github.com/materialkolor/material-kolor)**（Apache 2.0）—— Material Color Utilities 配色生成实现
- **[Aster](https://github.com/LyraVoid/Aster)**（GPLv3）—— 首页布局、自适应导航和分组设置的设计参考
- **[SukiSU-Ultra](https://github.com/SukiSU-Ultra)**（GPLv3）—— 主题设置界面的 UI 设计参考与种子色调色板选型

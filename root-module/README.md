# SyncClipboard Root Network

维护者为 Erenche（shaklow）。版本和版本号记录在 `module.prop` 中。 [项目源码](https://github.com/shaklow/syncclipboard-xposed) · [更新记录](CHANGELOG.md)

可选的 KernelSU / Magisk 模块。Root 守护进程负责轮询、SignalR、剪贴板上传队列和网络重试。SystemUI 负责 Android 剪贴板、设备状态和本地历史数据库，向守护进程应用 App 设置并接收远端剪贴板状态。只要守护进程已经收到启用配置，SystemUI 重载期间可以继续轮询并处理已接收的上传队列。守护进程重启后，SystemUI 会重新下发配置。

从 v0.1.12 起，配套 APK 通过独立的本地连接订阅状态变化，通知本身不含剪贴板内容。连接正常时每 30 秒核对一次状态，事件到达时立即读取最新快照。旧模块或订阅中断时每秒尝试读取。这里的间隔只用于本地通信，远端轮询仍由守护进程调度。关闭自动同步时停止远端轮询和推送，保留本地控制连接。

支持 Android 10+ 的 arm64 和 x86_64 设备。SyncClipboard Server、WebDAV 和 S3 均支持文本、图片、单文件和文件组，长文本可用附件传输。SyncClipboard Server 支持 SignalR 推送和远端历史同步，包括收藏、置顶、删除和历史附件下载。WebDAV 和 S3 使用轮询。

收到的附件进入本地历史。可粘贴图片或文件的 App 会收到可读取的内容 URI。平面文件组可作为多条剪贴板内容，含目录的文件组可粘贴为 ZIP。长文本会优先写入系统剪贴板，超过应用内粘贴大小限制时可粘贴为文本文件。自动传输受 App 的同步开关和下载大小上限控制。App 内的手动分享与部分预览仍可使用 App 自己的网络连接。

## 构建

在 Linux x86_64 环境安装 Go 1.22+、`zip` 和 Android NDK `28.2.13676358`。设置 `ANDROID_HOME`，或者用 `ANDROID_NDK_HOME` 指向已安装的 NDK。从项目根目录执行：

```sh
bash root-module/build.sh
```

输出位于 `root-module/build/syncclipboard-root-network.zip`。运行 `(cd root-module/daemon && go test ./...)` 可验证本地 IPC、三种后端的附件传输、下载上限及 SignalR。

## 安装和验证

1. 安装同一版本源码构建的 SyncClipboard Xposed APK，并在 LSPosed 中启用 `com.android.systemui` 作用域。
2. 在 KernelSU 或 Magisk 中从存储安装模块 ZIP。按下文的方式启动联网助手，或重启设备。
3. 在 App 的「设置 → 兼容性设置」中开启「使用 Root 联网模块」。配置 SyncClipboard Server、WebDAV 或 S3，「测试连接」应显示 Root 联网模块的结果。
4. 开启自动同步和后台上传、下载。通过系统设置强行停止配套 App，再分别测试手机复制到远端、远端复制到手机。重启 SystemUI 或联网助手后重复测试恢复情况。

S3 自定义域名请填写区域端点（不含桶名）。腾讯云 COS 请关闭「路径风格寻址」，桶名需包含 APPID。旧配置未记录开关时沿用原来的寻址方式，编辑时可手动关闭。请同时更新 App 和 Root 模块至支持 #28 的版本。

模块在每次开机时启动联网助手，助手退出后由启动脚本重启。SystemUI 在自己的设备加密数据目录里只保存临时 socket 地址。两端校验连接对方的 UID，凭据和内容通过连接传递。请在目标设备保持 SELinux Enforcing 的情况下验证本地 socket 连通性。

在 KernelSU 或 Magisk 的模块详情中点「操作」，可以查看版本、维护者和联网助手的进程状态。卸载前可以先在配套 App 中关闭「使用 Root 联网模块」，恢复原有联网方式。

## 热更新

- 支持热安装的 **KernelSU** 会在安装新版 ZIP 后自动启动新版联网助手。安装日志会显示启动结果。 [KernelSU 热安装文档](https://kernelsu.org/guide/module.html#hot-install)
- **Magisk** 会按常规流程暂存新版 ZIP。安装完成后点模块的「操作」，可立即切换联网助手。模块文件在下次正常重启时由 Magisk 应用。首次从旧版升级或管理器未显示「操作」时，也可从主机运行下面的命令。 [Magisk 模块暂存说明](https://topjohnwu.github.io/Magisk/details.html#file-structure)

```sh
adb shell su -c 'sh /data/adb/modules_update/syncclipboard_root_network/hotinstall.sh'
```

切换时已有的本地连接会断开一次，SystemUI 会在后续同步时重连。若设备上的 KernelSU 不支持热安装，按管理器提示重启即可生效。

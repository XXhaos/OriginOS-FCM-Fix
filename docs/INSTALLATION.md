# 安装与使用

## 从旧版升级到 1.4.0

在首页底部打开“关于 → 检查更新”，下载后按系统提示安装。也可以从 [1.4.0 发行页](https://github.com/XXhaos/OriginOS-FCM-Fix/releases/tag/v1.4.0)下载 `OriginOS-FCM-Guardian-1.4.0.apk` 直接覆盖安装。请勿先卸载旧版，以免丢失本地设置。若系统提示签名冲突，请先核对安装包来源。

升级会保留原有开关和应用选择。已开启保护且 Shizuku 仍可用时，Guardian 会自动接续，无需重新开关。若系统要求允许安装来源，确认下载来源后按提示授权，返回继续安装即可。下载失败不会关闭现有保护。

## 首次安装

1. 在 Android 11 或更新版本的主用户空间安装 [Shizuku](https://shizuku.rikka.app/)，通过无线调试或 ADB 启动非 Root 的 shell 服务。
2. 安装[正式 APK](https://github.com/XXhaos/OriginOS-FCM-Fix/releases/latest)，打开 Guardian 并授予 Shizuku 权限。
3. 在应用页面选择需要保护的应用，返回首页打开“FCM推送保护”总开关并确认。

使用 FCM 需要启用 Google Play 服务，且当前网络能够连接 FCM。手机重启后，请在解锁后重新启动 Shizuku。Guardian 会在授权和运行条件恢复后尝试接续已开启的保护。

## 收不到推送时

- **多个应用同时延迟**。从首页进入“FCM Diagnostics”查看 Google Play 服务的连接状态。断线时 Guardian 会自动复查并间隔重试，无需手动切换网络或反复开关保护。部分 Google Play 服务版本可能没有诊断页面。
- **只有一个应用没有通知**。先检查该应用的系统通知权限和应用内通知设置。若近期卸载重装过，请重新确认它仍在保护列表中。连接正常也不能保证每条消息都送达。
- **保护暂不可用**。先查看 Shizuku 是否运行、Guardian 授权是否有效。环境恢复后，已开启的保护会尝试自动接续。

如需排查，在 Shizuku 卡片点击“设置”，滑到最下方，点击“导出日志”保存 JSON。记录发生时间、当时的网络类型和连接状态，有助于区分断线、延迟和通知显示问题。日志中的应用名称和包名会匿名化，不会自动上传。详见[隐私说明](../PRIVACY.md)。

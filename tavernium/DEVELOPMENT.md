# Tavernium 1.8.38 — 本地改进记录

日期：2026-10-24。源码版本 1.8.38，versionCode 50；交接包根目录的两个 APK 仍为 1.8.37，本轮未生成新 APK。

本次按委托范围完善本地代码，保留原作者的收尾工作，不继续新增环境或测试。以下「已实现」指源码改动，不能视为完成出包或实机验收。

## 原交接清单对应状态

| 原条目 | 本次进展 | 交回原作者的部分 |
|---|---|---|
| §5.1 debug 签名 | 按原决定保留配置；已比对原 APK 与本机证书 | 使用原密钥确认覆盖升级，决定正式签名方案 |
| §5.2 更新信任链 | 已实现来源绑定、逐跳同源检查及包名/签名/版本/哈希校验 | 恢复脱敏的更新地址，验证实际清单、下载和安装流程 |
| §5.3 全局明文 | 已限制服务器入口与普通 WebView 初始 HTTP 请求，关闭 HTTPS 页面混合内容 | 完整网络策略及局域网、重定向、扩展兼容性；此项仍是部分完成 |
| §5.4 JS 桥 frame 越权 | 已实现每页随机凭证、闭包保存、同源检查与失效处理 | 在真实酒馆及扩展中确认导出、心跳、通知兼容性 |
| §5.5 后台回复通知 | 已实现默认关闭的开关、事件监听、权限和原生提醒 | 实机确认锁屏、后台、停止生成、点击返回等行为 |
| §5.6 Activity 拆分 | 已抽出 IdleController 与 SystemBars，保留 WebView 回调链 | 实机确认旋转、重建、系统栏与挂机手势 |

包名和下载目录未改；打包、发布与最终验收由原作者继续。

## 已实现

### 回复完成通知

- 主菜单新增「回复完成通知」，默认关闭，由用户主动开启并授予 Android 13+ 通知权限。
- 通过 SillyTavern 的 `getContext()` 与 `MESSAGE_RECEIVED` 接入；兼容 `eventTypes` / `event_types`，延迟初始化采用有上限的重试。
- 过滤首次问候、用户/系统/空消息、静默生成、代写、重复事件及可识别的流式失败、手动停止。
- 依据原生 Activity、屏幕和锁屏状态判断：后台、锁屏、防烧屏挂机时提醒；前台阅读时不提醒。
- 通知只包含通用的完成提示，不传输角色名或回复正文；回到前台清除提醒，点击提醒会解除挂机遮罩。
- 独立通知渠道，可从应用中的设置入口跳转到系统通知设置。

主要代码：`ReplyNotifier.java`、`assets/reply-notifications.js`，由 `MainActivity` 接入生命周期和菜单。

### 网页原生接口

- 新增 `BridgeSession`：每次顶层导航生成新的 256 位随机凭证，导航、渲染进程销毁、Activity 销毁时旧凭证失效。
- 凭证只保存在注入脚本闭包中；`saveBlob`、`noteNetActivity`、`replyReady` 都必须提供当前凭证。
- 页面信任边界改为同源（协议、主机、有效端口），并在脚本执行时再次校验顶层窗口和来源。
- 通知跨线程投递后再次验证凭证，避免页面切换后执行旧回调。

### 更新链路

- 清单来源允许 HTTPS 或回环/局域网 HTTP；下载地址必须绑定实际拉取的清单且与其同源。
- 清单与 APK 都禁用自动重定向，最多手动跟随五次同源跳转，每次跳转在联网前检查。
- 解析后的相对下载地址按实际清单 URL 解析，跨源条目被移除。
- 缓存复用和下载完成后都强制验证包名、签名、版本；清单提供 SHA-256 时必须匹配。
- 拒绝空证书集合、无效哈希和超大 APK（上限 128 MiB），失败时清理半截文件。
- 安装入口再次核对包名与证书；移除了签名校验失败后仍能继续安装的按钮。
- 修正 URL 工具将 `fc` / `fd` 开头域名误判为 IPv6 私有地址的问题，补齐标准 IPv6 解析。

签名配置、applicationId、`下载/SillyTavern/` 目录名称未更改。

### 服务器连接与账号凭据（最后一批）

- 新输入及已保存的服务器地址统一校验：公网使用 HTTPS；HTTP 仅接受私有/回环 IP、link-local 或 `localhost`。不依赖域名的 DNS 解析结果判断内网。
- WebView 普通初始 HTTP 请求遇到公网地址时返回明确的阻止响应；HTTPS 页面关闭混合 HTTP 内容。应用内顶层导航按同源判断。
- 原生缓存与下载请求只对配置的服务器同源地址附加 Basic 凭据；带凭据时禁用自动重定向，避免将认证头带到下一站。
- 主文档预取也限定为同源，并禁用自动重定向；WebView 的认证回调增加服务器主机和当前主页面检查。
- 「慢域名黑名单」提示改为读取实际超时时长，目前为 30 分钟，移除旧的六小时文案。

兼容性变化：原有公网 HTTP 配置需要改为 HTTPS；使用自定义内网域名（含 `.local`）的 HTTP 配置需要改为私有 IP 或 HTTPS。带 Basic 凭据的直连下载若返回重定向，目前会报告下载失败，需原作者按实际服务器决定后续处理。页面预取失败仍会回退 WebView。

### 挂机与系统栏整理

- 将遮罩、手势、提示计时和旧设置迁移移入 `IdleController`；Activity 继续负责 WebView 回调与帧率设置。
- 暂停时取消提示任务，重建网页时移除旧遮罩，销毁时清除任务、视图、Activity 和监听器引用。
- 修正系统取消滑动手势时可能误解除挂机的问题，损坏或无效的挂机设置恢复为关闭状态。
- 导航栏控制移入不持有 Activity 的 `SystemBars`，旧系统恢复导航栏时保留原有全屏标志。

## 此前已完成的验证

以下结果来自最后一批「服务器连接与账号凭据」改动之前的代码快照。最后一批只人工检查源码和差异，没有重新运行测试、SDK 编译或打包；请勿把下列通过数量视为当前最终源码的完整验证结果。

- 此前一次已完成的 Windows 检查：**516 项断言通过，0 失败，0 失败测试进程**（包含挂机拆分与系统栏检查）。
- 明确跳过两组 Linux `/proc` 专属检查，其余性能解析、统计和日志测试均执行；不能据此声称完整 Linux 基线通过。
- 真实 Android SDK 36 的 `android.jar` 编译检查通过（只编译应用源码，不混入 Android API 桩）；此前也在 SDK 37 上编译过。
- 真实 Activity 生成的脚本被交给 Node 执行，验证网络心跳、Blob 下载和通知共享认证闭包，以及跨站/子 frame 拒绝注入。
- 更新测试使用本机 HTTP 服务器覆盖跳转、缓存复用、包名、证书、版本、哈希和取消状态。
- Windows 原来的五项缓存失败已定位为测试持有未关闭文件流；关闭测试资源后通过，应用缓存实现未因此改动。

离线验证：

```powershell
python verification/run_verify.py

# 可选：同时对实际 Android SDK 编译
python verification/run_verify.py --android-jar '<Android SDK 目录>/platforms/android-36/android.jar'
```

Linux 可继续使用 `bash verification/run_verify.sh`，或直接运行 Python 入口；`--require-proc` 要求系统具有 `/proc`，否则返回失败。每次结果独立保存于 `verification/results/run-*/`。

## 原作者收尾事项

- 尚未完成 Gradle 构建、R8、APK 打包及设备上的真实酒馆通知测试。接手者使用自己的 Android SDK 与构建环境；`local.properties` 是本机配置，不随源码交接。
- 设备验证应覆盖：Android 13+ 允许/拒绝通知、系统关闭独立渠道、后台/息屏/锁屏/防烧屏挂机、流式停止/报错、点击提醒返回聊天、原有 Blob 导出。
- 保活仍受系统后台策略影响；进程被终止或页面暂停时，提醒可能延后或无法触发。
- `usesCleartextTraffic=true` 仍保留，以兼容局域网酒馆。当前限制覆盖服务器入口和普通 WebView 初始请求，并非覆盖整个网络栈；重定向、Service Worker、WebSocket 及独立原生请求仍需统一审查。没有使用无效的 NSC 网段配置。
- WebView 的 HTTP 认证接口/缓存以 host、realm 为边界，当前回调检查不能完整区分子 frame 的协议和端口；同主机跨端口认证行为仍由原作者确认。带认证的重定向下载及原生登录 Cookie 的文档预取兼容性也需复核。

本轮后续按用户最新要求采用代码先行、小步改进的方式，不继续准备构建环境或追求完整验证，也不要求本轮完成整份交接清单。

## 覆盖升级前必须处理的签名兼容性

已实际比对证书：交接包的 1.8.37 release APK 与本机默认 debug keystore 的证书不同。交接文档只保留这一结论，不附本机路径或证书指纹。

虽然两者都使用 debug 签名，密钥口令相同并不代表证书相同。按当前配置直接在本机出包，会使用本机证书，不能覆盖由原证书签名的安装版本。保留原有应用数据的覆盖升级需要原 keystore；本轮没有替换签名、卸载应用或安装测试包。

**后续（2026-12-20）**：原 debug keystore 已找回并放入被 `.gitignore` 忽略的 `keystore/tavernium-debug.keystore`（证书 SHA-256 `35fdb2af…fcf8`，与旧 debug 版一致）。`app/build.gradle` 的 debug 签名配置在检测到该文件时自动启用，debug 2.1.5 已用它签名发布，可覆盖 2.1.2/2.1.3-debug 并保留数据。

## 接口依据

- [SillyTavern 官方扩展事件说明](https://docs.sillytavern.app/for-contributors/writing-extensions/#events)
- [SillyTavern 当前 getContext 实现](https://github.com/SillyTavern/SillyTavern/blob/release/public/scripts/st-context.js)
- [Android 通知运行时权限](https://developer.android.com/develop/ui/views/notifications/notification-permission)

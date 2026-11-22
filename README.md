# Tavernium

把你自己搭的 SillyTavern（酒馆）装进 Android 手机，当成一个真正的 App 来用。

Tavernium 不是又一个 AI 聊天应用，它更像一个转接头：酒馆还是你原来那个酒馆，服务器那边什么都不用改，Tavernium 只负责补上手机浏览器做不到的四件事。

你的角色卡和聊天记录都还在你自己的服务器上。应用没有任何第三方库，也没有广告和统计 SDK，安装包只有 227 KB。代码以 [AGPL-3.0](https://www.gnu.org/licenses/agpl-3.0.html) 开源，协议细节见文末。

## 和用手机浏览器有什么不同

| 你在做什么 | 用手机浏览器 | 用 Tavernium |
|---|---|---|
| 等回复时切出去回个消息 | 浏览器被系统冻结，回复断在半截 | 回复继续生成（个别机型需关闭电池优化） |
| 挂着等一条长回复 | 屏幕一直亮着，OLED 屏久了会烧出输入框和侧边栏的残影 | 切到纯黑挂机画面，不烧屏，屏幕本身几乎不耗电 |
| 导出聊天记录 | 文件存在浏览器自己的目录里，文件管理器找不到 | 直接存进手机的「下载」文件夹 |
| 锁屏等回复 | 只能靠页面里的提示音，锁屏后完全不知道 | 回复完成后发一条系统通知（需手动开启） |

## 它不做什么

- 不提供模型、API Key 或任何云服务，这些都在你的酒馆里配置
- 只保证酒馆本体能正常使用，不保证所有第三方扩展都兼容

## 安装

你需要：

- 一个已经跑起来的 SillyTavern（电脑、服务器、NAS 都行）
- 手机能用浏览器打开它，比如 `http://192.168.1.10:8000`
- 一台 Android 7.0 或更高版本的手机

> 鸿蒙（HarmonyOS）5.0 及以上不支持安装 APK，装不了这个应用。鸿蒙 4.x 及以下、以及 EMUI 可以正常安装。

步骤：

1. 到 [Releases](https://github.com/flashsky1024/tavernium/releases) 下载最新的安装包，文件名形如 `tavernium-release-2.0.11.apk`
2. 在手机上打开安装包。如果系统提示不允许安装未知来源的应用，按提示允许即可
3. 打开 Tavernium，填入你平时在浏览器里访问酒馆用的地址

### 服务器地址的规则

- 局域网地址（如 `192.168.x.x`、`10.x.x.x`）：`http://` 和 `https://` 都可以
- 组网地址（`100.64.0.0/10`，Tailscale、ZeroTier 这类工具用的就是这一段）：同样放行 `http://`
- 公网地址（域名或公网 IP）：只能用 `https://`，填 `http://` 会被拒绝

这是刻意的设计。http 不加密，你的聊天内容和登录密码在传输途中都是明文，中间经过的路由器、运营商、公共 Wi-Fi 都能看到，甚至能篡改。局域网是你自己的网络，风险可控，所以放行；公网上不行。

公网上确实需要走 http 时（比如自建的反代没配证书），被拒绝的当下会弹一次确认，同意后只记住这一个地址——协议、主机、端口三者都要对上才放行，不会顺带放宽其他公网地址，也不会放宽应用自身的更新下载链路。记错了可以在「网络与账号 → 已信任的明文地址」里删掉。

地址填错、或者服务器当时没开，页面顶部会出现一条「连不上服务器 · 修改地址 / 重试」。点「修改地址」直接改，不需要清除应用数据。

## 使用说明

### 后台保活：切出去也不断

切到其他应用时，Tavernium 会让酒馆网页以为自己还在前台，回复照常生成。

保活期间通知栏会有一条常驻通知，它能降低应用被系统清理掉的概率，属于正常现象。应用只在和服务器通信时短暂阻止手机休眠，空闲时立刻放开，不会一直耗电。

如果切出去还是会断：有些手机的省电策略很激进，会直接冻结后台应用，这时保活会失效，需要到系统设置里把 Tavernium 加入电池优化白名单。各品牌叫法不一样，常见的有「电池优化」「后台耗电管理」「允许后台活动」。

### 防烧屏挂机：等回复时让屏幕黑下来

挂机时，应用画面会被一层纯黑遮住，底部导航栏也会一起隐藏。

为什么是纯黑：OLED 屏（目前多数中高端手机用的都是）显示黑色时，像素是直接熄灭的。不发光就不会老化，也就不会烧屏，屏幕本身也几乎不耗电。这比调低亮度更彻底。

挂机期间回复照常生成。打开了回复通知的话，回完会提醒你。

想回来时，按住屏幕往上滑，滑过大约五分之一屏幕高度就会解除，滑动时能看到进度。随手点一下不会解锁。这套手势参考了 iQOO 游戏空间。

触摸屏幕时会亮起 5 秒提示文字，位置每次随机错开，避免同一块屏幕被反复点亮。

### 状态栏常显：随时看到时间

默认是沉浸全屏，顶部状态栏隐藏。想随时看时间、电量、信号，可以在「显示设置 → 状态栏」切到常显，立即生效，不用重启。

常显时页面会自动让出状态栏的高度，时间不会盖住酒馆顶栏。进入黑屏挂机后状态栏会被强制隐藏——那几个白色图标正好是最容易烧出残影的位置；退出挂机后自动恢复成你选的状态。

### 回复通知：锁屏也知道角色回了

默认关闭，需要在应用菜单里手动打开。Android 13 及以上会请求通知权限，允许即可。

- 只在你看不到聊天界面时提醒：应用在后台、手机锁屏或挂机时
- 只在角色真正回完一条消息时提醒。开场白、你自己发的消息、系统消息、空消息、静默生成（不显示在聊天里的后台生成）、代写、重复触发、能识别出的生成失败和手动停止，都不会触发
- 通知里只有一句通用提示，不含角色名和回复内容，锁屏时旁边的人看不到你在聊什么

### 第三方登录：Discord、SSO 门户

酒馆如果开了单点登录（SillyTavern 前面套 Authentik、Keycloak、Cloudflare Access，或者登录页上有「用 Discord 登录」），登录流程会在应用内走完，不会甩到系统浏览器。

原因很直接：OAuth 的登录态是 cookie，落在哪个浏览器就归哪个浏览器。把授权页丢给 Chrome，授完权回应用还是未登录，等于白登一次。

内置放行的域名：

```text
discord.com  discordapp.com  cloudflareaccess.com
accounts.google.com  github.com
login.microsoftonline.com  appleid.apple.com
```

自建的单点登录用自己的域名，需要手动加一次：

```text
网络与账号 → 登录域名 → 添加
```

填域名就行（`auth.example.com`），粘整条登录地址也能识别，会自动去掉协议、端口和路径。加完之后，跳转到这个域名的登录页会留在应用内。

两点说明：

- 只在**主页面跳转**时放行。这些页面拿不到 `TavernKeep` 原生接口——接口按文档来源开关，只有酒馆自己的页面才有
- 其他站外链接仍然交给系统浏览器，这条没变

**Passkey 用不了。** Cloudflare Access 支持用 Passkey（指纹 / 面容）登录，但这项能力在 WebView 里没有可用路径：WebAuthn 要求应用与登录域名双向声明（`assetlinks.json`），第三方站点不会为我们的签名做声明，请求会被服务端拒绝，改 UA 或加开关都绕不过去。

页面提示「This browser does not support passkeys」时，点下面的「Back to sign in」或「Sign in another way」，改用邮箱验证码、Google 或其他方式登录——这些在应用内都能走完。如果站点只开了 Passkey，需要管理员在 Cloudflare Access 里补一种登录方式。

应用检测到这句提示时会弹一次说明，不是每次刷新都弹。

### 导出文件

在酒馆里导出的聊天记录等文件，会直接存进手机的「下载」文件夹，任何文件管理器都能找到。文件名里不能用的字符会被自动清理。

### 应用内更新

Tavernium 自带更新功能。更新包下载后会核对包名、签名证书、版本号和 SHA-256 校验值。签名证书对不上就拒绝安装，防止装上被人替换过的安装包。

正式版和调试版也可以互相安装。两者使用不同包名与签名，Android 会把它们当作两个独立应用：安装另一版本时不会覆盖当前版本，设置、缓存和登录状态也不会共享；不再需要其中一个时，可以手动卸载。

第一次更新时，系统可能会询问是否允许 Tavernium 安装应用，允许即可。

### 遇到问题

内置诊断可以实时查看帧率、卡顿、内存占用和加载失败的资源。遇到卡顿、白屏或者有东西加载不出来，可以一键把运行日志和崩溃记录打成一个 zip 放到「下载/SillyTavern/」，[提 Issue](https://github.com/flashsky1024/tavernium/issues) 时附上。日志按 1.5MB 滚动，最多保留 3 份，不会无限占用空间。

如果应用启动就闪退，也不需要清除数据：

- 崩溃堆栈会自动写到 `Android/data/io.github.flashsky1024.tavernium/files/perf/`，文件以 `crash-` 开头，应用打不开时也能用文件管理器或电脑取走。
- 连续两次启动失败会自动进入**安全模式**：跳过保活服务、缓存加速等外围功能，先让界面能起来。
- 连续三次仍失败会自动进入**自动修复**：清掉网页缓存、Cookie、localStorage 和本应用的磁盘缓存，保留服务器地址与各项设置，聊天记录在服务端不受影响。代价是可能需要重新登录酒馆。
- 「调试与诊断 → 导出日志（含崩溃记录）」会把当前与轮转的运行日志、最近 5 份崩溃记录打成一个 `tavernium-logs-*.zip`，包里附一份 `README.txt` 写明版本、机型和导出时间，反馈问题时更方便。

## 权限说明

| 权限 | 用途 |
|---|---|
| 网络 `INTERNET` | 连接你的酒馆服务器 |
| 防止休眠 `WAKE_LOCK` | 和服务器通信时短暂阻止休眠，空闲立即释放 |
| 前台服务 `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE` | 后台保活，通知栏的常驻通知来自这里 |
| 通知 `POST_NOTIFICATIONS` | 回复完成通知（Android 13 及以上需要） |
| 忽略电池优化 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 请求加入电池优化白名单，减少被系统冻结 |
| 安装应用 `REQUEST_INSTALL_PACKAGES` | 应用内更新时打开系统安装器 |
| 存储 `WRITE_EXTERNAL_STORAGE`（仅 Android 9 及以下） | 把文件存进「下载」文件夹 |

不涉及定位、通讯录、相机、麦克风这类权限。

## 已知限制

1. 为了能连局域网里的 http 酒馆，应用整体允许未加密的 http 连接（`usesCleartextTraffic=true`）。你填的服务器地址和页面里的普通请求都会被检查，但重定向（页面跳转）、Service Worker、WebSocket 这几条路径还没有逐一收紧。
2. 回复通知依赖页面在后台还能运行脚本。系统把应用深度冻结时，通知会延迟或丢失。
3. 只能连一个服务器、一个账号，不能在多个酒馆之间切换。
4. 只为个人自建场景优化，不做多用户、主题系统和插件市场。
5. targetSdk 停在 34，没有跟进到 35/36。Android 15 开始强制「边到边」显示（画面延伸到状态栏和导航栏下面），会影响现有的全屏和沉浸模式。这不影响在 Android 15、16 的手机上安装使用。
6. 鸿蒙 5.0 及以上（HarmonyOS NEXT 路线）移除了 AOSP 兼容层，不支持安装 APK，本应用无法运行。鸿蒙 4.x 及以下和 EMUI 不受影响。要支持鸿蒙新版只能基于 ArkTS 重写，或者依赖第三方容器虚拟化运行（稳定性更差）；而且那边的后台管控比 Android 更严，没有「无类型常驻」这回事。

---

以下内容写给想了解实现或自己编译的人，只想用的话可以不看。

## 工作原理

Tavernium 是一个适配层，不是客户端。它不重写前端，而是在 WebView 这一层做补偿：注入脚本、拦截请求、接管下载、伪造页面可见性。

**后台保活**：在页面脚本执行前注入 JS，改写 `document.visibilityState`、`document.hidden`、`document.hasFocus`，并拦截 `visibilitychange`、`webkitvisibilitychange`、`blur`、`pagehide` 事件，让前端一直认为自己在前台。配合 `KeepAliveService` 前台服务，按需持有 `PARTIAL_WAKE_LOCK`。这是骗过前端，不是阻止系统休眠，所以挡不住系统层面的深度冻结。

**防烧屏**：在 WebView 上盖纯黑遮罩，同时把 WebView 设为 `INVISIBLE` 停止合成、帧率压到最低。导航栏由系统绘制在窗口外，遮罩盖不住，所以单独调用 `WindowInsetsController.hide(navigationBars())` 隐藏（API < 30 用 `SYSTEM_UI_FLAG_HIDE_NAVIGATION`）。解锁阈值为屏高的 22%，不低于 200dp。

**下载**：接管两条链路。页面里的 `a.download`（含 `blob:` URL）由注入脚本拦截点击，把 Blob 读成 base64 经 JS 桥交给原生；服务端 `Content-Disposition` 触发的下载由 `WebView.setDownloadListener` 接管。两条链路共用一个写盘函数，文件名统一消毒（去掉路径分隔符、控制字符、前导点，超长截断但保留扩展名）。API 29+ 走 MediaStore，低版本写公开下载目录。

**回复通知**：注入脚本监听 SillyTavern 的 `MESSAGE_RECEIVED` 事件，经 JS 桥把「生成完成」交给原生，原生按当前状态（后台 / 锁屏 / 挂机）决定是否发通知。

**页面加载**：

```text
onCreate
  └─ 并行预解析服务器域名，避免首个请求等 DNS
  └─ 创建 WebView
      └─ shouldInterceptRequest
          ├─ 同源 HTML → 拉取文档 → 在 <head> 后注入脚本 → 明文交还 WebView
          ├─ 静态资源 → 命中磁盘缓存直接返回，未命中则回源并写缓存
          └─ 非同源 → 直接放行给 WebKit
      └─ onPageStarted / onPageFinished → 计时、注入心跳脚本、生成桥凭证
```

**缓存**：只存响应 body，`Content-Type` 和 CORS 头在返回时重建。不能把 `Content-Encoding` 一起交还，否则 WebView 会二次解码失败。预取超时的慢主机会进 30 分钟黑名单，避免反复等待。

**JS 桥**：`addJavascriptInterface` 注入的对象在每个 frame 里都存在，包括跨域 iframe，而接口本身拿不到调用方是哪个 frame。因此：

- 每次顶层导航生成一个新的 256 位随机凭证，只放在注入脚本的闭包里
- 桥方法必须携带当前凭证，否则拒绝
- 调用来源还要再过一遍同源检查（协议 + 主机 + 有效端口）

跨域 iframe 拿不到主文档闭包里的变量，也就调不了桥。

**更新信任链**：清单（JSON）与 APK 同源绑定、逐跳校验，下载后核对包名、签名证书、版本号、SHA-256。信任根是签名证书而不是清单里的哈希：哈希和 APK 地址来自同一份清单，清单被篡改时哈希也会被一起改掉。

## 代码结构

14 个 Java 文件，共 7,734 行，零第三方依赖，只用 Android 框架 API 和 JDK。

| 文件 | 职责 |
|---|---|
| `MainActivity.java` | 胶水层：WebView 装配、对话框、下载、JS 桥、生命周期 |
| `CacheManager.java` | `shouldInterceptRequest` 的磁盘缓存、慢主机探测、预取线程池 |
| `PerfMonitor.java` | 帧率、长任务、内存探针与报表 |
| `UpdateManager.java` | 清单拉取、下载、签名校验、拉起安装器 |
| `IdleController.java` | 防烧屏挂机状态机（遮罩、手势、计时） |
| `PerfLog.java` | 有界环形日志 |
| `TextKit.java` | 文件名消毒、MIME 转扩展名、URL 缩短 |
| `UrlKit.java` | origin 解析、同源判定、私有网段判定 |
| `KeepAliveService.java` | 前台服务与通知 |
| `HtmlInjector.java` | 在 HTML `<head>` 后注入脚本 |
| `ReplyNotifier.java` | 回复通知渠道与权限 |
| `ApkProvider.java` | 零依赖 FileProvider，只暴露 updates 目录 |
| `SystemBars.java` | 导航栏隐藏与恢复 |
| `BridgeSession.java` | JS 桥的按页随机凭证 |

## 自己编译

需要 JDK 17+ 和 Android SDK 36。

```bash
./gradlew assembleRelease
```

产物在 `app/build/outputs/apk/release/tavernium-release-<version>.apk`。

- release 构建前必须准备好 `keystore.properties`，缺少时 Gradle 会直接报错，不会悄悄改用调试签名。签名是更新校验的信任根，签名一旦和已安装的版本不一致，应用内更新会拒绝，Android 也不允许覆盖安装。与其装的时候才发现，不如构建时就停下来。
- debug 构建的包名带 `.debug` 后缀、版本名带 `-debug`，可以和正式版同时安装，数据互相隔离。
- 自己签名的 release 版和官方版签名不同，两者不能互相覆盖安装，想换回官方版需要先卸载。

## 测试

```bash
cd verification && python3 run_verify.py
# 734 项 PASS，0 FAIL
```

不需要 Android SDK，有 JDK、Node.js 和 Python 3 就能跑：

- `gen_stubs.py` 生成最小的 Android API 桩（Activity、WebView、SharedPreferences 等）
- 桩、真实源码和测试一起用 `javac` 编译，在 Java 侧跑单元测试
- 注入页面的 JS 脚本单独抽出来，交给 Node 做行为验证
- 加上 `--android-jar <android.jar 路径>` 可以用真实 SDK 再编译一遍，确认没有依赖桩造成的假象

## 项目信息

| 项 | 值 |
|---|---|
| 版本 | 2.0.11（versionCode 63） |
| 包名 | `io.github.flashsky1024.tavernium`（debug 版为 `io.github.flashsky1024.tavernium.debug`） |
| 系统要求 | Android 7.0（API 24）及以上 |
| targetSdk / compileSdk | 34 / 36 |
| 语言 | Java 17 |
| 安装包 | release 245,284 字节（约 240 KB），debug 1,148,814 字节（约 1.1 MB） |
| CPU 架构 | 不限，纯 Java，没有 native 库 |
| 签名证书 | `CN=Tavernium, O=flashsky1024`，4096 位 RSA，有效期至 2054 年 |

## 致谢

以下两位在 Discord 上帮忙排查问题，并借助 GPT 协助定位与修复了若干 bug：

- **赛博街溜子**
- **咖喱杯面真好吃**

如果这份名单漏了谁，欢迎提 Issue 提醒补充。

## 许可

Copyright (C) 2026 flashsky1024

[AGPL-3.0](https://www.gnu.org/licenses/agpl-3.0.html)。用大白话说：

- 下载安装、日常使用：没有任何义务
- 自己改代码、自己编译、自己用：也没有义务
- 把安装包（改没改都算）分发给别人：需要提供对应的源代码，并继续使用 AGPL-3.0
- 把改过的版本做成网络服务给别人用：需要向使用者提供修改后的源代码

选 AGPL 的原因：这个项目本身就是「把别人的 Web 服务包起来」，如果将来有人把它改成托管服务对外提供，改动应该回流到社区。

以上只是通俗解释，不构成对协议的补充或修改。完整条款见仓库根目录的 [LICENSE](LICENSE) 文件；许可权利义务一律以该原文为准，作者保留对本文档表述的解释权。

### 关于以其他许可分发

本项目的著作权由作者一人持有，代码不含任何第三方依赖（只用 Android 系统 API 与 `java.*`），因此作者可以在 AGPL-3.0 之外，另行以其他条款授权同一份代码。这属于著作权人本来就有的权利——AGPL 约束的是使用者，不是作者本人。

需要说明的是，**这种另行授权不会影响任何人已经获得的副本**：通过本仓库取得的版本，其授权始终是 AGPL-3.0，作者既不能也不会收回——已经发出的历史版本也不例外。另行授权只针对新的分发。若需要在 AGPL-3.0 之外的条件下使用本项目，可联系作者。

外部贡献的代码按 [CONTRIBUTING.md](CONTRIBUTING.md) 中的条款授权，以保证上述安排在未来仍然成立。

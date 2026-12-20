# Magpie 手机端：原版核心与供应商插件

开源仓库：<https://github.com/ThreeBody6666/relay-route-mobile>

本项目是本地 Android 包装与适配，不是 Magpie 官方 Android GUI 发行版。Magpie 与 Bun 的许可证和来源记录在 `runtime/` 下的 manifest 与 `licenses/` 目录中。

本项目现在使用 **Magpie 0.1.6858 原版核心和原版 Web 管理界面**，Android App 提供本机引擎进程、前台通知、连接设置和 WebView。原先「中转站 + Java 网关」不再是主入口；原有配置、Keystore 和源码保留，不自动导入或启动旧网关。

## 供应商与账号

- **供应商**提供可调用的模型，来源可以是 API Key、订阅账号或供应商插件。
- **账号与额度**属于供应商。只有插件或平台提供相应查询时，才能显示剩余额度、窗口和重置时间；不把所有 Agent 的订阅额度当作通用 API 余额。
- **供应商插件**负责认证、模型列表和实际请求；有些还提供套餐和额度信息。支持范围由插件实现、平台接口及所需命令行工具决定。
- Agent 管理页已从手机端入口移除，供应商、账号、用量、插件市场和设置继续使用原版页面及 API。

## 当前验证结果与边界

- Linux arm64 原版 Magpie + Bun：实际安装本地 OpenCode 格式供应商测试插件，识别供应商/模型，并完成 `网关 → 插件 fetch → 响应` 的完整请求。测试插件完全在本机返回固定响应，不使用真实账号或消耗额度。
- Android arm64 原版 Magpie：在当前 Ubuntu/proot 环境直接执行并启动原版 Web 管理页、网关和管理 API 成功。
- **Android Bun 1.4.2 的 `--version` 成功，但执行 JavaScript 在当前 proot 环境 SIGABRT。尚未验证真实 APK 沙箱中的运行结果。不能据此宣称 Android 供应商插件全部可用。**
- APK 启动时实际执行 JavaScript 自检。失败时显示持续提示；可以连接下述已验证的 Ubuntu 原版服务使用插件，不会悄悄退回旧 Java 网关。
- 没有安装或操作手机应用，没有进行真机视觉验收或真实账号登录。
- Claude 等依赖供应商 CLI 的插件，还需要可在对应环境运行的 CLI；App 内未附带所有平台的客户端。

## Android 安装与使用

产物：`build/RelayRoute.apk`，构建时复制至 `/sdcard/Download/DSH-Go/RelayRoute.apk`。沿用 `io.relayroute.mobile` 包名及原签名；请保留 `.signing/relayroute.keystore`。

1. 覆盖安装后打开 App，本机引擎自动启动，配置位于 App 私有的 `magpie-home` 目录。
2. 在原版「供应商」页添加 API 供应商，或在「插件」安装所需供应商插件，再按该插件流程登录账号。
3. 在供应商和用量页面查看实际提供的模型、套餐和额度。
4. 在「路由组」组合模型，再从原版网关页面复制客户端配置。
5. 顶部「连接」提供本机引擎、其他服务、重连、停止和浏览器入口。停止引擎会中断正在处理的请求，但保留配置。

本机管理端为 `http://127.0.0.1:3470/`，网关为 `http://127.0.0.1:3471/v1`。旧网关曾使用 3425；现有客户端需要改为新地址并使用原版页面显示的模型 ID 和凭据。

App 为本机管理端生成随机私有管理密钥，原版服务将启动链接换成 HttpOnly Cookie；不把该密钥写入日志。其他服务只保存根地址，登录在原版页面完成。非本机 HTTP 地址会被拒绝，请使用 HTTPS。

新管理 WebView 不提供旧 `RelayApp` JavaScript 桥，不读取旧 Vault。外部登录通过用户点击后打开系统浏览器；需要时把完整回调地址粘回原版页面。旧自定义 OAuth 回调不再执行旧网关流程。

本机 HOME/XDG 与旧配置隔离。账号功能在该私有目录内启用，以便使用用户主动添加的插件账号；系统 Keychain 访问关闭，不扫描其他 Android App 的私有数据。可执行文件从安装器提取到只读的 `nativeLibraryDir`，关闭原版核心自动更新；更新引擎需要重新构建 APK。

## 可选：Ubuntu 原版服务

项目已准备校验过的 Linux arm64 Magpie 与 Bun，不依赖全局安装。该服务的配置也使用独立目录，不继承 Codex、DSH 或其他 Agent 的登录路径。

在项目根目录运行：

```sh
python3 tools/magpie_runtime.py check
python3 tools/magpie_runtime.py start
```

`start` 在前台运行，结束终端或 Ctrl-C 会停止服务。另一个终端可用：

```sh
python3 tools/magpie_runtime.py status
python3 tools/magpie_runtime.py login-url
python3 tools/magpie_runtime.py stop
```

`login-url` 只在明确调用时输出私有登录链接，勿分享。管理端 `http://127.0.0.1:3474/`、网关 `http://127.0.0.1:3475/v1`，与 APK 本机端口分开。App 中选择「连接其他可信服务」，填写 3474 的管理根地址，再在原版登录页使用该链接的管理密钥。

脚本校验二进制摘要，启动前检查端口；停止时核对进程的可执行文件与启动时间，不向其他进程发送信号。验证用的临时服务均已停止；构建不会自动启用常驻服务。

## 构建

公开仓库不提交 APK、本机签名和官方引擎大二进制。首次构建前，请按 `runtime/android/manifest.json` 中的固定版本、`sourceUrl` 和校验值准备以下文件：

```text
runtime/android/lib/arm64-v8a/libmagpie.so
runtime/android/lib/arm64-v8a/libbun.so
```

`libbun.so` 是 Bun 官方 Android arm64 压缩包中的 `bun-linux-aarch64/bun`，解压后重命名。`tools/package_magpie_runtime.py runtime/android --check` 会校验 SHA-256、ELF64/AArch64 和许可证，校验不通过时构建会直接停止。

无需 Gradle 或 Flutter：

```sh
./build.sh
```

构建前先由 `tools/package_magpie_runtime.py` 校验固定版本、SHA-256、ELF64/AArch64、库路径和许可证，再把真实核心与 Bun 打包。缺少任一引擎或摘要不匹配时直接失败，不输出缺少引擎的空壳包。

- JDK：`/usr/lib/jvm/java-21-openjdk-arm64`
- Android SDK：`/root/android/plat/android-13/android.jar`
- build-tools：`/root/android/bt/android-14`
- aapt2/zipalign：`/root/android/termux/ext/data/data/com.termux/files/usr`
- APK：arm64-v8a，最低 Android 8 / API 26，目标 API 33。

`JAVA_HOME`、`ANDROID_JAR`、`ANDROID_BUILD_TOOLS`、`TERMUX_PREFIX` 可覆盖环境路径。真实引擎使安装包显著大于旧版轻量 Java 网关。

## 可复现验证

```sh
python3 test/runtime_smoke.py
python3 test/runtime_smoke.py --android
python3 tools/package_magpie_runtime.py runtime/android --check
```

Linux smoke 测试安装 `test/provider-fixture.mjs` 到临时 HOME，验证管理鉴权、Cookie、供应商发现与插件请求；Android smoke 如实报告 Bun 脚本失败，同时验证核心 HTTP。所有临时进程都会停止，不接触用户账号。

纯 JVM 端点测试：

```sh
RR_JDK="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-arm64}"
RR_TEST_DIR=$(mktemp -d /tmp/magpie-tests.XXXXXX)
"$RR_JDK/bin/javac" --release 8 -d "$RR_TEST_DIR" \
  src/io/relayroute/mobile/MagpieEndpoint.java \
  test/MagpieEndpointTest.java
"$RR_JDK/bin/java" -cp "$RR_TEST_DIR" \
  io.relayroute.mobile.MagpieEndpointTest
```

旧核心的 35 项 JVM 回归测试仍保留，说明见 `artifacts/README-before-magpie-core.md`。旧签名 APK 保存在 `artifacts/RelayRoute-before-magpie-core.apk`；该文件用于保留升级前版本，不代表 Android 安装器允许无损降级，不要为回退而卸载并清空数据。

## 上游版本与许可证

- Magpie 原作者：yetone — https://github.com/yetone/magpie
- Magpie 源码：https://github.com/yetone/magpie
- 固定发行版本：https://github.com/yetone/magpie-releases/releases/tag/v0.1.6858
- Bun 作者：Oven 团队 — https://github.com/oven-sh/bun
- Bun 固定版本：https://github.com/oven-sh/bun/releases/tag/bun-v1.4.2
- Android 来源及校验：`runtime/android/manifest.json`
- Linux 来源及校验：`runtime/linux-manifest.json`
- 许可证：`runtime/android/licenses/`；同样会随 APK 打包。

本项目是本地 Android 包装与适配，不是上游官方 Android GUI 发行版。插件测试使用明确标识的本地 fixture，不表示已经测试所有社区插件或登录过任何真实订阅账号。

## 致谢

- 感谢 **yetone** 创作并开源 Magpie。
- 感谢 **Oven** 团队开发 Bun。
- 本项目保留并分发上游 MIT 许可证与第三方声明；Android 包装层代码采用 MIT 许可证。

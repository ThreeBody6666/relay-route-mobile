# Magpie 手机端 · RelayRoute 网关

Android 本地 AI 网关，把多个 OpenAI 兼容的中转站和同一站点的多个 API Key 汇成一个本地地址，供 Codex 等客户端连接。

- 同一个模型 ID 出现在多个中转站时自动组成路由组。
- 请求前按 **余额** 和 **冷却/限流状态** 排序线路：余额为正且未冷却的线路优先，余额高的优先；余额不足或 429 冷却中的线路排到后面。
- 请求失败（401/402/403/404/429/5xx/连接失败）时自动切换到下一条线路；一旦已经向客户端输出了内容就不再中途切换，避免重复回答。
- 原生转发 `/v1/responses`、`/v1/chat/completions` 等 OpenAI 兼容路径；上游不支持 `/responses`（404/405 或明确报不支持）时，自动把 Codex 的 Responses 请求转换为 Chat Completions，并把回复/工具调用转换回 Responses 事件。
- API Key 用 Android Keystore AES-GCM 加密保存；网关只监听 `127.0.0.1`，所有请求都要携带本地 Token。

## 构建

项目不依赖 Gradle/Flutter，直接用 Android SDK 工具构建：

```sh
./build.sh
```

产物是 `build/RelayRoute.apk`，并会复制到 `/sdcard/Download/DSH-Go/RelayRoute.apk`。签名密钥保存在 `.signing/relayroute.keystore`（已加入 `.gitignore`，请保留它，后续覆盖安装需要同一个签名）。

构建环境默认值：

- JDK：`/usr/lib/jvm/java-21-openjdk-arm64`
- `android.jar`：`/root/android/plat/android-13/android.jar`
- build-tools：`/root/android/bt/android-14`
- aapt2/zipalign：Termux 前缀 `/root/android/termux/ext/data/data/com.termux/files/usr`

可用 `JAVA_HOME`、`ANDROID_JAR`、`ANDROID_BUILD_TOOLS`、`TERMUX_PREFIX` 覆盖。

## 使用

1. 安装并打开 App，点「启动网关」。
2. 在「中转站」里添加公益站：填名称、Base URL（如 `https://example.com/v1`）、API Key 和模型 ID；一个站有多个账号就添加多个 Key。也可以点「获取模型」从 `/models` 自动发现。
3. 同一个模型 ID 会自动出现在「自动路由组」。不同站点模型名不一致时，用「自定义别名组」合并，Codex 里填 `group/组名`。
4. 建议点一下 App 顶部的「后台保活设置」：允许忽略电池优化；允许后再点一次会打开应用信息，小米/HyperOS 里把自启动或后台运行权限设为允许，减少锁屏后被系统杀掉。
5. 在 App 顶部「复制 Codex 配置」，按提示配置 Codex：

```toml
# ~/.codex/config.toml
model = "gpt-6.1"
model_provider = "relayroute"

[model_providers.relayroute]
name = "RelayRoute"
base_url = "http://127.0.0.1:3425/v1"
env_key = "RELAYROUTE_API_KEY"
wire_api = "responses"
```

```sh
export RELAYROUTE_API_KEY="App 里显示的本地 Token"
```

模型 ID 或 `group/组名` 必须与 App「自动路由组 / 自定义别名组」里显示的一致。Base URL 和 Token 都以 App 当前显示的为准。

## 界面与动效

- 顶部分段导航分为「总览 / 中转站 / 路由 / 插件 / 同步」，记住上次打开的页面。
- 右上角主题按钮按「自动 → 浅色 → 深色」循环，自动模式跟随系统配色。
- 导航滑块、页面切换、列表和底部弹窗使用短促的缓动；点击鸟标志可重播摆动。
- 系统启用「减弱动态效果」时，关闭位移和摆动动画。

## 余额查询

每个中转站默认自动尝试 OpenAI 兼容接口：

- `GET /v1/dashboard/billing/subscription`
- `GET /v1/dashboard/billing/usage`
- 失败时再尝试 `GET /v1/dashboard/billing/credit_grants`
- 再尝试 sub2api 形状的 `GET /v1/usage`：支持 `quota`（limit/used/remaining）、`balance`、`rate_limits` / `subscription` 窗口（取剩余比例最小的窗口换算成百分比）

也可以在中转站编辑页的「余额查询」里填写自定义 URL 和 JSON 字段路径（如 `data.balance`）。自定义 URL 里可用 `{key}` 引用当前 Key，请求会带 `Authorization: Bearer <key>`。只支持 Bearer Key 查询；需要登录 Cookie/用户 ID 的站点无法直接查询余额，此时会自动退回到被动状态（402/429 等触发冷却和降级）。

余额每 60 秒刷新一次（可配置，15–3600 秒），启动时立即刷新一次，也可以在 App 里手动「刷新余额」。

排序时如果同时知道余额和总额，会按 **剩余比例**（remaining / total）比较，避免不同站点的币种/额度单位不同导致误判；只知道余额时按余额数值比较；`/v1/usage` 窗口模式按剩余百分比比较。每条 Key 也可以在中转站编辑页的「代理 URL」里单独设置 HTTP/SOCKS5 代理。

## 路由与冷却

- 401：Key 无效，冷却 10 分钟。
- 402 / 响应体含余额、额度、quota、credit 等：标记余额不足，冷却 60 秒并触发余额刷新。
- 429：按 `Retry-After` / `x-ratelimit-reset-*` 等响应头冷却；没有则默认 60 秒。
- 404：模型或接口不存在，冷却 10 分钟。
- 5xx / 连接失败 / 流中断：短暂冷却并逐次退避。
- 400/422 等客户端请求错误不会盲目切换，直接返回上游错误。
- 线路状态可在 App 里点「重置」立即清除冷却和余额标记。
- 全员都在冷却时，会自动放行最早恢复的一条线路做一次试探（fail-open），避免整组锁死；只有全部余额耗尽/未配置 Key 时才直接报错。

## 路由策略

每个自动路由组或自定义别名组都可以点「策略」单独设置（对应 Magpie 的 routing groups 思路）：

| 策略 | 行为 |
| --- | --- |
| `smart` | 默认；综合余额剩余比例、余额是否已知、冷却状态排序 |
| `order` | 按成员/Key 的固定优先级顺序，首选一直用到失败 |
| `rotate` | 每次请求轮流切换下一条线路 |
| `usage` | 累计 tokens 最少的线路优先（没有 token 数据时按请求数） |
| `fast` | 首字延迟（TTFT）最快的线路优先；未测过的线路会先各试一次 |
| `weight` | 按成员权重（1–1000）平滑分配请求，例如 3:1 会得到 A,A,B,A 的序列 |

## 会话保持与用量

- 每个路由组可设置 `stays`：`off`（默认）、`session`（同一会话保持 30 分钟）、`auto`（5 分钟）、`strict`（固定线路不切换）。会话 ID 从请求头 `session_id` / `x-session-id` / `conversation_id` 或请求体 `prompt_cache_key` / `conversation_id` / `session_id` 中读取；冷却或余额不足时自动跳过原线路（`strict` 除外）。
- 每条线路记录累计请求数、成功/失败数、输入/输出/缓存 tokens、平均首字延迟（EWMA TTFT）和最近一次延迟；中转站卡片、路由组成员和网关顶部都会显示汇总。
- 支持 HTTP 或 SOCKS5 代理：在中转站编辑页的「代理 URL」填写，例如 `http://127.0.0.1:7890` 或 `socks5://127.0.0.1:1080`。

## 反代 / 局域网共享

在网关卡片点「反代 / 局域网」：

- `local`：只监听 `127.0.0.1`，本机 Codex 用本地 Token。
- `lan`：监听 `0.0.0.0`，可给局域网设备或放在 Nginx / Cloudflare Tunnel 等 HTTPS 反向代理之后使用；可填写「反代公网地址」用于展示和给其他设备配置。
- 网关 Key：在弹窗里点「＋ 生成网关 Key」并保存，密钥保存在 Android Keystore（`gateway.<id>`）。远程客户端或带 `X-Forwarded-For` / `X-Real-IP` / `Forwarded` 的请求必须携带启用的网关 Key（`Authorization: Bearer <网关Key>`），本地 Token 只在直接的 loopback 请求上有效。
- 反向代理需要把客户端请求原样转到网关端口并保留 `Authorization` 头；如果代理自己终止 TLS，请在代理上监听 HTTPS，网关侧仍用 HTTP。当前仍只支持 HTTP/SSE，不支持 Responses WebSocket。

## 插件市场

「插件」区域可以打开插件市场：从 Magpie 社区索引 `https://raw.githubusercontent.com/magpie-community/plugins/main/registry.json` 读取插件列表，搜索并安装。

由于 Android 上不能运行 Magpie 桌面端的 Bun 插件进程，本 App 用原生 Java 实现了常用的「网关中间件」类插件，安装后在请求转发前执行，可在「配置参数」里填 JSON：

| 插件包 | 作用 | options 示例 |
| --- | --- | --- |
| `@magpie-community/middleware-model-map` | 按名称/正则把请求模型映射成另一个模型 | `{"mapping":{"fast":"gpt-6.1"}}` |
| `@magpie-community/middleware-param-override` | 设置/删除/重命名请求字段，可按模型覆盖 | `{"set":{"temperature":0.2},"delete":["top_p"],"models":{"gpt-6.1":{"set":{"max_tokens":4096}}}}` |
| `@magpie-community/middleware-system-prompt` | 给请求加系统提示词（`prepend`/`append`） | `{"prompt":"你是...","mode":"prepend"}` |
| `@magpie-community/middleware-required-array` | 给工具 JSON Schema 补 `"required": []` | `{}` |
| `@magpie-community/middleware-word-guard` | 请求侧敏感词拒绝/替换（`reject`/`replace`） | `{"words":["敏感词"],"mode":"reject"}` 或 `{"patterns":["..."]}` |

市场里的其他类型（provider/agent/page/tools 以及需要 Bun 的 JS 中间件）会显示为暂不可用；它们依赖桌面 Magpie 的 Bun/moejs 运行时，本 App 不执行任意 JS 插件。

## GitHub 云同步

在「GitHub 云同步」里填 GitHub Personal Access Token（需要 `gist` 权限）、同步口令和可选的 Gist ID：

- 「上传到 GitHub」：没有 Gist ID 时自动创建一个私有 Gist，文件名为 `relayroute-sync.json`；有 Gist ID 时更新该 Gist。
- 「从 GitHub 恢复」：读取 Gist 并用口令解密，覆盖本机配置和 Key。
- Provider Key 和网关 Key 会用同步口令经 PBKDF2-HMAC-SHA256（120000 次）+ AES-256-GCM 加密后才上传；Token 和口令只保存在本机 Android Keystore，不在同步文件里。
- 勾选「保存后自动上传」后，以后每次保存配置会在后台自动更新 Gist。

## 意图路由与成本估算

- 路由组「策略」里可以启用意图路由：填写分类模型/路由组（如 `gpt-6.1` 或 `group/cheap`）和标签映射 JSON（如 `{"bug":"group/code","chat":"group/fast"}`）。每轮请求会先用分类模型（非流式 Chat Completions，只输出标签）判断，再转到目标模型/组；分类失败或标签不匹配时回退原组。
- 网关的「模型价格」里可填 JSON：`{"gpt-6.1":{"input":1.25,"output":10,"cached":0.125}}`，单位是 USD / 1M tokens。每次成功响应按 usage 统计成本（cached tokens 不重复计入 input 价），显示在汇总和每条线路的用量里。

## 多协议与 MCP 工具

- 已支持 OpenAI Chat Completions、OpenAI Responses（含 Responses→Chat 自动回退）、Anthropic Messages（`/v1/messages`、`/v1/messages/count_tokens` 原样转发，SSE 识别）和 Gemini 原生接口的透传：`POST /v1beta/models/{model}:generateContent`、`:streamGenerateContent`、`:countTokens`，上游需支持对应原生协议；Gemini 请求体原样转发，鉴权支持 `x-goog-api-key` 和 `?key=`（转发前会剥离 `key` 参数）。
- 网关还提供一个 JSON-RPC MCP 端点 `/mcp`（HTTP，需本地 Token 或网关 Key）：`initialize`、`tools/list`、`tools/call`，内置工具 `web_search` 与 `web_fetch`。
  - `web_search` 需要先在「工具 / MCP」里填搜索 API Key：支持 Tavily（默认）或 Brave Search；可用 `searchBaseUrl` 覆盖端点。
  - `web_fetch` 只允许 http/https，读取最多 512KB，去掉脚本/样式和 HTML 标签后返回文本。
  - OpenAI 兼容的 `/v1/images/generations` 等路径会走通用代理按模型路由到已配置的中转站。

## OAuth 2.0 账号

- 中转站编辑页的「认证方式」可选「OAuth 2.0 订阅/授权账号」，填写 Authorize URL、Token URL、Client ID、Client Secret、Scope、Redirect URI（默认 `io.relayroute.mobile://oauth`）、额外授权参数和 PKCE 开关。
- 保存后在卡片上点「OAuth 登录」会打开系统浏览器；授权完成回调回 App（自定义 scheme `io.relayroute.mobile://oauth`），自动用授权码换 token 并保存在 Android Keystore；请求前自动刷新过期 token，也支持手动「刷新令牌 / 退出 OAuth」。
- 这是通用 OAuth 2.0 PKCE 实现，不内置各家订阅平台的私有 client_id/端点；需要填对应平台公开的 OAuth 配置。平台若使用非标准订阅接口，仍需上游兼容 OpenAI/Anthropic/Gemini 协议。

## 测试

`testjvm/` 下是纯 JVM 集成测试（需要 `org.json` jar，测试时放在 `/tmp/json.jar`）：

```sh
RR_JDK="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-arm64}"
RR_TEST_DIR=$(mktemp -d /tmp/relayroute-tests.XXXXXX)
"$RR_JDK/bin/javac" --release 8 -encoding UTF-8 \
  -cp /tmp/json.jar -sourcepath src:testjvm -d "$RR_TEST_DIR" \
  testjvm/io/relayroute/mobile/GatewayCoreTest.java
"$RR_JDK/bin/java" -cp "$RR_TEST_DIR:/tmp/json.jar" io.relayroute.mobile.GatewayCoreTest
node --check www/app.js
```

覆盖：标准余额接口、余额比例排序、429 冷却、402 切换、输出前错误切换、已输出后不切换、手动别名组、非流式错误对象切换、Responses→Chat 文本/工具调用/非流式转换、rotate/order/usage/fast/weight 路由、会话保持、全员冷却 fail-open、sub2api `/v1/usage` 解析、tokens/TTFT 统计；另含插件中间件、网关 Key/反代鉴权、GitHub 同步加解密测试。

## 已知限制

- 只支持 HTTP/SSE，不支持 Responses WebSocket。
- Responses→Chat 转换是尽力而为：会丢弃 reasoning 项，`custom` 工具会退化成函数工具；工具调用的完整兼容性取决于上游 Chat 实现。
- 网关默认绑定 `127.0.0.1`；局域网 / 反代共享需手动启用，并为远程客户端配置网关 Key。
- 后台保活依赖前台服务；部分手机厂商的省电策略仍可能杀掉进程，必要时把 RelayRoute 加入电池优化白名单。
- App 已提供「后台保活设置」按钮，但系统级电池优化/自启动权限需要用户在系统弹窗或应用信息页手动允许，App 不能静默授予。
- 部分站点余额接口需要登录 Cookie，当前版本不处理；这类站点依靠被动冷却切换。
- 插件市场只执行上表列出的 5 类原生中间件；Magpie 桌面版完整的 Bun 插件（登录型 provider、agent、page、tools、任意 JS 中间件）无法在 Android App 内直接运行。
- OAuth 账号是通用 OAuth 2.0 PKCE，不是 Magpie 桌面版内置的 Claude/ChatGPT/Copilot 等订阅登录预设；需要自行填写平台的 OAuth 端点与 client_id。
- Anthropic Messages / Gemini 是透传模式，要求上游中转站本身支持对应原生协议；本 App 不把 Anthropic/Gemini 请求翻译成 Chat Completions（Responses 才有 Chat 回退转换）。
- GitHub 云同步使用 Gist；同步口令丢失将无法恢复加密的 Key，请自行保管。恢复操作会覆盖本机配置。

## 目录

- `src/io/relayroute/mobile/`：Android 代码（Activity、前台服务、Vault、GatewayCore、ResponsesChatBridge）
- `www/`：WebView 管理界面
- `res/`：图标与主题
- `testjvm/`：JVM 集成测试
- `tools/`：构建辅助脚本

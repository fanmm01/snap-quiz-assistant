# SnapQuiz 悬浮窗截屏答题助手

轻量级 Android 悬浮窗截屏答题工具：点击「开始」或「下一题」自动短暂隐藏悬浮窗并截取当前屏幕，上传至个人 Linux 服务器，调用远端 **agy 或 Codex**（支持一键切换多种模型，默认 `gemini-4-neon-medium` / Neon 中）进行流式分析答题，在悬浮窗展示**答案与解析**，收起浮球自动变为**绿底答案选项**，并自动将完整题目内容（`【题目】+【答案】+【解析】`）保存为 **`logai` Bridge** 文件。

## 核心特性（v1.4.0）

- **自定义 API 提供商 / API Key 直连（零自建服务器也可独立使用）**：内置多方案提供商管理（**OpenAI 兼容 / Google Gemini 原生 / Anthropic Claude 原生**），预置 OpenAI、OpenRouter、通义千问、智谱 GLM、硅基流动、Gemini、Claude 等一键模板并支持自动拉取模型列表；可随时与「SnapQuiz 自建服务器（70 档 `agy`/`Codex` + `logai` Bridge）」自由切换，完整支持流式输出、滚屏多图、多轮追问与全自动模式。
- **全自动点击连刷模式（可调最小/最大随机延迟）**：开启「🤖 全自动连刷」后，AI 额外返回精确的千分比坐标（`norm_1000`）定位所有待点选项、可选确认按钮及「下一题」按钮，App 通过隐私最小化无障碍手势按次序自动点击并闪现可视化落点准星；支持分别自定义「选项间随机延迟（默认 `0.8s~1.2s`）」「距下一题随机延迟（默认 `2.5s~3.5s`）」「翻页稳定随机延迟（默认 `1.0s~1.6s`）」与单次上限，并内置安全区过滤、翻页判重防死循环与一键暂停/停止控制条。
- **本地历史搜题记录（SQLite 持久化 + 搜索/收藏/导出）**：自动记录每次搜题（含全部追问合并与轻量 `320px` 缩略图），支持主界面与悬浮窗顶栏 `📚` 一键查阅、关键词实时搜索、星标收藏筛选、详情页自由选词复制及一键导出 Markdown 分享。
- **独立快捷悬浮副条（单手 1 键盲刷）**：主浮球收起显示答案时，屏幕侧边独立可拖动的极简副浮条提供 **「下（下一题）」** 与 **「补（补充截屏）」** 两枚圆钮——单点不展开大卡片直接静默截屏后台解题、绿球直出新答案；长按直接触发对应模式的 **「滚屏截全图」**；顶栏 `⚡` 与主页均可随时开关。
- **滚动截屏截全图（双模式 + 单轮多图原分辨率直传）**：针对超长题干/代码题，支持在首轮答题、截屏补充及文字追问（`不附图 / 附单屏 / 附滚屏全图`）中一键连续抓取 2~8 页原分辨率截图并在同一轮请求打包直传 `agy acp` / `Codex`（避免巨型长图缩放糊字与固定栏拼接错位）；开启隐私最小化无障碍手势服务（严禁读取屏幕内容）可全自动平滑滚屏并触底自动止停，未开无障碍亦可零权限使用「手动连截打包」模式。
- **常驻 `agy acp` 引擎重构（与 `Codex` 双引擎对称）**：以单一常驻 `agy acp --sandbox` stdio JSON-RPC 服务替代旧 `stream-json` 轮换，原生内联 Base64 传图（零磁盘写图、免 `read_file` 往返）、每题 `session/new`（`0.03s`）独立隔离、同进程 `session/set_model`（`0.00s` 秒切全部 17 个 `agy` 模型），单进程支持 100 轮免重启（`SNAPQUIZ_AGY_MAX_TURNS=100`）。
- **受控沙箱工具调用 + 正常联网搜索**：不再“一刀切”禁止工具；常规题直接极速作答，遇到编程题、算法验证或繁琐演算时允许模型在每题独立空 `0700` 沙箱目录内运行 `python3` / `g++` / `gcc` / `node` 验证，遇到时事或最新规范时允许正常公网搜索（`agy` `search_web` + 公网 `read_url_content`；`Codex` `web_search="live"` + 命令沙箱无网隔离），同时拦截宿主机敏感路径、SSRF 与 MCP/外部插件（单轮上限 6 次，App 首页可随时开关）。
- **截屏追问（补充） & 文字追问**：在同一题目会话内支持「📷 截屏追问」（翻页/下滚补全长题干或代码片段）与「💬 文字追问」（悬浮窗内动态焦点输入框，支持勾选「附带当前截屏」图文联合追问，结束自动归还焦点给底层 App），追问中切换模型/引擎无缝续聊，并原地追加归档至 `logai` Bridge 同一题目记录下。
- **答案与解析自由选词复制**：卡片内提供答案/解析一键整段复制；点击「📋 选词复制」或长按答案/解析弹出轻量半透明原生选词面板（不切离底层 App、不入最近任务），调用 Android 原生拖拽选区手柄精准复制任意片段。
- **收起态绿底答案浮球 & 两级模型选择器**：分析中可随时点「收起」，得出结论后浮球立即从蓝色 `题` / 天蓝 `…` 切换为**翠绿底色的答案选项本身**（如 `C`、`ACD`、`对`、`-1`）；顶栏模型胶囊支持按模型族与推理档位两级快速切换（共 70 组合）。
- **双通道自动检测更新**：启动时自动静默检查新版本，支持设置页手动「检查更新」；优先走个人服务器 `/api/app/latest`（国内满速 + SHA-256 校验），不可达时自动降级至 Gitee / GitHub 公开 Release，应用内带进度下载并拉起覆盖安装。

## 目录结构

```text
snap-quiz-assistant/
├── server/                     # Linux 后端服务（Python 3.12 + aiohttp）
│   ├── app.py                  # HTTP / SSE 服务、预热接口、模型列表与更新分发接口
│   ├── quiz_runner.py          # 模型白名单分派 + 多轮追问会话管理与跨引擎续聊
│   ├── quiz_common.py          # 图片校验、提示词模板与受控沙箱/联网策略门禁
│   ├── list_tiers.py           # 列出当前账号可选的模型分档配置
│   ├── codex_runner.py         # 常驻 Codex App Server 连接（多轮线程 + 沙箱/公网搜索）
│   ├── agy_runner.py           # 常驻 agy acp --sandbox JSON-RPC 引擎（内联传图 + 策略门禁）
│   ├── bridge_archiver.py      # 本地留档 + logai Bridge 首次写入与追问原地追加
│   ├── config.py               # 环境变量、模型白名单与 Worker 回收策略
│   └── snap-quiz.service       # systemd 守护单元示例
└── android-app/                # Android 客户端源码（Kotlin + AndroidX Views）
    ├── local.properties.example
    └── keystore.properties.example
```

## 服务端部署（Ubuntu / Linux）

1. 将 `server/` 目录部署到 `/opt/snap-quiz-server/`，创建 `/etc/snap-quiz/env`（权限 `0600`）：
   ```ini
   SNAPQUIZ_HOST=0.0.0.0
   SNAPQUIZ_PORT=18765
   SNAPQUIZ_API_TOKEN=<你的随机强Token>
   SNAPQUIZ_DEFAULT_MODEL=gemini-4-neon-medium
   SNAPQUIZ_ALLOWED_MODELS=gemini-4-neon-low,gemini-4-neon-medium,gemini-4-neon-high,gemini-4-neon-xhigh,gemini-4-hydrogen-medium,gemini-4-hydrogen-high,gemini-4-carbon-medium,claude-sonnet-5-5-medium,claude-opus-5-5-medium
   SNAPQUIZ_AGY_MAX_TURNS=100
   SNAPQUIZ_CODEX_MAX_TURNS=100
   SNAPQUIZ_TOOL_POLICY=sandboxed
   SNAPQUIZ_MAX_TOOL_CALLS_PER_TURN=6
   SNAPQUIZ_WORKER_IDLE_SEC=900
   SNAPQUIZ_BRIDGE_GROUP_ID=<你的logai群号>
   SNAPQUIZ_BRIDGE_MODE=append
   SNAPQUIZ_LOGAI_BASE=http://127.0.0.1:8000
   SNAPQUIZ_RECORDS_DIR=/opt/snap-quiz-server/records
   SNAPQUIZ_UPDATES_DIR=/opt/snap-quiz-server/updates
   ```
2. 安装并启动 `systemd` 服务：
   ```bash
   cp /opt/snap-quiz-server/snap-quiz.service /etc/systemd/system/
   systemctl daemon-reload && systemctl enable --now snap-quiz.service
   ```
3. 通过 `logai` Web GUI (`http://<YOUR_SERVER_IP>:8000/bridge/gui/<GROUP_ID>`) 或 QQ `.bridge list` / `.bridge get F-1` / `.logai F-1` 查看归档题目。

## 可选的远端 Codex 引擎

默认只启用原有 agy 模型。Codex 与后端同机时，安装 Node.js 22 与 bubblewrap 后，以 root 在 Linux 执行以下命令。已存在服务账号时跳过 useradd。

```bash
npm install -g --prefix /usr/local @openai/codex@0.177.4
useradd --system --create-home --home-dir /var/lib/snapquiz-codex --shell /usr/sbin/nologin snapquiz-codex
cd /var/lib/snapquiz-codex
runuser -u snapquiz-codex -- /usr/local/bin/codex login --device-auth
runuser -u snapquiz-codex -- /usr/local/bin/codex login status
```

登录时如需代理，给 runuser 后的命令传入部署环境使用的 HTTPS_PROXY。保留独立账号，避免为该账号添加 MCP、插件或钩子。后端通过 stdio 运行 Codex，每题新建临时只读会话，以图片数据发送截图。模型提供方会收到截图。只向可信客户端开放 SnapQuiz，配置强 API Token 并使用 HTTPS。

将可用的看图模型加入 /etc/snap-quiz/env，例如以下配置。模型名和推理强度须在该账号的 model/list 中可用。省略强度可使用模型默认值。

```ini
SNAPQUIZ_CODEX_BIN=/usr/local/bin/codex
SNAPQUIZ_CODEX_USER=snapquiz-codex
SNAPQUIZ_CODEX_HOME=/var/lib/snapquiz-codex
SNAPQUIZ_CODEX_MODELS=gpt-6.3-astra,gpt-6.3-astra:high
```

在 Linux 服务端目录运行 `python3 list_tiers.py` 可打印两行候选配置，脚本不会修改服务。第一行列出项目已知的 agy 分档，可用 `agy models` 核对账号权限。第二行从当前 Codex 账号读取支持图片的模型与推理档位。检查后将需要的条目合入现有配置，保留自己的白名单限制。Codex 支持的档位因模型而异，低、中、高、极高、最大、超强、持续分别对应 low、medium、high、xhigh、max、ultra、persistent。高推理强度可能需要更长时间，仍受服务端答题超时限制。

Android v1.2.1 在悬浮窗点击模型标签，横向滑动第一行选择模型，再点第二行的档位完成切换。只浏览第一行不会更改当前答题模型。旧版客户端同步后仍能通过原有列表选择每个组合。

服务端将以上 Codex 条目追加到原白名单，ID 带 `codex:` 前缀，例如 `codex:gpt-6.3-astra:high`。也可以在 SNAPQUIZ_DEFAULT_MODEL 中使用此 ID。重启 snap-quiz 后在 Android 点击「测试连接 / 同步模型」，在悬浮窗切换。同步只读取配置，预热才检查登录、模型和推理强度。答题失败不会自动转发截图给其他引擎。

跨机可选用 [Codex App Server](https://developers.openai.com/codex/app-server/) 实验性 WebSocket 连接。设置 `SNAPQUIZ_CODEX_URL=wss://codex.example.org/` 和独立的 `SNAPQUIZ_CODEX_TOKEN`，服务端启用 Bearer 鉴权并在反向代理终止 TLS。仅回环地址可用 ws。使用独立、无敏感文件的工作目录和账号。不要在公网开放无鉴权的 App Server。确保代理可接收 Base64 编码后的截图。

在项目根目录运行 `python -m unittest discover -s server` 测试模拟 App Server、SSE、归档和中断恢复。

## Android 客户端构建与签名

1. 复制 `android-app/local.properties.example` 为 `local.properties` 并填写 `sdk.dir`（可选预填默认服务器地址）。
2. 复制 `android-app/keystore.properties.example` 为 `keystore.properties` 并指向你的签名密钥库（`*.jks` 与 `keystore.properties` 均已加入 `.gitignore`，切勿提交）。
3. 构建签名 Release APK：
   ```powershell
   # 干净发布包（不内置个人 Token，适合公开发布）
   gradle assembleRelease -PcleanRelease --no-daemon --max-workers=1

   # 个人便捷包（使用 local.properties 中的默认配置）
   gradle assembleRelease --no-daemon --max-workers=1
   ```

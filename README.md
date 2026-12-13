# SnapQuiz 悬浮窗截屏答题助手

轻量级 Android 悬浮窗截屏答题工具：点击「开始」或「下一题」自动短暂隐藏悬浮窗并截取当前屏幕，上传至个人 Linux 服务器，调用远端 **agy 或 Codex**（支持一键切换多种模型，默认 `gemini-4-neon-medium` / Neon 中）进行流式分析答题，在悬浮窗展示**答案与解析**，收起浮球自动变为**绿底答案选项**，并自动将完整题目内容（`【题目】+【答案】+【解析】`）保存为 **`logai` Bridge** 文件。

## 核心特性（v1.2.1）

- **常驻预热 `agy` 双缓冲接力引擎（彻底消除每 6 轮冷启动）**：服务端维护常驻 `stream-json` Worker（默认每 6 轮轮换防上下文膨胀、15 分钟空闲回收）；进入倒数轮次时后台静默预热全新 Standby Worker（0 Token 消耗），满 6 轮瞬间 O(1) 无缝接力并异步销毁旧进程，同时保留每轮单截图 `read_file` 工具白名单；Codex 引擎每题独立 `ephemeral` 线程，默认支持 100 轮免重连（`SNAPQUIZ_CODEX_MAX_TURNS`）。
- **收起态绿底答案浮球**：分析中可随时点「收起」，得出结论后浮球立即从蓝色 `题` / 天蓝 `…` 切换为**翠绿底色的答案选项本身**（如 `C`、`ACD`、`对`、`-1`），点击绿球即可展开查看完整解析。
- **多模型快捷切换**：支持在主界面下拉框与**悬浮窗顶栏模型胶囊（`Neon中 ▾`）**内随时切换模型（默认 `gemini-4-neon-medium`，支持 Neon 低/中/高/极高、Hydrogen、Carbon、Claude Sonnet/Opus 等），切换后自动后台预热对应 Worker。
- **双通道自动检测更新**：启动时自动静默检查新版本，支持设置页手动「检查更新」；优先走个人服务器 `/api/app/latest`（国内满速 + SHA-256 校验），不可达时自动降级至 Gitee / GitHub 公开 Release，应用内带进度下载并拉起覆盖安装。
- **Android 10–16 悬浮窗连刷 & `logai` Bridge 归档**：单一持久 `MediaProjection` + `VirtualDisplay` + `ImageReader`（规避 Android 14+ 单次 Token 限制），自动抄录题干、答案与解析推送至 `logai` Bridge（支持按天原地追加或每题独立文件）。

## 目录结构

```text
snap-quiz-assistant/
├── server/                     # Linux 后端服务（Python 3.12 + aiohttp）
│   ├── app.py                  # HTTP / SSE 服务、预热接口、模型列表与更新分发接口
│   ├── quiz_runner.py          # 根据模型白名单分派请求
│   ├── quiz_common.py          # 图片校验、题目格式与答案解析
│   ├── list_tiers.py           # 列出当前账号可选的模型分档配置
│   ├── codex_runner.py         # 常驻 Codex App Server 连接
│   ├── agy_runner.py           # 常驻预热 agy Worker + 降权沙箱 + 实时工具白名单
│   ├── bridge_archiver.py      # 本地留档 + logai Bridge 推送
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
   SNAPQUIZ_WORKER_MAX_TURNS=6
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

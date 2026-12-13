# SnapQuiz 悬浮窗截屏答题助手

轻量级 Android 悬浮窗截屏答题工具：点击「开始」或「下一题」自动短暂隐藏悬浮窗并截取当前屏幕，上传至个人 Linux 服务器，调用远端**常驻预热 `agy` 引擎**（支持一键切换多种模型，默认 `gemini-4-neon-medium` / Neon 中）进行流式分析答题，在悬浮窗展示**答案与解析**，收起浮球自动变为**绿底答案选项**，并自动将完整题目内容（`【题目】+【答案】+【解析】`）保存为 **`logai` Bridge** 文件。

## 核心特性（v1.1.0）

- **常驻预热 `agy` 引擎（提速 2× 以上）**：服务端维护常驻 `stream-json` Worker（默认最多复用 6 轮、15 分钟空闲回收、Prompt Cache 命中），跳过每次 10~15 秒的进程冷启动；同时每轮严格执行单截图 `read_file` 实时工具白名单与即用即删。
- **收起态绿底答案浮球**：分析中可随时点「收起」，得出结论后浮球立即从蓝色 `题` / 天蓝 `…` 切换为**翠绿底色的答案选项本身**（如 `C`、`ACD`、`对`、`-1`），点击绿球即可展开查看完整解析。
- **多模型快捷切换**：支持在主界面下拉框与**悬浮窗顶栏模型胶囊（`Neon中 ▾`）**内随时切换模型（默认 `gemini-4-neon-medium`，支持 Neon 低/中/高/极高、Hydrogen、Carbon、Claude Sonnet/Opus 等），切换后自动后台预热对应 Worker。
- **双通道自动检测更新**：启动时自动静默检查新版本，支持设置页手动「检查更新」；优先走个人服务器 `/api/app/latest`（国内满速 + SHA-256 校验），不可达时自动降级至 Gitee / GitHub 公开 Release，应用内带进度下载并拉起覆盖安装。
- **Android 10–16 悬浮窗连刷 & `logai` Bridge 归档**：单一持久 `MediaProjection` + `VirtualDisplay` + `ImageReader`（规避 Android 14+ 单次 Token 限制），自动抄录题干、答案与解析推送至 `logai` Bridge（支持按天原地追加或每题独立文件）。

## 目录结构

```text
snap-quiz-assistant/
├── server/                     # Linux 后端服务（Python 3.12 + aiohttp）
│   ├── app.py                  # HTTP / SSE 服务、预热接口、模型列表与更新分发接口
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

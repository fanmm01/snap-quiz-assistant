# SnapQuiz 悬浮窗截屏答题助手

轻量级 Android 悬浮窗截屏答题工具：点击「开始」或「下一题」自动短暂隐藏悬浮窗并截取当前屏幕，上传至个人 Linux 服务器，调用远端 `agy`（可配置模型，默认限定为 **`gemini-4-neon-medium` / Neon 中**）进行流式分析答题，在悬浮窗展示**答案与解析**，并自动将完整题目内容（`【题目】+【答案】+【解析】`）保存为 **`logai` Bridge** 文件。

## 核心特性

- **Android 10–16 悬浮窗连刷**：基于单一持久 `MediaProjection` + `VirtualDisplay` + `ImageReader` 前台服务，授权一次即可无限连按「开始 / 下一题」无需重复弹窗，规避 Android 14+ 单次 Token 限制。
- **纯净截屏防遮挡**：截屏前自动短暂隐藏悬浮窗（~160ms）取最新纯净画面帧并立即恢复显示，压缩至长边 `<= 1600px` JPEG 快速上传。
- **实时 SSE 流式回传**：悬浮窗实时显示阶段进度（读图 / 演算 / 归档）与流式文本，结果区高亮展示【答案】、限高可滚动【解析】及可展开【题干】，支持拖拽与一键折叠为小浮球。
- **远端 `agy` 安全沙箱**：降权运行、每题独立 `0700` 临时工作目录、实时 `stream-json` 工具调用白名单（仅允许 `read_file` 读取该次截图）、客户端断开自动终止子进程、服务端强制模型白名单校验。
- **`logai` Bridge 自动归档**：完整提取题干、答案与解析，本地落盘留档并同步推送至本机 `logai` Bridge（支持按天原地追加 `snapquiz_YYYYMMDD.txt` 或每题独立文件）。

## 目录结构

```text
snap-quiz-assistant/
├── server/                     # Linux 后端服务（Python 3.12 + aiohttp）
│   ├── app.py                  # HTTP / SSE 服务与 Bearer Token 鉴权
│   ├── agy_runner.py           # 降权 agy CLI + stream-json 安全执行器
│   ├── bridge_archiver.py      # 本地留档 + logai Bridge 推送
│   ├── config.py               # 环境变量与模型白名单配置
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
   SNAPQUIZ_ALLOWED_MODELS=gemini-4-neon-medium
   SNAPQUIZ_BRIDGE_GROUP_ID=<你的logai群号>
   SNAPQUIZ_BRIDGE_MODE=append
   SNAPQUIZ_LOGAI_BASE=http://127.0.0.1:8000
   SNAPQUIZ_RECORDS_DIR=/opt/snap-quiz-server/records
   ```
   > 如需放开更多 `agy` 模型，修改 `SNAPQUIZ_ALLOWED_MODELS`（逗号分隔）后重启 `snap-quiz.service` 即可。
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

## 使用说明

1. 安装签名 APK 到 Android 10+ 手机；首次打开填写服务器地址 `http://<YOUR_SERVER_IP>:18765`、API Token 与 Bridge 群号。
2. 点击 **测试连接** 确认通畅，开启 **悬浮窗权限** 与 **前台通知权限**。
3. 点击 **开启悬浮窗答题** 并允许屏幕捕获（Android 14+ 推荐选“整个屏幕”）。
4. 切到题目页面，点击 **开始截屏答题** 获取答案解析与 Bridge 归档编号；翻页后直接点击 **下一题（立即截屏）** 连刷。

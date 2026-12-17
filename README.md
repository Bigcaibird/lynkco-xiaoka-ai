# Lynk & Co 820A — 小咔语音 AI 智能化与自定义唤醒词升级（稳健轻量版）

面向 **领克 820A（AAOS API 28，4 核 + 4GB RAM）** 的原厂小咔语音（`com.ecarx.xiaoka`）升级补丁。
严格遵循 **零新增常驻进程、零外部重依赖** 设计，专为 4GB 内存车机并发运行高德导航 + 音乐 App 优化：

- **待机内存增量**：`< 5 MB`（`classes5.dex` 仅 **43 KB**，复用 Android 内置 `HttpURLConnection` / `org.json`）
- **待机 CPU 增量**：`0%`
- **完整保留原厂底层**：不动 Nuance 19B 引擎与 `XCTtsService`，完整保留离线车控、硬件 AEC 降噪、主副驾音区与 OneShot
- **无损一键回滚**：沿用平台签名 `adb install -r -d` 覆盖安装，不改 `/system` 分区

## 核心能力

1. **自定义唤醒词解锁（0 内存/0 CPU 开销）**
   - 解除原厂设置页 2~5 纯汉字与敏感词黑名单限制（支持 2~8 字及英文谐音映射）
   - 支持在 `/sdcard/xiaoka_ai/config.json` 配置 `custom_wuw` 开机自动写入 `/sdcard/vr/wuw.cop` 并热加载
   - 支持“双唤醒词纯语音分流”（命中自定义词自动直连大模型，默认唤醒词走全自动快慢分流）
2. **纯语音三层无感分流（无需按键）**
   - **Fast Path**：明确单条车控/导航/切歌（如“空调调到23度”、“下一首”）毫秒级直通原厂，断网可用
   - **Smart Path 抢跑**：复合多意图（“有点冷把空调调暖顺便开座椅加热”）、模糊表达、百科问答与推荐，拿到 `final ASR` 立即并行发云端大模型
   - **原厂兜底接管**：原厂 NLU 未命中任何垂类域或准备播报“我还在学习中”时自动拦截并转交大模型
   - **语音口令连续对话**：说“进入智能模式 / 陪我聊聊天”开启 8 秒免重复唤醒多轮连续对话，说“退下 / 好了”退出
3. **车机专属 Function Calling + 实车上下文**
   - 兼容所有 OpenAI Chat Completions 协议（DeepSeek / 豆包 / 通义千问 / Gemini）
   - 自动注入实时车速（行驶中自动精简回复 ≤ 40 字）、主/副驾音区、时间与位置
   - 内置 `exec_car_commands`（多意图拆解复用原厂 25 域 + 第三方音乐桥）、`amap_navigate`（高德车机广播）、`run_scene_macro`（本地场景宏：午休/透气/清爽/温暖模式）
4. **流式云端 TTS + 断网自动回落**
   - 原生小咔浮窗流式打字机刷新（零 WebView）
   - 支持 OpenAI 兼容 `/audio/speech` 流式自然音色，播完即释放；断网或未配置自动无缝回落原厂 `XCTtsService`

## 快速构建

> 本仓库不包含原厂 `AIXiaokaGUI.apk` 与平台签名私钥，请自行准备。

```bash
bash build-patch.sh /path/to/AIXiaokaGUI.apk /path/to/platform.pk8 /path/to/platform.x509.pem dist/AIXiaokaGUI_ai_v1.apk
```

## 安装、配置与回滚

```bash
# 1. 安装补丁版小咔（versionCode 已升至 20990101，直接 -r 覆盖升级，无需 -d，不动 /system）
adb install -r dist/AIXiaokaGUI_ai_v1.apk

# 2. 重启小咔生效
adb shell am force-stop com.ecarx.xiaoka
```

### 车机可视化配置 + 手机扫码配 Key（推荐，免电脑/免车机打字）
- 直接对小咔说 **“打开AI设置” / “配置大模型”**（或发广播 `adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op ui`）即可弹出车机深色配置面板；
- 左侧可直接一键选择 **DeepSeek / 豆包 / 通义千问 / 智谱GLM / Gemini** 预设、修改唤醒词并点击「测试连接」「保存并热生效」；
- 右侧自动生成**局域网配置二维码**（如 `http://192.168.x.x:18920`），手机连接同一 Wi-Fi/热点扫码即可在手机浏览器粘贴 API Key、改唤醒词并一键保存热生效；
- **零待机开销**：关闭配置面板立即停止局域网 HTTP 服务并释放所有视图与线程。

### ADB 调试/热加载控制广播
```bash
adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op ui
adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op ui_close
adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op status
adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op reload
adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op wuw --es word 贾维斯
adb shell am broadcast -a com.cardesk.xiaoka.AI_CMD --es op ask --es text "开启午休模式"
```

### 一键回滚原厂
```bash
adb shell pm uninstall -k --user 0 com.ecarx.xiaoka
```

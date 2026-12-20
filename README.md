<div align="center">

# MyAI

**一个把「本地大模型 + 云端大模型 + 工具调用」全塞进手机的 Android AI 客户端**

双模型并列对话 · 内置 llama.cpp 本地推理 · 9 类可开关技能 · 思考过程可控

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)](#环境要求)
[![Kotlin](https://img.shields.io/badge/Kotlin-100%25-7F52FF?logo=kotlin&logoColor=white)](#技术栈)
[![Local LLM](https://img.shields.io/badge/本地推理-llama.cpp-000000)](#本地推理)
[![API](https://img.shields.io/badge/API-OpenAI%20%E5%85%BC%E5%AE%B9-412991)](#支持的模型服务)
[![Release](https://img.shields.io/badge/Release-v1.0.0-blue)](../../releases/latest)

[下载正式版 APK](../../releases/latest) · [功能一览](#功能一览) · [构建](#构建) · [常见问题](#常见问题)

</div>

---

## 这是什么

市面上的 AI 客户端大多是「一个输入框 + 一个云端接口」。MyAI 想做的更多一点：

- **本地和云端放在同一张桌上**：模型 1 跑手机里的 Qwen/GLM，模型 2 跑 SiliconFlow/中转站的 DeepSeek，同一个会话里随时切。
- **模型能动手，不只动嘴**：浏览器、生图、生视频、ADB 命令、子助手、询问用户、语音合成，每一项都能单独开关、单独配参数。
- **思考过程看得见、也管得住**：推理强度分档，「临时设置」里一键强制开/关，遇到不认参数的中转站会自动剥参数重试。
- **不是 demo**：离线 OCR、PDF 渲染、LaTeX 公式、数学符号引擎、知识库、长期记忆、对话产物编辑，都是能日常用的。

> 目前定位是个人自用/折腾向项目，UI 直男风格，但功能密度很高。

## 截图

<table>
<tr>
<td width="33%"><img src="docs/screenshots/chat.png" alt="会话与思考过程"><br><sub><b>会话 + 思考过程</b>：思考气泡与正文分离，顶部显示模型与上下文精简情况</sub></td>
<td width="33%"><img src="docs/screenshots/model-picker.png" alt="模型选择"><br><sub><b>双模型切换</b>：本地 / 云端混排，右侧一键删除，本地模型标注推理后端</sub></td>
<td width="33%"><img src="docs/screenshots/skills.png" alt="技能开关"><br><sub><b>技能面板</b>：每个工具独立开关，长按可改参数</sub></td>
</tr>
</table>

## 功能一览

### 💬 对话

| 能力 | 说明 |
|---|---|
| 双模型并列 | 模型 1 / 模型 2 各自独立，可同屏对照回答，也可让模型 2 专门负责看图 |
| 流式输出 | SSE 流式渲染，支持随时中断 |
| 思考过程 | 独立折叠区显示 reasoning，可与正文分离 |
| 富文本渲染 | Markdown、表格、代码块（含 SVG 预览）、LaTeX 公式、图片、音视频 |
| 附件 | 图片 / 文本 / PDF / 音频 / 视频，可批量，视频支持抽帧投喂 |
| 会话管理 | 多会话、归档、收藏、全文搜索 |
| 上下文精简 | 只发最近 N 条，界面实时显示「已精简上下文 · 约 xxxx tokens」 |

### 🧠 思考（reasoning）控制

这是踩坑最多、也最实用的一块。不同服务商对「关掉思考」的写法完全不同，MyAI 做了三层处理：

1. **档位**：模型设置里选推理强度（关 / 低 / 中 / 高），映射成各自的参数。
2. **临时设置**：全局强制开关，优先级最高。想真正关掉思考就用它。
3. **自动兜底**：请求被 400 拒绝时，按「去掉档位参数 → 去掉增量用量 → 一个思考字段都不发」逐级降级重试，并在界面提示当前模型不认哪种写法。

已适配写法：`enable_thinking`（千问 / DeepSeek / GLM / MiniMax / SiliconFlow）、`reasoning_effort`（OpenAI 兼容）、`chat_template_kwargs.enable_thinking`（llama-server 本地推理）。

### 🛠 技能（工具调用）

每个技能独立开关，带参数的技能长按即可配置：

- **生成图片 / 生成视频**：按能力自动挑模型，支持参考图、多图批量、失败补发
- **浏览器**：内置 WebView 引擎（默认必应）+ 网页抓取 + 广告拦截，可换 UA
- **子助手 / 子任务**：并行拆任务，失败隔离，单任务失败不影响整体
- **ADB 命令**：手机自己给自己发 ADB 指令（含中文输入无障碍兜底）
- **询问用户**：单选题 / 多选 / 自定义回答的内嵌选项卡，超时自动收起
- **语音合成**：模型回复直接朗读
- **打开应用**：按包名/名称唤起本机 App
- **图片混淆还原**：1×1 ~ 64×64 任意格数的打乱图还原
- **MCP**：作为 MCP 客户端连接外部工具服务

### 📴 离线能力（不联网也能用）

- **OCR**：ML Kit 中文文字识别 + 条码扫描，支持相机实时取词
- **本地推理**：内置 llama-server，跑 GGUF 模型，不经过任何服务器
- **数学**：Symja 符号计算（求导/积分/解方程/化简）+ 表达式求值
- **文档**：PDFBox 解析与渲染、JLaTeXMath 公式排版、DOCX/表格预览
- **向量检索**：ONNX Runtime + 内置 embedding 模型，做知识库召回

### 🧩 其它

悬浮球截屏提问、AI 搜题、屏幕取词、局域网 API 网关（手机当 OpenAI 兼容服务端）、cloudflared 隧道、内置终端、长期记忆、知识库、对话产物（Artifact）行级 diff 编辑。

## 支持的模型服务

任何 **OpenAI 兼容** 的 `/chat/completions` 端点都能接，实测过：

SiliconFlow · Obabo · 星流等中转站 · DeepSeek 官方 · 阿里云百炼（Qwen）· 智谱 GLM · MiniMax · 本地 llama-server

配置项：Base URL、API Key、模型 ID、是否支持视觉、是否支持工具调用、思考参数写法、温度与上下文条数。

## 本地推理

不需要装 Termux，也不需要另开服务器：

- 仓库 `app/src/main/jniLibs/arm64-v8a/libllamaserver.so` 就是编译好的 **llama-server 可执行文件**（改名绕开打包限制）
- 启动时以子进程方式拉起，监听本地端口，App 通过 HTTP 与本机推理通信
- 支持 GGUF、`--jinja` 模板、mmproj 视觉投影（本地模型也能当「模型 2」看图）
- 每个本地模型可单独设上下文长度 / 线程 / GPU 层数等参数

> 顺手提一个踩过的坑：Jinja 聊天模板可以直接写进 GGUF 的 `tokenizer.chat_template`，比外挂 `--chat-template-file` 稳，换目录也不会丢。

## 构建

```powershell
# 测试版
.\gradlew.bat assembleDebug

# 正式版（R8 full mode）
.\gradlew.bat assembleRelease
```

产物：

| 版本 | 路径 | 包名 |
|---|---|---|
| 测试版 | `app/build/outputs/apk/debug/app-debug.apk` | `com.example.myai` |
| 正式版 | `app/build/outputs/apk/release/app-release.apk` | `com.example.myai.release` |
| 混淆映射 | `app/build/outputs/mapping/release/mapping.txt` | 崩溃堆栈回追用 |

两个版本可同时安装。当前都用 debug 证书签名（方便直接装机验证），**上架前请换成自己的 keystore**。

### 环境要求

JDK 11+ · Android SDK compileSdk 37 · minSdk 26 · NDK 30.0.16248370（仅当你要重新编译 native 二进制时需要）
只保留 `arm64-v8a` / `x86_64`，32 位 ARM 已被剔除（llama.cpp 在其上性能太差，且体积翻倍）。

### 关于 R8

正式版开启 `optimization { enable = true }`（裁剪 + 混淆 + 优化 + 资源压缩），keep 规则集中在 `app/src/main/keepRules/rules.keep`：

- PDFBox / FontBox（反射加载字体与滤镜）
- ML Kit OCR / 条码识别
- ONNX Runtime、JLaTeXMath、EdgeVDB（JNI + 反射）
- Symja 数学引擎全家族（apfloat / Kryo / log4j2 / jgrapht / choco / logicng …）
- WebView `@JavascriptInterface` 方法名
- Android 上不存在的 JVM 管理 / OSGi 类统一 `-dontwarn`

> 坑：`optimization.enable = true` 的 AGP 对缺失类默认**报错**而不是警告，新增依赖若引用 JVM-only 类，`assembleRelease` 会直接失败，需要补 `-dontwarn`。

## 技术栈

Kotlin + 原生 View（无 Compose，包体与启动速度优先）· OkHttp · Coroutines · Material Components ·
PDFBox-Android · ML Kit · ONNX Runtime · JLaTeXMath · Symja · libadb-android · llama.cpp（预编译）

<details>
<summary><b>目录结构</b></summary>

```
app/src/main/java/com/example/myai
├── net/       API 适配（ChatApi、思考参数、WebSearch、WebCrawler、LocalServer、McpClient、MathEngine…）
├── agent/     工具调用与 Agent 循环
├── ui/        页面与自定义控件
├── data/      存储（会话、模型、配置、知识库、记忆）
├── memory/    长期记忆
├── term/      内置终端
├── adb/       ADB 客户端封装
└── util/      工具类
app/src/main/assets      文档渲染前端、离线 embedding 模型
app/src/main/jniLibs     预编译 native 二进制
tools/                   辅助脚本
```

`third_party/`（vendored llama.cpp 源码）与 `dsh-Go-*` 体积过大未入库，需要时自行 clone。

</details>

## 常见问题

<details>
<summary><b>「关了思考」但模型还在想？</b></summary>

请用**临时设置 → 关闭思考**。模型设置里的档位「关」只是不发档位参数，很多端点（Obabo、SiliconFlow 等默认开思考）会自己决定继续思考；临时设置才会显式下发 `enable_thinking: false`。

</details>

<details>
<summary><b>本地模型启动失败 / 加载很久？</b></summary>

先确认模型是 GGUF 且量化档位适配手机内存（4B Q4 是甜点区）。首次加载要从存储读几十 GB 级别的页缓存，慢是正常的；参数量越大越吃内存，8GB RAM 机型建议不超过 4B。

</details>

<details>
<summary><b>正式版闪退，怎么定位？</b></summary>

抓 `adb logcat` 里的堆栈，配合 Release 附带的 `mapping.txt` 做 retrace，混淆后的类名即可还原。

</details>

## 已知限制

- 只有中文界面
- 本地推理仅 arm64 真机可用（x86_64 仅供模拟器）
- PC 端没有，纯 Android
- 项目按个人习惯演进，接口和 UI 都可能随时改

## 许可与第三方

本项目为个人项目，未附带正式开源许可文件；如需使用请先联系作者。

内置/依赖的第三方组件各自遵循其原始许可：llama.cpp（MIT）、PDFBox-Android（Apache-2.0）、
Symja（LGPL-3.0）、JLaTeXMath（GPL-2.0 + 字体例外）、ML Kit 与 ONNX Runtime（各自条款）、
libadb-android（Apache-2.0）。分发时请保留相应声明。

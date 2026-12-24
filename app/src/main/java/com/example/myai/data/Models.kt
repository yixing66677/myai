package com.example.myai.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 会话消息角色（与 PC 版 MsgRole 对应，JSON 中以名称入库）。 */
enum class MsgRole { User, Assistant }

/** 单个模型的配置项，序列化保存到 model_list.json。 */
data class ModelConfig(
    var displayName: String = "",
    var baseUrl: String = "",
    var apiKey: String = "",
    var modelId: String = "",
    var contextWindow: Int = 8192,
    var supportVision: Boolean = false,
    var reasoningEffort: String = "",   // minimal/low/medium/high/xhigh/max；空=不设置
    var reasoningStyle: String = "auto", // 思考参数与视频写法：auto(=OpenAI 兼容原样发)/deepseek/qwen/kimi/glm/minimax/openai_echo(兼容+回传思考草稿)/silent(一个都不发)
    var inputLimit: Int = 0,    // 输入上限 token；0=不限制（沿用模型端默认）
    var outputLimit: Int = 0,   // 输出上限 token；0=不限制（沿用模型端默认）
    var temperature: Double = 0.7,
    /** 出现惩罚 presence_penalty：只看词/话题之前出现过没有，正数更愿意换新说法。0=默认，不发该字段。 */
    var presencePenalty: Double = 0.0,
    /** 频率惩罚 frequency_penalty：按同一个词已出现的次数累加压制，专治复读和车轱辘话。0=默认，不发该字段。 */
    var frequencyPenalty: Double = 0.0,
    /** 模型是否支持 Function Call；关闭后聊天请求不发送任何 tools。旧配置缺省视为支持，保持旧行为。 */
    var supportsTools: Boolean = true,
    var imageOutput: Boolean = false,
    /** 图生图：是否接受之前生成/上传的图片作为参考进行编辑；不勾选时图生图工具不可用。 */
    var imageToImage: Boolean = false,
    /**
     * 一次请求多张参考图：勾了才能把多张图塞进同一次请求做融合（“A 的脸＋B 的衣服”）。
     * 只有 content 数组型接口（百炼原生）真正支持；OpenAI 兼容只有一个 image 字段，勾了也没用。
     */
    var multiReference: Boolean = false,
    var videoOutput: Boolean = false,
    /** 图生视频：是否接受参考图片生成视频；不勾选时图生视频工具不可用。 */
    var imageToVideo: Boolean = false,
    var audioOutput: Boolean = false,
    /** 能否听懂音频：勾选后录音/音频附件会以 input_audio 片段发给模型。 */
    var audioInput: Boolean = false,
    var audioVoice: String = "alloy",     // OpenAI 兼容音频音色，如 alloy/echo/nova
    var audioFormat: String = "wav",       // OpenAI 兼容音频输出格式 wav/mp3/opus
    var videoUnderstanding: Boolean = false,
    var imageSize: String = "",            // 图片尺寸 如 "1024*1024"；空=按比例或模型默认
    /**
     * 媒体接口类型（生图/生视频用哪套请求格式）：
     * auto=按域名自动判断（老行为）；dashscope=百炼原生；openai=OpenAI 兼容；siliconflow=硅基流动。
     */
    var mediaApiStyle: String = "auto",
    /** 非百炼接口的尺寸字段：auto（老行为）/size/image_size/aspect_ratio/none（不发）。 */
    var imageSizeField: String = "auto",
    /** 图片比例："1:1"/"4:3"/"3:4"/"16:9"/"9:16"/"3:2"/"2:3"/"21:9"；空=不指定。 */
    var imageAspectRatio: String = "",
    var imagePromptExtend: Boolean = true, // DashScope 提示词自动扩写
    var videoResolution: String = "480P",  // 视频分辨率 "480P"/"720P"/"1080P"
    var videoRatio: String = "adaptive",   // 画幅 "adaptive"/"16:9"/"9:16"/"1:1"
    var videoDuration: Int = 5,            // 视频时长（秒）
    var mediaBaseUrl: String = "",         // 媒体生成完整端点地址；空=使用 BaseURL
    var isLocal: Boolean = false,          // true=内置 llama.cpp 本地推理，不走网络请求
    var localPath: String = "",            // 本地 .gguf 的绝对路径（私有目录下）
    var mmprojPath: String = "",           // 配套的视觉投影文件（mmproj），可空
    var localVision: Boolean = false,       // true=这条记录本身是一个视觉模型文件
    var kvCacheType: String = "f16",       // 本地模型 KV 缓存类型：f16/q8_0/q4_0
    var mmprojEnabled: Boolean = true       // 本地模型是否启用已保存的 mmproj 视觉文件
) {
    /** 本地模型允许的 KV 缓存类型；未知值回退 f16，避免启动参数把 llama-server 顶掉。 */
    fun validKvCacheType(): String = if (kvCacheType in listOf("f16", "q8_0", "q4_0")) kvCacheType else "f16"
    /** 是否为可对话的本地主模型（视觉文件不能单独对话）。 */
    val isLocalChat: Boolean get() = isLocal && !localVision
    /** 下拉展示名称：显示名称为空时退化为 ModelId。 */
    fun label(): String = when {
        displayName.isNotBlank() -> displayName
        modelId.isNotBlank() -> modelId
        else -> "(未命名模型)"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("DisplayName", displayName)
        .put("BaseUrl", baseUrl)
        .put("ApiKey", apiKey)
        .put("ModelId", modelId)
        .put("ContextWindow", contextWindow)
        .put("SupportVision", supportVision)
        .put("ReasoningEffort", reasoningEffort)
        .put("ReasoningStyle", reasoningStyle)
        .put("InputLimit", inputLimit)
        .put("OutputLimit", outputLimit)
        .put("Temperature", temperature)
        .put("PresencePenalty", presencePenalty)
        .put("FrequencyPenalty", frequencyPenalty)
        .put("SupportsTools", supportsTools)
        .put("ImageOutput", imageOutput)
        .put("ImageToImage", imageToImage)
        .put("MultiReference", multiReference)
        .put("VideoOutput", videoOutput)
        .put("ImageToVideo", imageToVideo)
        .put("AudioOutput", audioOutput)
        .put("AudioInput", audioInput)
        .put("AudioVoice", audioVoice)
        .put("AudioFormat", audioFormat)
        .put("VideoUnderstanding", videoUnderstanding)
        .put("ImageSize", imageSize)
        .put("MediaApiStyle", mediaApiStyle)
        .put("ImageSizeField", imageSizeField)
        .put("ImageAspectRatio", imageAspectRatio)
        .put("ImagePromptExtend", imagePromptExtend)
        .put("VideoResolution", videoResolution)
        .put("VideoRatio", videoRatio)
        .put("VideoDuration", videoDuration)
        .put("MediaBaseUrl", mediaBaseUrl)
        .put("IsLocal", isLocal)
        .put("LocalPath", localPath)
        .put("MmprojPath", mmprojPath)
        .put("LocalVision", localVision)
        .put("KvCacheType", validKvCacheType())
        .put("MmprojEnabled", mmprojEnabled)

    companion object {
        fun fromJson(o: JSONObject): ModelConfig = ModelConfig(
            displayName = o.optString("DisplayName"),
            baseUrl = o.optString("BaseUrl"),
            apiKey = o.optString("ApiKey"),
            modelId = o.optString("ModelId"),
            contextWindow = o.optInt("ContextWindow", 8192),
            supportVision = o.optBoolean("SupportVision", false),
            reasoningEffort = o.optString("ReasoningEffort"),
            reasoningStyle = o.optString("ReasoningStyle").ifEmpty { "auto" },
            inputLimit = o.optInt("InputLimit", 0),
            outputLimit = o.optInt("OutputLimit", 0),
            temperature = o.optDouble("Temperature", 0.7),
            // 老配置里没有这两项，optDouble 默认 0.0＝不发，行为与以前完全一致
            presencePenalty = o.optDouble("PresencePenalty", 0.0),
            frequencyPenalty = o.optDouble("FrequencyPenalty", 0.0),
            supportsTools = o.optBoolean("SupportsTools", true),
            imageOutput = o.optBoolean("ImageOutput", false),
            imageToImage = o.optBoolean("ImageToImage", false),
            multiReference = o.optBoolean("MultiReference", false),
            videoOutput = o.optBoolean("VideoOutput", false),
            // 旧版视频模型已允许参考图片；迁移时保留旧行为，避免升级后图生视频突然不可用。
            imageToVideo = o.optBoolean("ImageToVideo", o.optBoolean("VideoOutput", false)),
            audioOutput = o.optBoolean("AudioOutput", false),
            audioInput = o.optBoolean("AudioInput", false),
            audioVoice = o.optString("AudioVoice").ifBlank { "alloy" },
            audioFormat = o.optString("AudioFormat").ifBlank { "wav" },
            videoUnderstanding = o.optBoolean("VideoUnderstanding", false),
            imageSize = o.optString("ImageSize"),
            // 老配置没有这三项：auto/auto/空＝完全沿用旧行为（按域名判断、只给硅基流动发 image_size）
            mediaApiStyle = o.optString("MediaApiStyle").ifBlank { "auto" },
            imageSizeField = o.optString("ImageSizeField").ifBlank { "auto" },
            imageAspectRatio = o.optString("ImageAspectRatio"),
            imagePromptExtend = o.optBoolean("ImagePromptExtend", true),
            videoResolution = o.optString("VideoResolution").ifBlank { "480P" },
            videoRatio = o.optString("VideoRatio").ifBlank { "adaptive" },
            videoDuration = o.optInt("VideoDuration", 5),
            mediaBaseUrl = o.optString("MediaBaseUrl"),
            isLocal = o.optBoolean("IsLocal", false),
            localPath = o.optString("LocalPath"),
            mmprojPath = o.optString("MmprojPath"),
            localVision = o.optBoolean("LocalVision", false),
            kvCacheType = o.optString("KvCacheType").ifBlank { "f16" }.let { if (it in listOf("f16", "q8_0", "q4_0")) it else "f16" },
            mmprojEnabled = o.optBoolean("MmprojEnabled", true)
        )
    }
}

/** 全局设置，单独保存到 config.json（与模型列表分开）。systemPrompt1 给模型1，systemPrompt2 给模型2（看图指令）。 */
data class AppConfig(
    var systemPrompt1: String = "",
    var systemPrompt2: String = "",
    var systemPromptAgent: String = "",
    var proxy: String = "",
    var selectedModel1: String = "",
    var selectedModel2: String = "",
    var agentNormCoord: Boolean = false,
    var selectedAgentModel: String = "",
    var webSearchBaiduEnabled: Boolean = false,
    var webSearchBaiduApi: String = "",
    var webSearchBaiduKey: String = "",
    var webSearchBaiduModel: String = "",
    var webSearchBaiduCount: Int = 5,
    var webSearchVolcEnabled: Boolean = false,
    var webSearchVolcApi: String = "",
    var webSearchVolcKey: String = "",
    var webSearchVolcCount: Int = 5,
    var webSearchVolcMaxSnippet: Int = 500,
    var userBubbleLines: Int = 0,   // 用户气泡最多显示行数；0=全部显示
    var aiBubbleLines: Int = 0,     // AI 气泡最多显示行数；0=全部显示
    var aiCollapseWhenDone: Boolean = true, // 仅对已完成的 AI 回复折叠（生成中不折叠，避免抖动/空截断）
    var codeBlockLines: Int = 17,   // 代码块（特殊窗口）默认显示行数；0=全部显示
    @Volatile var calculatorEnabled: Boolean = false,
    @Volatile var imageGenerationEnabled: Boolean = false,
    @Volatile var videoGenerationEnabled: Boolean = false,
    @Volatile var browserEnabled: Boolean = false,
    @Volatile var subagentEnabled: Boolean = false,
    @Volatile var askModel2Enabled: Boolean = false, // 问模型2问题：独立纯文本问答，只返回正文，不返回思考
    @Volatile var openAppEnabled: Boolean = false,
    @Volatile var adbEnabled: Boolean = false,
    @Volatile var imageScrambleEnabled: Boolean = false, // 图片混淆还原（分块打乱 / 还原）
    @Volatile var askUserEnabled: Boolean = true, // 询问用户（选项卡）：模型缺信息时弹卡片问，可随时关掉
    @Volatile var artifactEnabled: Boolean = true, // 对话产物工具（保存/列表/读取/搜索/按行编辑）：默认开，关闭后不下发这 5 个工具定义
    @Volatile var ttsToolEnabled: Boolean = false, // 语音合成工具（模型可主动调 synthesize_speech 生成语音卡片）：默认关
    @Volatile var mapEnabled: Boolean = false, // 地图技能（腾讯位置服务：搜地点/查路线/调起导航）：默认关，需在全局设置填 API Key
    @Volatile var mapProEnabled: Boolean = false, // 地图（详细版，给大模型用）：map_pro_* 全套腾讯 WebService 工具，和上一条共用同一个 Key
    var mapApiKey: String = "", // 腾讯位置服务 WebService API Key（全局设置 → 地图）
    // 高级功能里的两个开关：是否把环境信息写进系统提示词（关掉后提示词里就不带对应内容）
    @Volatile var sendTimeToModel: Boolean = true,      // 把当前时间发给模型（默认开，和以前一样）
    @Volatile var sendLocationToModel: Boolean = false, // 把当前所在位置发给模型（默认关）
    @Volatile var askUserTimeoutSec: Int = 120, // ask_user 等用户几秒，超时按已选内容继续
    var adbOutputLimitKb: Int = 16, // ADB 单条 shell 命令输出上限（KB），超出后 truncated=true
    @Volatile var mcpOutputLimitChars: Int = 24000, // 单条 MCP 工具结果返回给模型的字符上限
    @Volatile var audioSampleRate: Int = 16000,   // 录音采样率：16000（识别够用、体积小）/ 44100
    @Volatile var audioNoiseSuppress: Boolean = true, // 录音降噪：AEC 回声消除 + NS 噪声抑制 + AGC 自动增益
    @Volatile var localLanAccess: Boolean = false, // 本地模型服务是否允许局域网访问（电脑通过 WiFi 调手机模型）
    // 局域网 API 网关：把手机里存的模型（云端 + 本地）统一暴露成一个 OpenAI 兼容接口，带 API Key。
    @Volatile var lanApiEnabled: Boolean = false,  // 开关，默认关；关着不监听任何端口
    @Volatile var lanApiPort: Int = 18080,         // 对外端口，用户可改（1024~65535）
    @Volatile var lanApiKey: String = "",          // 访问密钥；空值首次启用时自动生成
    // 内网穿透：默认走 Cloudflare 免登录快速隧道（临时域名）；填了 Token+域名就走固定隧道（不受限流）
    @Volatile var tunnelToken: String = "",        // Cloudflare 隧道 Token；空=快速隧道
    @Volatile var tunnelHost: String = "",         // 固定隧道绑定的域名（如 ai.example.com）；空=没有固定域名
    @Volatile var autoBackupEnabled: Boolean = false, // 自动备份：默认关闭，需在「数据备份/恢复」里手动开启
    @Volatile var agentEngine: String = "accessibility",  // 自动操作引擎："accessibility"（默认）/ "adb"
    @Volatile var imageModelKey: String = "",   // 生成图片指定模型（displayName+"\n"+modelId）；空=自动按能力挑
    @Volatile var videoModelKey: String = "",   // 生成视频指定模型；空=自动
    @Volatile var subagentMaxDepth: Int = 1,    // 子代理最大递归深度（1=子助手不能再派子助手）
    @Volatile var subagentConcurrency: Int = 1, // 子代理同时运行上限（1=顺序执行）
    @Volatile var subagentMaxTasks: Int = 6,    // 单次 subagent 调用的子任务数上限
    @Volatile var subagentAllowModelChoice: Boolean = false, // 允许 AI 给子代理选模型
    @Volatile var agentToolCallsPerStep: Int = 16, // 每步并行/顺序工具调用上限
    @Volatile var agentToolConcurrency: Int = 4,   // 顶层工具一轮最多同时跑几个（安全子集并行）
    @Volatile var agentPreserveThinking: Boolean = false, // 工具续答时把上一步思考并入 content 回传给模型（路线A，默认关）
    var docPageLimit: Int = 30,     // 每份文档最多转成多少页图喂模型（docx/doc/ppt/pptx/pdf 共用）
    var previewPageLimit: Int = 60, // 「浏览附件」人工预览时最多排多少页（只是给人看，不受发送体积预算约束）
    var sheetLimit: Int = 40,        // xls/xlsx 最多解析多少个工作表（超出的工作表不展开）
    var imageBudgetMb: Int = 8,      // 单条消息附件图片原始字节预算（MB），超了少带几页/几张并明说
    var videoFrameCount: Int = 8,     // 视频降级抽帧最大张数；1~30
    var videoFrameIntervalSec: Double = 0.0, // 抽帧间隔秒；0=按帧数均匀分布，0.1~60=每隔 N 秒一张，仍受最大张数限制
    var chartPoints: Int = 60,        // 图表摘要每个系列最多摘多少个数据点
    var chartTextChars: Int = 8000,   // 图表摘要总文字长度上限（字符）
    // 「对话产物」四项上限，都在高级设置里可改（默认值就是以前写死的常量）
    var attachInlineChars: Int = 200_000,      // 文本附件超过这个字符数就不整篇塞进对话，改成走产物工具按行取
    var artifactMaxChars: Int = 20_000_000,    // 单个产物正文上限（字符）
    var artifactReadLines: Int = 2000,         // artifact_read / find 单次最多给模型多少行 / 多少条命中
    var artifactSubMax: Int = 200,            // 批量替换（sub）单次最多命中多少处，防一个短串到处替换
    var artifactSubConfirm: Int = 50,         // sub 没写 expect 时，命中超过这个数就先不写盘、要模型确认
    var artifactMaxCount: Int = 300,           // 产物条数上限，超了先淘汰最旧的自动收集产物
    var toolArgsMaxChars: Int = 200_000,       // 单次工具调用参数上限（字符），超了模型整篇重写文件会报「参数过长」
    // 电脑 LibreOffice 排版：doc/docx/ppt/pptx 发给局域网里的电脑排版，手机只负责把回传的 PDF 逐页出图。
    @Volatile var loRemoteOn: Boolean = false,      // 开关，默认关（关了就走本机原生渲染，一切照旧）
    @Volatile var loRemoteAddr: String = "",        // 电脑地址：IP 或 IP:端口，例如 192.168.1.55:8765
    @Volatile var loRemoteToken: String = "",       // 口令，要和电脑端 --token 一致；电脑端没设就留空
    var browserEngine: Int = 0,  // 浏览器记住的默认搜索引擎索引（0=必应 1=百度 2=搜狗）
    var browserResolveMax: Int = 6, // 浏览器 links=resolve 时最多把几条搜索跳转壳解析成真实地址
    // 「临时设置」页的三项：刻意独立于模型配置，改哪条都只影响发请求的方式，不动任何历史数据。
    @Volatile var tempNoHistory: Boolean = false,   // true=每次发送只带本轮提问，不带之前的聊天内容
    @Volatile var tempReasoning: String = "",       // ""=不改；"off"=强制关思考；其它=按该档位下发（优先于 ModelConfig.reasoningEffort）
    @Volatile var tempTemperature: Double = -1.0,   // -1=不改；0~2=强制该温度（优先于 ModelConfig.temperature）
    // token 预估校准系数：按实测「实际/预估」自动学习。0=还没样本，按 1.0 算。
    // 中文在各家分词器里的密度差别很大（Qwen 系约 0.6~0.7 token/字，cl100k 系约 1.3），
    // 只靠字符规则必然有系统偏差，所以用实测比值把它压回来。
    @Volatile var estCalIn: Float = 0f,
    @Volatile var estCalOut: Float = 0f,
    // 校准系数的「口径版本」：字符估算规则一改（比如中文密度从 1.0 调成 0.7），
    // 老系数就是按另一套算法学的，必须作废重学，否则会二次打折。
    @Volatile var estCalVer: Int = 0,
    var theme: String = "system",  // "light" / "dark" / "black" / "system"
    // 安全模式：给窗口加 FLAG_SECURE → 截屏/录屏被系统拦下（提示"由于该应用限制…"），
    // 多任务缩略图也变白，跟快手那种一样。默认关。
    @Volatile var securityMode: Boolean = false,
    // 长期记忆：true=发消息时按向量召回本会话记忆，并作为「附件」随本轮提问发送；false=完全不用记忆。
    // 默认开，面板里可随时关掉。
    @Volatile var memoryEnabled: Boolean = true,
    // 长期记忆自动召回条数（1~10，默认 3）
    @Volatile var memoryRecallTopK: Int = 3
) {
    fun toJson(): JSONObject = JSONObject()
        .put("SystemPrompt1", systemPrompt1)
        .put("SystemPrompt2", systemPrompt2)
        .put("SystemPromptAgent", systemPromptAgent)
        .put("Proxy", proxy)
        .put("SelectedModel1", selectedModel1)
        .put("SelectedModel2", selectedModel2)
        .put("AgentNormCoord", agentNormCoord)
        .put("SelectedAgentModel", selectedAgentModel)
        .put("WebSearchBaiduEnabled", webSearchBaiduEnabled)
        .put("WebSearchBaiduApi", webSearchBaiduApi)
        .put("WebSearchBaiduKey", webSearchBaiduKey)
        .put("WebSearchBaiduModel", webSearchBaiduModel)
        .put("WebSearchBaiduCount", webSearchBaiduCount)
        .put("WebSearchVolcEnabled", webSearchVolcEnabled)
        .put("WebSearchVolcApi", webSearchVolcApi)
        .put("WebSearchVolcKey", webSearchVolcKey)
        .put("WebSearchVolcCount", webSearchVolcCount)
        .put("WebSearchVolcMaxSnippet", webSearchVolcMaxSnippet)
        .put("UserBubbleLines", userBubbleLines)
        .put("AiBubbleLines", aiBubbleLines)
        .put("AiCollapseWhenDone", aiCollapseWhenDone)
        .put("CodeBlockLines", codeBlockLines)
        .put("CalculatorEnabled", calculatorEnabled)
        .put("ImageGenerationEnabled", imageGenerationEnabled)
        .put("VideoGenerationEnabled", videoGenerationEnabled)
        .put("BrowserEnabled", browserEnabled)
        .put("SubagentEnabled", subagentEnabled)
        .put("AskModel2Enabled", askModel2Enabled)
        .put("OpenAppEnabled", openAppEnabled)
        .put("AdbEnabled", adbEnabled)
        .put("ImageScrambleEnabled", imageScrambleEnabled)
        .put("AdbOutputLimitKb", adbOutputLimitKb)
        .put("McpOutputLimitChars", mcpOutputLimitChars)
        .put("AudioSampleRate", audioSampleRate)
        .put("AudioNoiseSuppress", audioNoiseSuppress)
        .put("AskUserEnabled", askUserEnabled)
        .put("ArtifactEnabled", artifactEnabled)
        .put("TtsToolEnabled", ttsToolEnabled)
        .put("MapEnabled", mapEnabled)
        .put("MapProEnabled", mapProEnabled)
        .put("MapApiKey", mapApiKey)
        .put("SendTimeToModel", sendTimeToModel)
        .put("SendLocationToModel", sendLocationToModel)
        .put("AskUserTimeoutSec", askUserTimeoutSec)
        .put("LocalLanAccess", localLanAccess)
        .put("LanApiEnabled", lanApiEnabled)
        .put("LanApiPort", lanApiPort)
        .put("LanApiKey", lanApiKey)
        .put("TunnelToken", tunnelToken)
        .put("TunnelHost", tunnelHost)
        .put("AutoBackupEnabled", autoBackupEnabled)
        .put("AgentEngine", agentEngine)
        .put("ImageModelKey", imageModelKey)
        .put("VideoModelKey", videoModelKey)
        .put("SubagentMaxDepth", subagentMaxDepth)
        .put("SubagentConcurrency", subagentConcurrency)
        .put("SubagentMaxTasks", subagentMaxTasks)
        .put("SubagentAllowModelChoice", subagentAllowModelChoice)
        .put("AgentToolCallsPerStep", agentToolCallsPerStep)
        .put("AgentToolConcurrency", agentToolConcurrency)
        .put("AgentPreserveThinking", agentPreserveThinking)
        .put("DocPageLimit", docPageLimit)
        .put("PreviewPageLimit", previewPageLimit)
        .put("SheetLimit", sheetLimit)
        .put("ImageBudgetMb", imageBudgetMb)
        .put("VideoFrameCount", videoFrameCount)
        .put("VideoFrameIntervalSec", videoFrameIntervalSec)
        .put("ChartPoints", chartPoints)
        .put("ChartTextChars", chartTextChars)
        .put("AttachInlineChars", attachInlineChars)
        .put("ArtifactMaxChars", artifactMaxChars)
        .put("ArtifactReadLines", artifactReadLines)
            .put("ArtifactSubMax", artifactSubMax)
            .put("ArtifactSubConfirm", artifactSubConfirm)
        .put("ArtifactMaxCount", artifactMaxCount)
        .put("ToolArgsMaxChars", toolArgsMaxChars)
        .put("LoRemoteOn", loRemoteOn)
        .put("LoRemoteAddr", loRemoteAddr)
        .put("LoRemoteToken", loRemoteToken)
        .put("BrowserEngine", browserEngine)
        .put("BrowserResolveMax", browserResolveMax)
        .put("TempNoHistory", tempNoHistory)
        .put("TempReasoning", tempReasoning)
        .put("EstCalIn", estCalIn)
        .put("EstCalOut", estCalOut)
        .put("EstCalVer", estCalVer)
        .put("TempTemperature", tempTemperature)
        .put("Theme", theme)
        .put("SecurityMode", securityMode)
        .put("MemoryEnabled", memoryEnabled)
        .put("MemoryRecallTopK", memoryRecallTopK)

    companion object {
        fun fromJson(o: JSONObject): AppConfig = AppConfig(
            // 兼容旧版单字段 SystemPrompt：无 SystemPrompt1 时迁移为模型1提示词
            systemPrompt1 = if (o.has("SystemPrompt1")) o.optString("SystemPrompt1") else o.optString("SystemPrompt"),
            systemPrompt2 = o.optString("SystemPrompt2"),
            systemPromptAgent = o.optString("SystemPromptAgent"),
            proxy = o.optString("Proxy"),
            selectedModel1 = o.optString("SelectedModel1"),
            selectedModel2 = o.optString("SelectedModel2"),
            agentNormCoord = o.optBoolean("AgentNormCoord", false),
            selectedAgentModel = o.optString("SelectedAgentModel"),
            webSearchBaiduEnabled = o.optBoolean("WebSearchBaiduEnabled", false),
            webSearchBaiduApi = o.optString("WebSearchBaiduApi"),
            webSearchBaiduKey = o.optString("WebSearchBaiduKey"),
            webSearchBaiduModel = o.optString("WebSearchBaiduModel", ""),
            webSearchBaiduCount = o.optInt("WebSearchBaiduCount", 5),
            webSearchVolcEnabled = o.optBoolean("WebSearchVolcEnabled", false),
            webSearchVolcApi = o.optString("WebSearchVolcApi"),
            webSearchVolcKey = o.optString("WebSearchVolcKey"),
            webSearchVolcCount = o.optInt("WebSearchVolcCount", 5),
            webSearchVolcMaxSnippet = o.optInt("WebSearchVolcMaxSnippet", 500),
            userBubbleLines = o.optInt("UserBubbleLines", 0),
            aiBubbleLines = o.optInt("AiBubbleLines", 0),
            aiCollapseWhenDone = o.optBoolean("AiCollapseWhenDone", true),
            codeBlockLines = o.optInt("CodeBlockLines", 17),
            calculatorEnabled = o.optBoolean("CalculatorEnabled", false),
            imageGenerationEnabled = o.optBoolean("ImageGenerationEnabled", false),
            videoGenerationEnabled = o.optBoolean("VideoGenerationEnabled", false),
            browserEnabled = o.optBoolean("BrowserEnabled", false),
            subagentEnabled = o.optBoolean("SubagentEnabled", false),
            askModel2Enabled = o.optBoolean("AskModel2Enabled", false),
            openAppEnabled = o.optBoolean("OpenAppEnabled", false),
            adbEnabled = o.optBoolean("AdbEnabled", false),
            imageScrambleEnabled = o.optBoolean("ImageScrambleEnabled", false),
            adbOutputLimitKb = o.optInt("AdbOutputLimitKb", 16).coerceIn(1, 256),
            mcpOutputLimitChars = o.optInt("McpOutputLimitChars", 24000).coerceIn(1000, 64000),
            audioSampleRate = if (o.optInt("AudioSampleRate", 16000) == 44100) 44100 else 16000,
            audioNoiseSuppress = o.optBoolean("AudioNoiseSuppress", true),
            askUserEnabled = o.optBoolean("AskUserEnabled", true),
            artifactEnabled = o.optBoolean("ArtifactEnabled", true),
            ttsToolEnabled = o.optBoolean("TtsToolEnabled", false),
            mapEnabled = o.optBoolean("MapEnabled", false),
            mapProEnabled = o.optBoolean("MapProEnabled", false),
            mapApiKey = o.optString("MapApiKey", ""),
            sendTimeToModel = o.optBoolean("SendTimeToModel", true),
            sendLocationToModel = o.optBoolean("SendLocationToModel", false),
            askUserTimeoutSec = o.optInt("AskUserTimeoutSec", 120).coerceIn(0, 600),
            localLanAccess = o.optBoolean("LocalLanAccess", false),
            lanApiEnabled = o.optBoolean("LanApiEnabled", false),
            lanApiPort = o.optInt("LanApiPort", 18080),
            lanApiKey = o.optString("LanApiKey", ""),
            tunnelToken = o.optString("TunnelToken", ""),
            tunnelHost = o.optString("TunnelHost", ""),
            autoBackupEnabled = o.optBoolean("AutoBackupEnabled", false),
            agentEngine = if (o.optString("AgentEngine", "accessibility") == "adb") "adb" else "accessibility",
            imageModelKey = o.optString("ImageModelKey", ""),
            videoModelKey = o.optString("VideoModelKey", ""),
            subagentMaxDepth = o.optInt("SubagentMaxDepth", 1).coerceIn(1, 3),
            subagentConcurrency = o.optInt("SubagentConcurrency", 1).coerceIn(1, 8),
            subagentMaxTasks = o.optInt("SubagentMaxTasks", 6).coerceIn(1, 16),
            subagentAllowModelChoice = o.optBoolean("SubagentAllowModelChoice", false),
            agentToolCallsPerStep = o.optInt("AgentToolCallsPerStep", 16).coerceIn(1, 64),
            agentToolConcurrency = o.optInt("AgentToolConcurrency", 4).coerceIn(1, 8),
            agentPreserveThinking = o.optBoolean("AgentPreserveThinking", false),
            docPageLimit = o.optInt("DocPageLimit", 30).coerceIn(1, 100),
            previewPageLimit = o.optInt("PreviewPageLimit", 60).coerceIn(1, 300),
            sheetLimit = o.optInt("SheetLimit", 40).coerceIn(1, 200),
            imageBudgetMb = o.optInt("ImageBudgetMb", 8).coerceIn(1, 15),
            videoFrameCount = o.optInt("VideoFrameCount", 8).coerceIn(1, 30),
            videoFrameIntervalSec = o.optDouble("VideoFrameIntervalSec", 0.0).coerceIn(0.0, 60.0),
            chartPoints = o.optInt("ChartPoints", 60).coerceIn(10, 200),
            chartTextChars = o.optInt("ChartTextChars", 8000).coerceIn(1000, 32000),
            attachInlineChars = o.optInt("AttachInlineChars", 200_000).coerceIn(1_000, 20_000_000),
            artifactMaxChars = o.optInt("ArtifactMaxChars", 20_000_000).coerceIn(10_000, 200_000_000),
            artifactReadLines = o.optInt("ArtifactReadLines", 2000).coerceIn(50, 20_000),
        artifactSubMax = o.optInt("ArtifactSubMax", 200).coerceIn(10, 100_000),
        artifactSubConfirm = o.optInt("ArtifactSubConfirm", 50).coerceIn(1, 100_000),
            artifactMaxCount = o.optInt("ArtifactMaxCount", 300).coerceIn(20, 5_000),
            toolArgsMaxChars = o.optInt("ToolArgsMaxChars", 200_000).coerceIn(8_192, 20_000_000),
            loRemoteOn = o.optBoolean("LoRemoteOn", false),
            loRemoteAddr = o.optString("LoRemoteAddr", ""),
            loRemoteToken = o.optString("LoRemoteToken", ""),
            browserEngine = o.optInt("BrowserEngine", 0),
            browserResolveMax = o.optInt("BrowserResolveMax", 6).coerceIn(1, 20),
            tempNoHistory = o.optBoolean("TempNoHistory", false),
            tempReasoning = o.optString("TempReasoning", ""),
            estCalIn = o.optDouble("EstCalIn", 0.0).toFloat(),
            estCalOut = o.optDouble("EstCalOut", 0.0).toFloat(),
            estCalVer = o.optInt("EstCalVer", 0),
            // 老配置没有这一项；-1 是「不改」哨兵，NaN（历史脏数据）同样按不改处理
            tempTemperature = o.optDouble("TempTemperature", -1.0).takeIf { !it.isNaN() } ?: -1.0,
            theme = o.optString("Theme", "system"),
            securityMode = o.optBoolean("SecurityMode", false),
            memoryEnabled = o.optBoolean("MemoryEnabled", true),
            memoryRecallTopK = o.optInt("MemoryRecallTopK", 3).coerceIn(1, 10)
        )
    }
}

/**
 * 一个附件（文档或图片）的解析结果。
 * 图片：base64 为压缩后的编码（不含 data: 前缀）；sourcePath 为落盘原图路径。
 * 保存会话时 MainActivity 会对已有 sourcePath 的图片清空 base64，重启后按路径重建预览。
 * 文档：extractedText 为提取出的纯文本。
 * 长期记忆附件例外：正文只存在 .md 文件里，extractedText 为空，发送时按 sourcePath 读盘，
 * 会话 JSON 只记路径与 charCount（字数），避免每轮把 1~2KB 正文写进 sessions.json。
 * PDF 视觉解析：pageImages 存放逐页渲染的压缩图片，随最新用户消息以 image_url 发送。
 */
data class Attachment(
    var fileName: String = "",
    var size: Long = 0,
    var isImage: Boolean = false,
    var isAudio: Boolean = false,
    var base64: String? = null,
    var mediaType: String? = null,
    var extractedText: String? = null,
    var sourcePath: String? = null,
    var originUri: String? = null,
    /** 正文只落盘、不进 JSON 的附件（目前是长期记忆）用这个字段显示字数；普通附件为 0。 */
    var charCount: Int = 0,
    var pageImages: MutableList<Attachment> = mutableListOf(),
    /** 文档/表格里内嵌的原始图片（docx 页图之外、xlsx 工作表插图等），随消息作为图片附件发送。 */
    var inlineImages: MutableList<Attachment> = mutableListOf(),
    /** 同一批生成媒体的分组 ID；图片编号按组内顺序展示和引用。 */
    var mediaGroupId: String? = null,
    /** 同一批生成媒体中的序号，从 1 开始。 */
    var mediaIndex: Int = 0,
    /** 本附件由哪个参考图片文件名修正而来；普通生成图片为空。 */
    var referenceFileName: String? = null,
    /** 页图渲染器版本：旧 PPT 附件再打开时按新渲染器重排，避免一直显示修复前的缓存页图。 */
    var renderVersion: Int = 0
) {
    /** 本附件贡献给请求的图片：自身（图片附件）、逐页渲染图、文档内嵌图片。 */
    fun requestImages(): List<Attachment> =
        if (isImage) listOf(this) else pageImages + inlineImages

    fun toJson(): JSONObject = JSONObject()
        .put("FileName", fileName)
        .put("Size", size)
        .put("IsImage", isImage)
        .put("IsAudio", isAudio)
        .put("Base64", base64 ?: JSONObject.NULL)
        .put("MediaType", mediaType ?: JSONObject.NULL)
        .put("ExtractedText", extractedText ?: JSONObject.NULL)
        .put("SourcePath", sourcePath ?: JSONObject.NULL)
        .put("OriginUri", originUri ?: JSONObject.NULL)
        .put("CharCount", charCount)
        .put("PageImages", JSONArray().apply { pageImages.forEach { put(it.toJson()) } })
        .put("InlineImages", JSONArray().apply { inlineImages.forEach { put(it.toJson()) } })
        .put("MediaGroupId", mediaGroupId ?: JSONObject.NULL)
        .put("MediaIndex", mediaIndex)
        .put("ReferenceFileName", referenceFileName ?: JSONObject.NULL)
        .put("RenderVersion", renderVersion)

    companion object {
        fun fromJson(o: JSONObject): Attachment {
            val pages = mutableListOf<Attachment>()
            val arr = o.optJSONArray("PageImages")
            if (arr != null) for (i in 0 until arr.length()) pages.add(Attachment.fromJson(arr.getJSONObject(i)))
            val inline = mutableListOf<Attachment>()
            val iarr = o.optJSONArray("InlineImages")
            if (iarr != null) for (i in 0 until iarr.length()) inline.add(Attachment.fromJson(iarr.getJSONObject(i)))
            return Attachment(
                fileName = o.optString("FileName"),
                size = o.optLong("Size"),
                isImage = o.optBoolean("IsImage"),
                isAudio = o.optBoolean("IsAudio"),
                base64 = o.optString("Base64").takeIf { it.isNotEmpty() && it != "null" },
                mediaType = o.optString("MediaType").takeIf { it.isNotEmpty() && it != "null" },
                extractedText = o.optString("ExtractedText").takeIf { it.isNotEmpty() && it != "null" },
                sourcePath = o.optString("SourcePath").takeIf { it.isNotEmpty() && it != "null" },
                originUri = o.optString("OriginUri").takeIf { it.isNotEmpty() && it != "null" },
                charCount = o.optInt("CharCount", 0),
                pageImages = pages,
                inlineImages = inline,
                mediaGroupId = o.optString("MediaGroupId").takeIf { it.isNotEmpty() && it != "null" },
                mediaIndex = o.optInt("MediaIndex", 0),
                referenceFileName = o.optString("ReferenceFileName").takeIf { it.isNotEmpty() && it != "null" },
                renderVersion = o.optInt("RenderVersion", 0)
            )
        }
    }
}

/** 会话中的一条消息（可序列化；发送内容按 text+attachments 重建）。 */
data class SessionMessage(
    var role: MsgRole = MsgRole.User,
    var text: String = "",
    var reasoning: String = "",
    var time: Long = System.currentTimeMillis(),
    var attachments: MutableList<Attachment> = mutableListOf(),
    var blocks: List<ResponseBlock> = emptyList(),
    var favorited: Boolean = false,
    /** 气泡展示用文本；为空则回退到 text。用于把网页/文档全文只发给模型、气泡里仅留问题+附件名。 */
    var display: String? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("Role", role.name)
        .put("Text", text)
        .put("Reasoning", reasoning)
        .put("Time", time)
        .put("Attachments", JSONArray().apply { attachments.forEach { put(it.toJson()) } })
        .put("Blocks", JSONArray().apply { blocks.forEach { put(it.toJson()) } })
        .put("Favorited", favorited)
        .put("Display", display ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject): SessionMessage {
            val atts = mutableListOf<Attachment>()
            val arr = o.optJSONArray("Attachments")
            if (arr != null) for (i in 0 until arr.length()) atts.add(Attachment.fromJson(arr.getJSONObject(i)))
            return SessionMessage(
                role = if (o.optString("Role") == "Assistant") MsgRole.Assistant else MsgRole.User,
                text = o.optString("Text"),
                reasoning = o.optString("Reasoning"),
                time = o.optLong("Time", System.currentTimeMillis()),
                attachments = atts,
                blocks = o.optJSONArray("Blocks")?.let { blocks ->
                    (0 until blocks.length()).map { ResponseBlock.fromJson(blocks.getJSONObject(it)) }
                } ?: emptyList(),
                favorited = o.optBoolean("Favorited", false),
                display = o.optString("Display").takeIf { it.isNotEmpty() && it != "null" }
            )
        }
    }
}

/** 一个会话任务，保存到 sessions.json 的"最近任务"列表。 */
data class Session(
    var id: String = UUID.randomUUID().toString().replace("-", ""),
    var title: String = "",
    var createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
    var messages: MutableList<SessionMessage> = mutableListOf(),
    var usageIn: Long = 0,
    var usageOut: Long = 0,
    var usageTotal: Long = 0,
    /** 输入预估累计（每轮请求体估算之和）。和 usageIn 一样只加不减，删消息/重发不回退。 */
    var estIn: Long = 0,
    /** 输出预估累计（按到达字符估算的输出 token）。同上，只加不减。 */
    var estOut: Long = 0,
    var lastInput: Long = 0,
    var pinned: Boolean = false,
    var favorited: Boolean = false,
    /** 已归档：不在「最近任务」列表显示，只在侧栏「归档的会话」里能翻到。 */
    var archived: Boolean = false
) {
    /** 侧栏显示：标题为空时退化为"新任务"。 */
    fun displayTitle(): String = title.ifBlank { "新任务" }

    fun toJson(): JSONObject = JSONObject()
        .put("Id", id)
        .put("Title", title)
        .put("CreatedAt", createdAt)
        .put("UpdatedAt", updatedAt)
        .put("Messages", JSONArray().apply { messages.forEach { put(it.toJson()) } })
        .put("UsageIn", usageIn)
        .put("UsageOut", usageOut)
        .put("UsageTotal", usageTotal)
        .put("EstIn", estIn)
        .put("EstOut", estOut)
        .put("LastInput", lastInput)
        .put("Pinned", pinned)
        .put("Favorited", favorited)
        .put("Archived", archived)

    companion object {
        fun fromJson(o: JSONObject): Session {
            val msgs = mutableListOf<SessionMessage>()
            val arr = o.optJSONArray("Messages")
            if (arr != null) for (i in 0 until arr.length()) msgs.add(SessionMessage.fromJson(arr.getJSONObject(i)))
            return Session(
                id = o.optString("Id").ifBlank { UUID.randomUUID().toString().replace("-", "") },
                title = o.optString("Title"),
                createdAt = o.optLong("CreatedAt", System.currentTimeMillis()),
                updatedAt = o.optLong("UpdatedAt", System.currentTimeMillis()),
                messages = msgs,
                usageIn = o.optLong("UsageIn", 0),
                usageOut = o.optLong("UsageOut", 0),
                usageTotal = o.optLong("UsageTotal", 0),
                estIn = o.optLong("EstIn", 0),
                estOut = o.optLong("EstOut", 0),
                lastInput = o.optLong("LastInput", 0),
                pinned = o.optBoolean("Pinned", false),
                favorited = o.optBoolean("Favorited", false),
                archived = o.optBoolean("Archived", false)
            )
        }
    }
}

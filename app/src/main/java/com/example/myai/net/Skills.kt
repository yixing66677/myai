package com.example.myai.net

import android.content.ComponentName
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.example.myai.data.Artifacts
import com.example.myai.data.Store
import org.json.JSONArray
import org.json.JSONObject

object Skills {
    data class Skill(val name: String, val label: String)
    val all = listOf(Skill("calculator", "计算器"), Skill("generate_image", "生成图片"), Skill("generate_video", "生成视频"), Skill("image_scramble", "图片混淆还原"), Skill("browser", "浏览器"), Skill("map", "地图"), Skill("map_pro", "地图（详细版）"), Skill("subagent", "子助手/子任务"), Skill("ask_model2", "问模型2问题"), Skill("open_app", "打开应用"), Skill("adb", "ADB命令"), Skill("ask_user", "询问用户（选项卡）"), Skill("synthesize_speech", "语音合成"), Skill("artifact", "对话产物"))

    fun isEnabled(name: String): Boolean = when (name) {
        "calculator" -> Store.config.calculatorEnabled
        "generate_image" -> Store.config.imageGenerationEnabled
        "generate_video" -> Store.config.videoGenerationEnabled
        "image_scramble" -> Store.config.imageScrambleEnabled
        "browser" -> Store.config.browserEnabled
        "map" -> Store.config.mapEnabled
        "map_pro" -> Store.config.mapProEnabled
        "subagent" -> Store.config.subagentEnabled
        "ask_model2" -> Store.config.askModel2Enabled
        "open_app" -> Store.config.openAppEnabled
        "adb" -> Store.config.adbEnabled
        "ask_user" -> Store.config.askUserEnabled
        "synthesize_speech" -> Store.config.ttsToolEnabled
        "artifact" -> Store.config.artifactEnabled
        else -> false
    }

    fun setEnabled(name: String, enabled: Boolean) {
        when (name) {
            "calculator" -> Store.config.calculatorEnabled = enabled
            "generate_image" -> Store.config.imageGenerationEnabled = enabled
            "generate_video" -> Store.config.videoGenerationEnabled = enabled
            "image_scramble" -> Store.config.imageScrambleEnabled = enabled
            "browser" -> Store.config.browserEnabled = enabled
            "map" -> Store.config.mapEnabled = enabled
            "map_pro" -> Store.config.mapProEnabled = enabled
            "subagent" -> Store.config.subagentEnabled = enabled
            "ask_model2" -> Store.config.askModel2Enabled = enabled
            "open_app" -> Store.config.openAppEnabled = enabled
            "adb" -> Store.config.adbEnabled = enabled
            "ask_user" -> Store.config.askUserEnabled = enabled
            "synthesize_speech" -> Store.config.ttsToolEnabled = enabled
            "artifact" -> Store.config.artifactEnabled = enabled
        }
    }

    private fun mediaCapability(name: String, model: com.example.myai.data.ModelConfig): Boolean = when (name) {
        "text_to_image", "generate_image" -> model.imageOutput
        "image_to_image" -> model.imageToImage
        "text_to_video", "generate_video" -> model.videoOutput
        "image_to_video" -> model.imageToVideo
        else -> false
    }

    private fun mediaGlobalEnabled(name: String): Boolean = when {
        name.contains("image") -> isEnabled("generate_image")
        name.contains("video") -> isEnabled("generate_video")
        else -> false
    }

    fun mediaModel(name: String, primary: com.example.myai.data.ModelConfig?, secondary: com.example.myai.data.ModelConfig?): com.example.myai.data.ModelConfig? {
        val cap: (com.example.myai.data.ModelConfig) -> Boolean = { mediaCapability(name, it) }
        // 显式指定优先：技能编辑页可固定用哪个模型；指定模型具备该能力才生效，否则回退自动挑。
        val key = if (name.contains("video")) Store.config.videoModelKey else Store.config.imageModelKey
        if (key.isNotEmpty()) {
            Store.models.firstOrNull { (it.displayName + "\n" + it.modelId) == key && cap(it) }?.let { return it }
        }
        return listOfNotNull(primary, secondary).firstOrNull(cap)
    }

    fun mediaTools(primary: com.example.myai.data.ModelConfig?, secondary: com.example.myai.data.ModelConfig? = null): JSONArray = JSONArray().apply {
        val toolDefs = listOf(
            Triple("text_to_image", "文生图",
                "按文字生成图片。两个参数分工：count＝这次要出几张（1~4）；prompt＝这些图长什么样。" +
                "prompt 只写画面：主体与数量、场景、光线、风格。不要在 prompt 里写“要几张/生成N张”，也不要在用户没要求时自行塞进“四种场景/不同风景/多个画面”，这些词会让画出来的每张图都变成拼图。" +
                "对照（照这个模式写参数）：" +
                "用户“生成4张风景照”→ count=4、prompt=“山谷晨雾，松林与湖泊倒影，清晨柔光”（描述一张的画面）；" +
                "用户“生成4张，每张都是四宫格风景拼图”→ count=4、prompt=“四宫格拼图，四格分别是山谷、湖泊、森林、雪山，统一色调”（用户要拼图就写拼图）；" +
                "用户“拼一张四宫格风景”→ count=1、prompt=“四宫格拼图，四格分别是山谷、湖泊、森林、雪山”；" +
                "用户“4只小猫”→ count=1、prompt=“4只小猫并排坐在毛毯上，柔和窗光，浅景深”（“只”是画面里的物体数量）。" +
                "判断张数只看“张/幅”：用户说“4张/来2张”才把 count 填 4、2。" +
                "如果用户要“每张都不一样”（不同风格、不同场景、各来一张），不要把这些塞进一个 prompt（一张 prompt 只出同一种画面，塞多个会变拼图）：改成多次调用本工具，每次 count=1、prompt 只写那一张的内容。"),
            Triple("image_to_image", "图生图",
                "在已有图片上修改，或用多张参考图合成一张（融合）。参数分工：references＝用哪几张图；prompt＝每张保留什么、改什么；count＝这组参考图出几个变体。" +
                    "【references 只填 ID】每个值都必须是完整 media_id（形如 20662855-ed71-4a87-b095-6e67316d3184.png），从之前工具结果里的 media_ids 数组原样复制。" +
                    "media_ids 的顺序就是聊天里的展示顺序：用户说“第3张”时，先按顺序取第 3 个元素，再把它的完整文件名填进去。本轮用户上传的图用 upload:1、upload:2。" +
                    "references 的取值里禁止写“图1/图2/图3”这种编号，禁止自己编造 ID；记不清就回去看最近一条工具结果里的 media_ids。" +
                    "（提示词里说“第1张图/参考图1”是可以的：那是在描述每张图负责什么画面，跟 references 的 ID 不冲突。）" +
                    "【先判断属于哪种，再调用】" +
                    "1）改一张：references 只放那一张，prompt 写“保留X，把Y换成Z”。用户说“改第2张”“把这张背景换成…”都属于这类。" +
                    "2）融合（一次请求带多张）：只有用户明确要“用两张/多张合成一张”（A 的脸＋B 的衣服、把图1的场景配上图2的人物）才用。" +
                    "references 按角色排好顺序，第 1 个就是提示词里的“参考图1/第1张图”；prompt 必须逐张说明用途，" +
                    "例如“参考图1：人物五官、发型、姿势保持不变；参考图2：只取这套衣服的款式和颜色，穿到参考图1的人身上；背景保留参考图1”；" +
                    "也可以直接写“取第1张图的五官、第2张图的裤子”，第N张严格对应 references 里的第N个。" +
                    "顺序写反＝结果写反，传之前核对 references 顺序和“参考图N/第N张图”是否一致。" +
                    "3）分别改好几张：用户说“第2张和第3张都换成白底”这种各改各的，不要一次塞多张；拆成多次调用，每次 references 只放一张，prompt 只写这一次要改的。" +
                    "【能力边界】references 传多张＝一次请求融合，要求媒体模型勾选了“支持一次多张参考图”，且接口是百炼原生这类 content 数组格式；" +
                    "没勾或用的是 OpenAI 兼容接口（只有一个 image 字段），工具会直接报错。" +
                    "报错后按第 3 条拆成多次单图调用；确实做不了融合就如实告诉用户，不要假装已经融合。" +
                    "【prompt 怎么写】只写画面：保留什么＋改什么＋色调质感，一次只改用户点名的部分；" +
                    "要指明某张图负责什么就写清楚（“第1张图取衣服、第2张图取裤子”），但不要写“生成N张”这种张数，也不要写 media_id 或文件名。" +
                    "例：改第 2 张的背景 → references=[\"<第2个 media_id 完整文件名>\"]、prompt=“保留人物姿势与五官，背景换成傍晚海边，暖色调，光线从右后方来”。"),
            Triple("text_to_video", "文生视频", "只根据文字提示生成视频，不需要参考图片。"),
            Triple("image_to_video", "图生视频", "参考已有图片生成视频；image 只填完整 media_id（从之前工具结果的 media_ids 里复制），本轮上传图用“upload:1”；不要用“图2”这种编号。")
        )
        for ((name, label, description) in toolDefs) {
            val supported = mediaModel(name, primary, secondary) != null
            if (!supported || !mediaGlobalEnabled(name)) continue
            val sheetRule = if (name == "text_to_image" || name == "image_to_image") {
                "张数看“张/幅”，物体数量（只/个/朵）写进 prompt。回复用户时张数以工具结果里的 media_ids 条数为准，实际少于要求就直说实际几张，不要按 count 汇报。"
            } else ""
            val required = JSONArray().put("prompt")
            val params = JSONObject().put("type", "object")
                .put("properties", JSONObject().apply {
                    put("prompt", JSONObject().put("type", "string").put("description", when (name) {
                        "image_to_image" -> "保留什么、改什么、改成什么样。多张融合时逐张说明用途，例如“取第1张图的五官和发型、第2张图的裤子、背景保留第1张图，暖色调”。只写画面：不写“生成N张”，也不写 media_id 或文件名。"
                        "image_to_video" -> "画面里要发生的动作、镜头、场景、时长，例如“镜头缓慢推近，她转头微笑，海风吹动头发，5秒”。"
                        else -> if (name.contains("video")) "视频描述提示词"
                        else "一张图的画面内容：主体与数量、场景、光线、风格。用户要拼图就写拼图（如“四宫格拼图，四格分别是…”）；不写“要几张”，也不要在用户没要求时自己列“多个场景/不同风景”。"
                    }))
                    if (name == "image_to_image") {
                        required.put("references")
                        put("references", JSONObject().put("type", "array")
                            .put("items", JSONObject().put("type", "string"))
                            .put("description", "必填数组：要用的参考图，每一项只能是完整 media_id（从工具结果的 media_ids 原样复制，形如 20662855-ed71-....png）或本轮上传图的 upload:N。放 1 个＝修改那一张；放多个＝按这个顺序做融合，第 1 个就对应 prompt 里的“参考图1”，需要模型勾选“支持一次多张参考图”，否则会报错。不接受“图2”这种编号。"))
                        put("count", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 4)
                            .put("description", "这组参考图出几个变体，1~4，默认 1；融合时是融合结果出几个版本。"))
                    } else if (name == "text_to_image") {
                        put("count", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 4)
                            .put("description", "要生成几张图，1~4，默认 1。用户说“4张/来4张”填 4；用户说“4只猫/4个人”属于 prompt 内容，这里填 1。"))
                    } else if (name == "image_to_video") {
                        required.put("image")
                        put("image", JSONObject().put("type", "string")
                            .put("description", "必填：参考图片的完整 media_id（从之前工具结果的 media_ids 里复制）；本轮用户上传的图用“upload:1”。不接受“图2”这种编号。没有参考图片时不要调用本工具，应调用文生视频。"))
                    }
                })
                .put("required", required).put("additionalProperties", false)
            put(JSONObject().put("type", "function").put("function", JSONObject()
                .put("name", name)
                .put("description", "[$label] $description ${sheetRule}由支持该能力的模型生成（优先模型1，否则模型2），App直接展示媒体。成功后用你自己的话简短回答（据实说明出了几张、画面是什么），不要把工具返回的说明文字原样复述给用户；不要编造媒体URL或声称看到了未提供的画面。")
                .put("parameters", params)))
        }
    }

    fun tools(): JSONArray = JSONArray().apply {
        if (isEnabled("calculator")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "calculator")
                .put("description", "数学计算器——这是唯一的计算工具。所有运算都必须写成一条 expression 字符串传入；下面列出的函数名是 expression 里的函数，不是工具，绝不能把 divisors/comb/solve_quadratic/D/Integrate/Solve/Sum/Factor 等当成工具名去调用（它们都只是 expression 里的写法；例如调用本工具 expression=\"comb(137,2)\" 或 expression=\"D(Sin(x),x)\"，而不是去调用一个叫 comb 或 D 的工具）。四则与乘方：+ - * / %（余数）^（整数幂）、括号、科学计数法，34 位有效数字精度。常量 pi/e/tau/phi；阶乘用 postfix ! 或 factorial(n)。可嵌套函数：sqrt cbrt root(n,x) abs sign exp ln log(1~2) log10 log2 logb pow sin cos tan asin acos atan sinh cosh tanh degrees radians hypot floor ceil round(x,n) min max mod gcd lcm(≥2) factorial comb(n,k)（也支持 C(n,k)）perm(n,k)（也支持 P(n,k)）mean/avg。数论与方程函数返回文本，须作为整条 expression 单独调用、不能与运算符组合：divisors(n) 约数、factors(n) 质因数、isprime(n) 判素、solve_quadratic(a,b,c) 解一元二次、sum_arithmetic_sequence(first,n,d) 等差求和、sum_geometric_sequence(first,n,r) 等比求和。示例：expression=\"137*91+2026%137\"、expression=\"sqrt(137^2+91^2)\"、expression=\"comb(137,2)\"、expression=\"divisors(2026)\"、expression=\"solve_quadratic(1,-137,91)\"、expression=\"sum_arithmetic_sequence(91,15,7)\"。当表达式超出上述数值范围（含未知变量，或要代数/微积分/方程/矩阵等），本工具会自动改用 Mathematica 风格的符号引擎求解：求导 D(f,x)、不定积分 Integrate(f,x) 与定积分 Integrate(f,{x,a,b})、极限 Limit(f,x,a)、解方程 Solve(等式==0,x) 或 Roots(等式,x)、化简 Simplify、因式分解 Factor、展开 Expand、级数与连乘 Sum(f,{k,a,b}) 和 Product(f,{k,a,b})、矩阵写成嵌套列表 {{a,b},{c,d}} 配合 Det/Inverse/MatrixForm，并支持一般幂（如 2^0.5）与精确分数（如 1/3、Sqrt(2)）。符号模式下函数名首字母大写：Sin Cos Tan Log Exp Sqrt 等，Log(b,x) 表示以 b 为底 x 的对数，方程用双等号 ==；上面的数值函数继续用小写名。补充示例：expression=\"D(Sin(x^2),x)\"、expression=\"Integrate(x^2,{x,0,1})\"、expression=\"Solve(x^2-3x+2==0,x)\"、expression=\"Factor(x^4-1)\"、expression=\"Sum(k,{k,1,100})\"、expression=\"Det({{1,2},{3,4}})\"。表达式不超过 8192 字符。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("expression", JSONObject().put("type", "string")))
                    .put("required", JSONArray().put("expression"))
                    .put("additionalProperties", false))))
        if (isEnabled("browser")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "browser")
                .put("description", "内嵌浏览器，用于获取实时/在线信息（在没有联网搜索或联网搜索不足时使用）。传 url 打开指定网页；传 query 检索时必须自己指定 engine（没有默认值，App 不替你选）：英文/技术/学术/国际站点选 bing，中文/国内站点选 baidu，微信公众号与中文垂直内容选 sogou；用户点名某个引擎时按其指定。返回 {title,url,text,links}（links=buttons 时返回 {title,url,text,actions}）：text 是页面正文，links 是页面上的真实结果链接（t=文字,h=地址，已过滤站点导航），actions 是页面上的可点元素（i=编号,tag=类型,text=可见文字,href=链接,f=0 主页面 / 1 及更大表示在同源内嵌 iframe 里，跨域框读不到）；要进入下一页就挑一条 links 的 h 作为 url 再次调用本工具；要点的目标是按钮/展开就用 browser_click 按 actions 的编号 i 去点，要往输入框里填字（站内搜索、筛选）就用 browser_fill，列表/评论只加载了一部分就用 browser_scroll 往下滚一屏再读。需要正文细节时用 url 打开具体页面，不要只看检索结果摘要。若页面需要登录或人机验证、你判断应由用户手动完成，可把 need_user 置 true：App 会弹出浏览器交回用户操作，用户点「完成并交回」后你才会收到处理后的页面内容。ua 决定本次抓取用哪种浏览器身份：省略或 auto=跟随浏览器设置里的用户 UA（没设就用系统默认）；desktop=桌面电脑 UA；mobile=手机 UA。只有移动版正文残缺、被裁剪，或页面明显要求桌面站点时才选 desktop，普通搜索和普通文章页保持默认。links 参数同样由你自选：确定不再翻页就传 off（省掉链接，只留正文）；嫌搜索引擎跳转壳地址太长、想要能直接打开的真实短地址就传 resolve（多花几秒）；其余情况用默认 keep；要自己看页面上有哪些按钮/输入框、并且打算用 browser_click 去点，就传 buttons（此时返回 actions 而不是 links）。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("query", JSONObject().put("type", "string").put("description", "检索关键词（无 url 时使用）"))
                        .put("url", JSONObject().put("type", "string").put("description", "要打开的完整网页地址（优先于 query）"))
                        .put("engine", JSONObject().put("type", "string").put("enum", JSONArray().put("bing").put("baidu").put("sogou"))
                            .put("description", "搜索引擎；用 query 检索时必填，App 不替你默认：英文/技术/学术/国际站点选 bing，中文/国内站点选 baidu，微信公众号与中文垂直内容选 sogou；用户点名则用用户指定的。传 url 打开页面时本项不参与"))
                        .put("ua", JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("auto").put("desktop").put("mobile"))
                            .put("description", "本次浏览器 UA：auto 或省略=跟随用户在浏览器设置里保存的 UA，未保存则用系统默认；desktop=Windows 桌面浏览器 UA；mobile=手机浏览器身份。不要把 UA 写进 query 或 url；默认不要强行改桌面 UA。"))
                        .put("need_user", JSONObject().put("type", "boolean")
                            .put("description", "true 表示该页需要登录/人机验证，弹出浏览器交回用户手动完成后再把页面内容返回；默认 false"))
                        .put("links", JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("keep").put("off").put("resolve").put("buttons"))
                            .put("description", "本次要不要结果链接、要什么形态，由你按需要选：keep=原样返回（默认，最快，但搜索引擎跳转壳的地址很长）；off=不返回 links，只返回正文（你已不打算再翻页、或只想做一次总结时用，最省）；resolve=把跳转壳逐条点开换成真实短地址（最多解析几条由 App 高级设置决定，可能多花几秒；需要继续点进二级页时用；换不开的那条仍按原样返回）；buttons=不返回 links，改为返回页面上的可点元素清单 actions（见 browser_click），用于需要点按钮/展开/翻页而不是直接换地址的场景")))
                    .put("additionalProperties", false))))
        if (isEnabled("browser")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "browser_click")
                .put("description", "点一下内嵌浏览器当前页面上某个元素，点完把新页面内容返回给你。只能接在 browser（links=buttons）之后用：那次返回的 actions 就是当前页面的可点元素清单（i=编号，tag=类型，text=可见文字，href=链接地址），你从中挑一个，把它的编号当 index 传进来。App 会把元素滚到屏幕中间再真实触发点击，然后等页面稳定，返回新的 {title,url,text,actions}，你再按新的编号继续，如此循环直到拿到要的内容。index=-1 表示返回浏览器上一页。规则：编号必须来自最近一次返回的 actions，不要猜测或编造；页面一变编号就重排，旧编号作废，要用最新一份；只是要跳转到某条链接时，直接用 browser 打开它的 href 更省；遇到要登录、验证码、付款、提交、删除、发送这类不可逆操作不要自己点，改用 need_user 交回用户。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("index", JSONObject().put("type", "string")
                            .put("description", "要点击的元素编号，必须原样照抄最近一次返回的 actions 里的 i（形如 k3f9.12，带页面前缀，不要自己改写成数字）；传 -1 表示返回上一页")))
                    .put("required", JSONArray().put("index"))
                    .put("additionalProperties", false))))
        if (isEnabled("browser")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "browser_fill")
                .put("description", "往内嵌浏览器当前页面的输入框里填字（站内搜索框、筛选条件、表单字段）。同样要接在 browser（links=buttons）之后：编号取最近一次返回的 actions 里 tag 为 input:… 或 textarea 的那一条。填完不会自动提交，App 会把同一页面的最新 actions 和正文返回给你；要提交就用 browser_click 点搜索/提交按钮。text 要写你真正想输入的内容，不要带引号或说明文字；编号必须来自最新一份 actions。站内搜索优先用这个（先填框再点搜索），比把关键词拼进 URL 更可靠。密码、支付、身份证等敏感信息不要自己填，改用 need_user 交回用户。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("index", JSONObject().put("type", "string")
                            .put("description", "输入框编号，必须原样照抄最近一次返回的 actions 里的 i（形如 k3f9.12），且该条 tag 应为 input:… 或 textarea"))
                        .put("text", JSONObject().put("type", "string")
                            .put("description", "要写入的原文内容")))
                    .put("required", JSONArray().put("index").put("text"))
                    .put("additionalProperties", false))))
        if (isEnabled("browser")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "browser_scroll")
                .put("description", "把内嵌浏览器当前页面滚一屏再重新读一遍，专门用来加载「滚了才有」的内容：列表只露出几条、评论只加载了一部分、瀑布流还没加载完。direction 由你选：down=向下滚一屏（默认，加载更多）、up=向上滚一屏、top=回到顶部、bottom=直接到底。返回和 browser 一样的新页面（正文 + actions），另外多一个 scroll 字段：y=当前滚动位置，max=最大可滚距离，at_end=是否已经到底，container=滚的是整页(window)还是页面里的滚动容器(inner)。at_end 为 true 就说明没更多了，别再往下滚，改用点「下一页」或换链接。只滚模型这边的无界面页面，不动用户手机屏幕；内容本来就完整时不要乱滚。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("direction", JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("down").put("up").put("top").put("bottom"))
                            .put("description", "滚动方向；省略默认 down")))
                    .put("additionalProperties", false))))
        // ---- 地图技能（腾讯位置服务 WebService + 调起地图 App），工具定义在 MapSkill 里 ----
        if (isEnabled("map")) MapSkill.toolDefs().forEach { put(it) }
        if (isEnabled("map_pro")) MapSkill.proToolDefs().forEach { put(it) }
        // ---- 对话产物：txt / html 文件，支持按行增删改，改动会在聊天里独立成行并可在产物面板里重看 ----
        if (isEnabled("artifact")) {
        put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "artifact_save")
                .put("description", "把一份文本文件保存成「对话产物」：txt、html、js、ts、json、css、md、py、java、sh、csv、yaml 这些都能存；之后可以反复按行修改、在主页「对话产物」里查看。只在用户要“写成文件/保存下来/做个页面”或你要交付一份完整文件时用；改已有产物不要用它，用 artifact_edit。⚠️ 用户附加的文本文件已经自动变成产物、并且在消息里给了 id：改它就 artifact_read + artifact_edit，用 artifact_save 同名会把那份产物整份替换掉（不会新建副本，也不保留写回原文件之外的好处）。content 必须是完整正文，不要写省略号或“其余同上”。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("name", JSONObject().put("type", "string").put("description", "文件名，例如 旅行清单.txt、index.html、app.js、data.json；写不清扩展名时按 lang 补"))
                        .put("lang", JSONObject().put("type", "string")
                            .put("description", "文件类型/扩展名，如 txt、html、js、ts、json、css、md、py、java、sh、csv、yaml；省略时按内容判断（含 <html>/<body> 视为 html，其余按 txt）"))
                        .put("content", JSONObject().put("type", "string").put("description", "完整正文")))
                    .put("required", JSONArray().put("name").put("content"))
                    .put("additionalProperties", false))))
        put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "artifact_list")
                .put("description", "列出当前所有对话产物（id、文件名、类型、行数、更新时间）。要改某个文件但不知道 id 时先调这个。")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())
                    .put("additionalProperties", false))))
        put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "artifact_read")
                .put("description", "按行号读一个对话产物的一段正文，返回 text 里每行前面带行号（形如 12| 内容），并告诉你总行数。大文件不要整篇读：先用 artifact_find 搜到行号，再用 around 读那一行附近百来行。改之前必须读，拿到真实行号再动手；行号是给 artifact_edit 用的。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("id", JSONObject().put("type", "string").put("description", "产物 id（artifact_list 里的 id）"))
                        .put("from", JSONObject().put("type", "integer").put("description", "起始行，1 起，默认 1"))
                        .put("around", JSONObject().put("type", "integer").put("description", "以第几行为中心读一段（与 from 二选一，优先 around）：适合定位到某行后看上下文"))
                        .put("up", JSONObject().put("type", "integer").put("description", "around 时往上多读几行，默认 100，最多 2000"))
                        .put("down", JSONObject().put("type", "integer").put("description", "around 时往下多读几行，默认 100，最多 2000；单次合计最多 2000 行"))
                        .put("lines", JSONObject().put("type", "integer").put("description", "不写 up/down 时的总行数（默认 200，最多 2000）"))
                        .put("regex", JSONObject().put("type", "boolean").put("description", "给 artifact_find 用：query 是否按正则匹配，默认 false（普通包含匹配，不区分大小写）"))
                        .put("query", JSONObject().put("type", "string").put("description", "给 artifact_find 用：要搜的字符串"))
                        .put("max", JSONObject().put("type", "integer").put("description", "给 artifact_find 用：最多返回多少条命中，默认 50，最多 200")))
                    .put("required", JSONArray().put("id"))
                    .put("additionalProperties", false))))
        put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "artifact_find")
                .put("description", "在产物里按字符串（或正则）搜索，返回命中的行号和那一行内容。十万行的文件不用整篇读：先 find 定位行号，再 artifact_read（around=行号）读附近几十行，最后 artifact_edit 改那几行。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("id", JSONObject().put("type", "string").put("description", "产物 id"))
                        .put("query", JSONObject().put("type", "string").put("description", "要搜的内容，如 fun onCreate、TODO、某个变量名"))
                        .put("regex", JSONObject().put("type", "boolean").put("description", "query 是否按正则匹配，默认 false"))
                        .put("max", JSONObject().put("type", "integer").put("description", "最多返回多少条命中，默认 50，最多 200")))
                    .put("required", JSONArray().put("id").put("query"))
                    .put("additionalProperties", false))))
        put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "artifact_edit")
                .put("description", "按行修改一个对话产物：删几行、在某行前插入几行、把几行换成几行。必须用这个改文件，不要把整篇重写一遍换成 artifact_save——按行改只花几十个 token，整篇重写又贵又容易改坏别处。文件很大时先用 artifact_find 搜关键词拿到行号，不要整篇读。ops 按顺序执行，每条的 line 都按「前面几条已经改完」的文档算（和刚 artifact_read 读到的行号一致，只要按从上到下的顺序写就行）。\n" +
                    "改几行都行，不是只能一行：\n" +
                    "- 把第 5 行改成 4 行 → {op:\"rep\", line:5, count:1, lines:[\"新第1行\",\"新第2行\",\"新第3行\",\"新第4行\"]}\n" +
                    "- 删掉第 7~9 行、在原处换成 2 行 → {op:\"rep\", line:7, count:3, lines:[\"新A\",\"新B\"]}（一个 rep 就够，不要拆成 del+ins）\n" +
                    "- 不删任何行，只在第 12 行前面插入 3 行 → {op:\"ins\", line:12, lines:[\"甲\",\"乙\",\"丙\"]}（插到文件末尾用 line=总行数+1）\n" +
                    "- 纯删 5 行 → {op:\"del\", line:20, count:5}\n" +
                    "- 全文同一段文字成批换掉（改配色、时长、路径前缀）→ {op:\"sub\", find:\"dur=\\\"16s\\\"\", to:\"dur=\\\"20s\\\"\", expect:6}：字面匹配、不跨行、换掉命中行里的所有出现；expect 是应该命中几处，对不上整次拒绝；不知道几处就别传 expect，命中超过确认阈值（默认 50 处，高级设置可调）会先拒绝并告诉你真实数量，再填上 expect 重试\n" +
                    "多行内容优先用 lines 数组（每项一行，最稳，不会因为 \\n 转义出问题）；也可以用 text 并在里面写真实换行。一次可以传多个 op，但行号要按从上到下的顺序算。用户说「删除第6行」「在第7行加一段」「把第5行改成三行」时，先确认行号，再翻成对应的 del/ins/rep。改完结果里有 +N/-M 和改动片段，按它向用户汇报改了什么，不要凭想象描述。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("id", JSONObject().put("type", "string").put("description", "产物 id"))
                        .put("ops", JSONObject().put("type", "array")
                            .put("description", "行操作列表，按从上到下执行")
                            .put("items", JSONObject()
                                .put("type", "object")
                                .put("properties", JSONObject()
                                    .put("op", JSONObject().put("type", "string")
                                        .put("enum", JSONArray().put("del").put("ins").put("rep").put("sub"))
                                        .put("description", "del=删除；ins=在该行前插入；rep=把从该行起的 count 行替换成 multiline 内容（删 3 行写 2 行也是 rep）；sub=按字面文本全文件批量替换（不需要 line）"))
                                    .put("find", JSONObject().put("type", "string")
                                        .put("description", "给 sub 用：要替换的原文片段，必须是文件里原样的字符（区分大小写，不能跨行）"))
                                    .put("to", JSONObject().put("type", "string")
                                        .put("description", "给 sub 用：换成什么，可以是空字符串（等于把这段字符删掉）"))
                                    .put("expect", JSONObject().put("type", "integer")
                                        .put("description", "给 sub 用：你预计它会命中几处，用于自检；实际命中数不符就整次拒绝，不传则不校验"))
                                    .put("line", JSONObject().put("type", "integer")
                                        .put("description", "行号，1 起；ins 的 line=n 表示插到第 n 行前面（n=总行数+1 时插到末尾）"))
                                    .put("count", JSONObject().put("type", "integer")
                                        .put("description", "del/rep 要处理几行，省略为 1；换行数不同只改这个数"))
                                    .put("lines", JSONObject().put("type", "array")
                                        .put("description", "ins/rep 要写入的每一行（数组每项一行，行数不限）。多行内容优先用它，最稳")
                                        .put("items", JSONObject().put("type", "string")))
                                    .put("text", JSONObject().put("type", "string")
                                        .put("description", "ins/rep 要写入的内容，可含真实换行（不想用 lines 数组时用）"))
                                )
                                .put("required", JSONArray().put("op"))
                                .put("additionalProperties", false))))
                    .put("required", JSONArray().put("id").put("ops"))
                    .put("additionalProperties", false))))
        }
        if (isEnabled("open_app")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "open_app")
                .put("description", "在手机上打开一个已安装的应用。传 app：应用中文名（如“微信”“抖音”）或包名（如 com.tencent.mm）。App 按名称匹配已装应用并启动其主界面；匹配不到返回候选。仅在用户明确要求打开某个应用时使用，不要用浏览器代替，也不要用它打开网页链接。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("app", JSONObject().put("type", "string").put("description", "应用名称或包名")))
                    .put("required", JSONArray().put("app"))
                    .put("additionalProperties", false))))
        if (isEnabled("adb")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "adb_shell")
                .put("description", "通过内置 ADB（无线调试）在本机执行一条 shell 命令。可做普通文件查看/复制和系统状态查询，例如 ls /data/local/tmp、pwd、cat /sdcard/Download/a.txt、cp 源文件 目标目录、getprop ro.product.model、dumpsys、pm list packages、settings get、am start、input tap/swipe、screencap。仅当用户已在本机完成 ADB 配对与连接时可用，否则返回未连接。command 必须只传 shell 命令本体，不要加 adb shell 或 shell 前缀；正确是 ls /data/local/tmp，错误是 adb shell ls /data/local/tmp；也不要用 ;、&&、| 等方式拼接命令绕过安全限制。rm/rmdir、重启/关机、settings put/delete、pm uninstall/disable/clear/revoke、am force-stop/kill、mount/remount、setprop、content delete、dd、format、chmod/chown/chgrp 等高风险或破坏性命令会被安全策略拦截。打开网页请仍用 browser，不要为此工具。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("command", JSONObject().put("type", "string").put("description", "要执行的一条 shell 命令本体，例如 ls /data/local/tmp、getprop ro.product.model、input tap 540 1200；不要写成 adb shell ls /data/local/tmp 或 shell ls /data/local/tmp")))
                    .put("required", JSONArray().put("command"))
                    .put("additionalProperties", false))))
        if (isEnabled("image_scramble")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "image_scramble")
                .put("description", buildString {
                    appendLine("图片混淆/还原：在本机做像素打乱和还原，不联网处理图片。只有用户明确要求切块打乱、混淆、复原图片时才调用；普通看图、找图、生成图片不要用。")
                    appendLine("动作映射：说「切割、打乱、混淆、打乱顺序」用 action=\"cut\"；说「还原、恢复、复原」用 action=\"restore\"。")
                    appendLine("所有参数必须写进工具调用的 arguments JSON，不要写到普通正文，也不要生成 parameter 标签或函数标签。")
                    appendLine("参数：")
                    appendLine("• action：必填，只能是 cut 或 restore。")
                    appendLine("• block：分块边长整数，范围 1~64，默认 8。用户说 8×8 或 8*8 传 8，5×5 传 5，1×1 传 1，也支持 2、3、4、6、10、16、32 等任意正整数。")
                    appendLine("• seed：种子号，范围 0~999999999。用户指定就原样传入；没给可以省略，App 会随机生成并把种子写进结果，你必须转告用户。")
                    appendLine("• edge：keep=保留边缘（默认），输出尺寸和原图一致，还原后可能有少量透明小点；crop=裁掉不整的边缘，还原逐像素一致，但右侧、底部最多少 block-1 像素。用户说保留边缘、不裁边、和原图一样大用 keep；说去掉边缘、裁边、裁掉多余边缘用 crop。")
                    appendLine("• image：可选字符串，一次调用只能处理一张图，所以只能填一个编号或一个 media_id；禁止填 1,2,3 这种列表，也不能在一次调用里混填多张。不传或省略：默认本轮第一张图；本轮有多张图时，按用户发送顺序从 1 编号，第一张传 image=\"1\"，第二张传 image=\"2\"，依次类推；也可以传之前工具结果返回的 media_id。多张图片的处理流程见下面的「多张图处理流程」。编号超出范围或找不到文件时不要猜，先告诉用户。")
                    appendLine("• media_id：工具结果 JSON 里 media_id 字段后面的那个字符串，就是下次引用这张图要用的文件名；必须原样传给 image，不要改成中文标题、序号或自己编的名字。")
                    appendLine("示例 1（切割，默认第一张）：用户说「把这张图按 8×8 打乱，保留边缘，种子 666」，调用 image_scramble，arguments 写 {\"action\":\"cut\",\"block\":8,\"seed\":666,\"edge\":\"keep\"}。")
                    appendLine("示例 2（还原）：用户说「用同样的 8×8、种子 666、保留边缘还原这张图」，调用 image_scramble，arguments 写 {\"action\":\"restore\",\"block\":8,\"seed\":666,\"edge\":\"keep\"}。")
                    appendLine("示例 3（多张图指定第二张）：本轮用户发了两张图并说「用第二张按 8×8 打乱，种子 321，保留边缘」，调用 image_scramble，arguments 写 {\"action\":\"cut\",\"block\":8,\"seed\":321,\"edge\":\"keep\",\"image\":\"2\"}。")
                    appendLine("示例 4（四张图采用用户给出的共同参数）：用户明确说「4 张都按 8×8、种子 666、保留边缘打乱」。应发起 4 次 image_scramble：调用 1 的 arguments={\"action\":\"cut\",\"block\":8,\"seed\":666,\"edge\":\"keep\",\"image\":\"1\"}；本例因为用户已说明 4 张使用同一组参数，调用 2、3、4 才只把 image 改成 \"2\"、\"3\"、\"4\"，block、seed、edge 沿用这组共同参数。不要写成一次调用的 image=\"1,2,3,4\"。")
                    appendLine("示例 5（每张参数或动作不同）：如果用户分别说「第 1 张 8×8、种子 111、保留边缘；第 2 张 5×5、种子 222、裁边；第 3 张 16×16、种子 333、保留边缘；第 4 张按它自己的原始参数还原」，那么 4 次调用的 image 分别是 \"1\"、\"2\"、\"3\"、\"4\"，但 action、block、seed、edge 必须按每张图自己的要求填写；还原第 4 张时，只能使用第 4 张对应切割结果的 block、seed、edge，不能套用第 1、2、3 张的参数。")
                    appendLine("多张图处理流程：")
                    appendLine("1. 先数本轮用户发了几张图。用户说「全部、每张、这几张、4 张都、一起混淆、一起还原」时，就按这个数量处理。")
                    appendLine("2. 每张图对应一次独立的 image_scramble 调用；第 1 张传 image=\"1\"，第 2 张传 image=\"2\"，第 3 张传 image=\"3\"，第 4 张传 image=\"4\"，以此类推。")
                    appendLine("3. App 支持两种做法，选你当前模型能稳定做到的那种即可：方式 A，在同一批 tool_calls 里并列给出 4 个 image_scramble 调用；方式 B，先给出 image=\"1\" 的调用，App 执行并把工具结果返回后，你再继续给出 image=\"2\" 的调用，然后是 image=\"3\"、image=\"4\"。两种方式最终都会把多张结果显示在同一个 AI 气泡里。")
                    appendLine("4. 如果采用方式 B，第一次工具结果返回后不要直接结束回答；只要还有图没处理，就继续发起下一次 image_scramble。不需要让用户重新发图，也不需要等待用户再次确认。")
                    appendLine("5. 不要把多张图合并成一个工具调用；不要在 arguments 里写 image=\"1,2,3,4\"；不要把多个文件名堆进 image 字段；一次调用的 arguments 只能描述一张图。")
                    appendLine("6. 多张还原时，源图是本轮新发的打乱图就用编号；源图是之前 cut 工具产生的结果，就把对应那次结果 JSON 里的 media_id 原样传给 image。")
                    appendLine("7. 参数按图片归属：用户明确给出的全局共同参数可以复用到每次调用；用户按图片分别指定的 action、block、seed、edge，只能用在对应那次调用；还原某张图时，必须使用那张图对应切割结果的 block、seed、edge，不同图片之间不要串用参数。")
                    appendLine("还原硬性要求：restore 的 block、seed、edge 必须和 cut 时完全相同；缺任何一项且用户没说清楚，先问用户，不要猜。")
                    appendLine("结果由 App 直接显示成图片气泡：你只需要说明结果和格数、种子、边缘模式，不要编造图片 URL，不要声称自己看到了画面。输出固定 PNG；提醒用户不要把打乱图转成 JPG，也不要经聊天软件二次压缩后再还原。")
                }.toString())
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("action", JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("cut").put("restore"))
                            .put("description", "cut=切割/打乱/混淆；restore=还原"))
                        .put("block", JSONObject().put("type", "integer")
                            .put("description", "分块边长（像素），1~64，默认 8。用户说 8×8 就传 8，5×5 传 5，1×1 传 1；也支持 2、3、4、6、10、16 等任意值"))
                        .put("seed", JSONObject().put("type", "integer")
                            .put("description", "种子号，0~999999999。用户给了就原样传入；没给可以不传，App 会随机生成并在结果里返回给你，你必须把生成出来的种子告诉用户"))
                        .put("edge", JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("keep").put("crop"))
                            .put("description", "宽高不是 block 整数倍时边缘怎么处理，默认 keep。" +
                                "keep=保留边缘：边缘不足一格的部分块也参与打乱，输出尺寸与原图完全一致，代价是还原后边缘/图里可能出现少量透明小点（和网页版 HTML 的行为一样）；" +
                                "crop=去掉边缘：只按整数倍切，输出会少掉右侧/底部最多 block-1 像素，但还原逐像素完全一致。" +
                                "还原时必须和切割时用同一个值，否则块数不同、还原出来是乱码"))
                        .put("image", JSONObject().put("type", "string")
                            .put("description", "可选字符串，一次只能填一张图：单个编号或单个 media_id，禁止填 1,2,3 这种逗号列表。省略或不传：默认本轮第一张；多张图按发送顺序从 1 编号，第二张传 \"2\"，第一张传 \"1\"（和省略等价）；引用上一张结果时，把工具结果 JSON 的 media_id 字段值原样传入。编号超出范围或找不到文件时不要猜")))
                    .put("required", JSONArray().put("action"))
                    .put("additionalProperties", false))))
        if (isEnabled("ask_user")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "ask_user")
                .put("description", buildString {
                    appendLine("向用户弹选项卡收集信息。卡片嵌在输入框上方、不会盖住聊天记录，用户可以一边翻前面的上下文一边回答；支持单选、多选和自己填写。用户选完，你会在工具结果里拿到答案，然后继续把这一轮回答完；对话不会中断，用户也不需要重新发消息。")
                    appendLine("必须使用的场景：① 缺关键信息，猜错会导致返工（例如目标设备、文件、范围、数量不明确）；② 有多个都合理的方案，需要用户拍板（例如风格 A/B/C、保留还是覆盖）；③ 即将执行不可逆或高风险操作（删除、覆盖文件、发送消息、付款、安装/卸载）；④ 需要用户做实体操作（交回浏览器、插上设备、开权限）。")
                    appendLine("禁止使用的场景：能自己合理默认的小事（措辞、格式、排序细节）；用户已经在上下文里说过的信息；单纯为了确认而确认；同一轮里反复追问同一件事。")
                    appendLine("怎么问：一次调用把 1~4 个问题全部问完，不要一问一答刷屏；每题只围绕一个决策维度，不是说每题只能选一个：多选题可以在同一维度下选多个并列选项，但不要把格式、范围、风格、覆盖方式等不同维度塞进同一题的选项里。题干一句话说清要用户决定什么，detail 写清取舍、代价或影响；选项个数按问题决定，2 个能说清就 2 个，不要硬凑，一般 2~8 个；单选选项必须互斥，多选选项必须可共存，不能互相包含；label 尽量短（不超过 16 字），完整解释放 description（用户长按选项行会在气泡里看到）。最推荐的选项放第一个，并在 label 末尾标「（推荐）」。只有多项独立可选时 multi=true，其余单选；纯开放问题不传 options，并把 allow_custom=true。required=false 只用于跳过也能继续的题；关键不可逆操作保持 required=true。id 用不重复的英文短标识，例如 format、range。")
                    appendLine("参数示例：questions=[{id:\"format\", question:\"输出成什么格式？\", multi:false, required:false, allow_custom:false, options:[{label:\"Markdown（推荐）\", description:\"适合后续复制和排版\"}, {label:\"纯文本\"}, {label:\"表格\"}]}]")
                    appendLine("结果：ok=true 时 answers 里每项含 id、question、selected（选中的 label 数组，可能为空）、custom（用户自己填的文字，可能为空）；status=skipped、timeout、no_ui 时不要重试 ask_user，自己挑一个最合理的默认值继续做，并在回复里明确说明你假设了什么。")
                }.toString())
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("questions", JSONObject().put("type", "array")
                            .put("description", "要问的问题，1~4 个")
                            .put("items", JSONObject()
                                .put("type", "object")
                                .put("properties", JSONObject()
                                    .put("id", JSONObject().put("type", "string")
                                        .put("description", "可选，问题的短标识（如 format、range），结果里原样带回；不填 App 自动编号 q1、q2"))
                                    .put("question", JSONObject().put("type", "string")
                                        .put("description", "题干，一句话说清要用户决定什么；JSON 字段名必须是 question"))
                                    .put("detail", JSONObject().put("type", "string")
                                        .put("description", "可选，标题下的一行补充说明（为什么问、影响什么）"))
                                    .put("multi", JSONObject().put("type", "boolean")
                                        .put("description", "true=多选（复选框）；false 或不填=单选（单选按钮）"))
                                    .put("allow_custom", JSONObject().put("type", "boolean")
                                        .put("description", "是否允许用户自己填写选项外的答案；纯开放问题应为 true，默认 true"))
                                    .put("required", JSONObject().put("type", "boolean")
                                        .put("description", "是否必答；false 表示跳过也能继续，默认 true；用户没选也没填时，App 会提醒并跳到该题"))
                                    .put("options", JSONObject().put("type", "array")
                                        .put("description", "候选选项，数量按问题决定，不要硬凑；纯开放问题不传")
                                        .put("items", JSONObject()
                                            .put("type", "object")
                                            .put("properties", JSONObject()
                                                .put("label", JSONObject().put("type", "string")
                                                    .put("description", "选项文字尽量短（不超过 16 字），完整解释放 description；用户长按选项行看气泡"))
                                                .put("description", JSONObject().put("type", "string")
                                                    .put("description", "可选，这个选项的一句说明")))
                                            .put("required", JSONArray().put("label"))
                                            .put("additionalProperties", false))))
                                .put("required", JSONArray().put("question"))
                                .put("additionalProperties", false))))
                    .put("required", JSONArray().put("questions"))
                    .put("additionalProperties", false))))
        if (isEnabled("ask_model2")) put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "ask_model2")
                .put("description", "向独立的模型2提问并取回正文回答（模型2思考通道 reasoning 的内容会被丢弃，不会返回给你；正文 content 原样返回）。模型2看不到当前对话历史，没有工具，不能联网/看图/生成图片视频；必须把完整问题和必要背景写进 question。适合让模型2独立解题、复核你的答案、提供第二意见或起草文本；拿到 result 后自行整合回答用户，不要每件小事都调用。返回 JSON：{status, model, result}。")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("question", JSONObject().put("type", "string")
                            .put("description", "要问模型2的完整问题，含必要背景、材料或约束；模型2看不到本对话，不能只写“按上面说的做”“看看这个”")))
                    .put("required", JSONArray().put("question"))
                    .put("additionalProperties", false))))
    }

    /** subagent 工具 schema：仅当技能开启时由 ChatApi 追加；App 在工具循环里执行嵌套子对话。 */
    fun subagentTool(allowModelChoice: Boolean = false, maxTasks: Int = 6): JSONObject {
        val taskProps = JSONObject()
            .put("instruction", JSONObject().put("type", "string")
                .put("description", "交给子助手的完整任务描述，含必要背景"))
            .put("context", JSONObject().put("type", "string")
                .put("description", "可选，补充给子助手的背景资料"))
        if (allowModelChoice) taskProps.put("model", JSONObject().put("type", "string")
            .put("description", "可选，指定该子助手使用的模型名称；留空则沿用主助手模型"))
        return JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "subagent")
            .put("description", "把可拆分的独立子任务派发给子助手独立完成。子助手看不到本对话历史，必须在 instruction 里写清完整背景与目标；它拥有同样的工具（浏览器/计算/联网等）自主完成任务并返回结果。用于：能拆成多个互不依赖的小任务、或需要干净上下文的多步工作。一次最多 $maxTasks 个子任务。")
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", JSONObject()
                    .put("tasks", JSONObject().put("type", "array").put("description", "子任务列表（1~$maxTasks 个）")
                        .put("items", JSONObject().put("type", "object")
                            .put("properties", taskProps)
                            .put("required", JSONArray().put("instruction")).put("additionalProperties", false))))
                .put("required", JSONArray().put("tasks")).put("additionalProperties", false)))
    }

    /** 对话产物的四个工具没有独立开关（不是可选的联网/外设能力），聊天里统一显示成「对话产物」；地图的 5 个工具统一显示成「地图」。 */
    fun labelFor(name: String): String? = when {
        name.startsWith("artifact_") -> "对话产物"
        name.startsWith("map_pro_") -> "地图（详细版）"
        name.startsWith("map_") -> "地图"
        else -> null
    }

    fun execute(name: String, arguments: String): String {
        // map_pro_* 归在「地图（详细版）」技能下；必须先于 map_ 判断（前缀包含关系）。
        if (name.startsWith("map_pro_")) {
            if (!isEnabled("map_pro")) return JSONObject().put("error", "技能 地图（详细版） 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
            return MapSkill.executePro(name, arguments)
        }
        // map_search / map_geocode / map_regeocode / map_route / map_navigate 归在「地图」技能下（不单独占可开关条目）。
        if (name.startsWith("map_")) {
            if (!isEnabled("map")) return JSONObject().put("error", "技能 地图 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
            return MapSkill.execute(name, arguments)
        }
        if (name.startsWith("artifact_")) {
            if (!isEnabled("artifact")) return JSONObject().put("error", "技能 对话产物 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
            return when (name) {
                "artifact_save" -> executeArtifactSave(arguments)
                "artifact_list" -> executeArtifactList()
                "artifact_read" -> executeArtifactRead(arguments)
                "artifact_find" -> executeArtifactFind(arguments)
                "artifact_edit" -> executeArtifactEdit(arguments)
                else -> JSONObject().put("error", "未知工具 $name").toString()
            }
        }
        if (name == "adb_shell") {
            if (!isEnabled("adb")) return JSONObject().put("error", "技能 ADB命令 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
            return com.example.myai.adb.AdbManager.execute(arguments)
        }
        // browser_click / browser_fill / browser_scroll 归在「浏览器」这个技能下（不单独占可开关条目）。
        if (name == "browser_click" || name == "browser_fill" || name == "browser_scroll") {
            if (!isEnabled("browser")) return JSONObject().put("error", "技能 浏览器 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
            return when (name) {
                "browser_click" -> executeBrowserClick(arguments)
                "browser_fill" -> executeBrowserFill(arguments)
                else -> executeBrowserScroll(arguments)
            }
        }
        val skill = all.firstOrNull { it.name == name }
            ?: return JSONObject().put("error", "未知技能 $name，无法调用。").toString()
        if (!isEnabled(name)) return JSONObject().put("error",
            "技能 ${skill.label} 当前已禁用，无法调用，请不要尝试使用该工具。").toString()
        if (name == "browser") return executeBrowser(arguments)
        if (name == "open_app") return executeOpenApp(arguments)
        if (name == "ask_user") return executeAskUser(arguments)
        if (name == "ask_model2") return JSONObject().put("error", "问模型2问题需要在聊天主流程中调用").toString()
        if (name != "calculator") return JSONObject().put("error", "当前调用没有可用的模型2媒体执行环境").toString()
        return try {
            require(arguments.length <= 10000) { "参数过长" }
            val args = JSONObject(arguments)
            require(args.length() == 1 && args.opt("expression") is String) { "需要字符串参数 expression" }
            JSONObject().put("result", MathEngine.evaluate(args.getString("expression"))).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "计算参数无效").toString()
        }
    }

    // ---- 对话产物：保存 / 列表 / 读行 / 按行改 ----

    private fun executeArtifactSave(arguments: String): String {
        return try {
            val args = JSONObject(arguments)
            val name = args.optString("name").trim()
            val content = args.optString("content")
            require(name.isNotEmpty()) { "需要字符串参数 name" }
            require(content.isNotEmpty()) { "content 不能为空" }
            // 同名产物已存在（比如用户刚附加的那份）→ 直接整份替换它，而不是新建「xxx (2)」。
            // 这样写回原文件、改动记录、回退都还挂在同一份上；diff 会显示旧行全红、新行全绿。
            val same = Artifacts.findByName(Artifacts.currentConv, name)
            if (same != null) {
                val r = Artifacts.replace(same.id, content)
                if (r.error != null) return JSONObject().put("error", r.error).toString()
                val a = r.art!!
                val e = r.edit
                return JSONObject().put("ok", true).put("id", a.id).put("name", a.name).put("lang", a.lang)
                    .put("lines", a.lines).put("replaced", true).put("edit", e?.id ?: "")
                    .put("add", e?.add ?: 0).put("del", e?.del ?: 0)
                    .put("message", "已把同名产物「${a.name}」（id=${a.id}）整份替换成新内容：+${e?.add ?: 0} −${e?.del ?: 0}，现在 ${a.lines} 行。没有新建副本，改动已记在聊天里。下次只改几行请优先 artifact_edit。")
                    .toString()
            }
            val r = Artifacts.create(name, args.optString("lang"), content, Artifacts.currentConv, "tool")
            if (r.error != null) {
                JSONObject().put("error", r.error).toString()
            } else {
                val a = r.art!!
                JSONObject().put("ok", true).put("id", a.id).put("name", a.name).put("lang", a.lang)
                    .put("lines", a.lines)
                    .put("message", "已保存为对话产物「${a.name}」（id=${a.id}，${a.lines} 行）。之后要改它请用 artifact_edit 按行改，不要整篇重写。")
                    .toString()
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "保存失败").toString()
        }
    }

    private fun executeArtifactList(): String = try {
        val conv = Artifacts.currentConv
        val list = if (conv.isBlank()) Artifacts.all() else Artifacts.all(conv)
        JSONObject().put("count", list.size).put("items", JSONArray().apply {
            list.forEach { a ->
                put(JSONObject().put("id", a.id).put("name", a.name).put("lang", a.lang)
                    .put("lines", a.lines).put("updated", a.updated))
            }
        }).put("note", if (list.isEmpty()) "这个对话还没有产物：用户要文件时用 artifact_save 建一个。" else "改文件：小文件 artifact_read 拿行号；大文件（几千行以上）先 artifact_find 搜关键词定位行号，再 artifact_read（around=行号）读附近，最后 artifact_edit 按行改。用户附加的文本文件也自动收在这里（来自附件的副本）。").toString()
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "读取产物列表失败").toString()
    }

    /** 产物按会话隔离：跨对话的 id 一律拒绝，避免在 A 聊天里把 B 聊天的文件改了。 */
    private fun artifactOutOfScope(a: Artifacts.Artifact): Boolean {
        val cur = Artifacts.currentConv
        return cur.isNotBlank() && a.conv.isNotBlank() && a.conv != cur
    }

    /** artifact_read / artifact_find 单次给模型的上限，高级设置里可调（默认 2000 行 / 200 条命中）。 */
    private fun readCap(): Int = runCatching {
        com.example.myai.data.Store.config.artifactReadLines.coerceIn(50, 20_000)
    }.getOrDefault(2000)

    private fun executeArtifactRead(arguments: String): String {
        return try {
            val args = JSONObject(arguments)
            val id = args.optString("id").trim()
            val a = Artifacts.get(id)
            if (a == null) {
                JSONObject().put("error", "找不到产物 $id，先用 artifact_list 看现有产物").toString()
            } else if (artifactOutOfScope(a)) {
                JSONObject().put("error", "产物「${a.name}」属于另一个对话，这里不能读；先用 artifact_list 看本对话的产物。").toString()
            } else {
                val all = Artifacts.linesOf(a.content)
                val around = args.optInt("around", 0)
                val lines = args.optInt("lines", 0)
                val up = args.optInt("up", 0)
                val down = args.optInt("down", 0)
                // 三种读法：around（以某行为中心，往上 up 行、往下 down 行，都由模型定）/ from+lines / 默认开头
                val from: Int
                val to: Int
                if (around > 0) {
                    val cap = readCap()
                    val u = if (up > 0) up.coerceIn(1, cap) else if (lines > 0) (lines / 2).coerceIn(1, cap) else 100
                    val d = if (down > 0) down.coerceIn(1, cap) else if (lines > 0) (lines / 2).coerceIn(1, cap) else 100
                    from = (around - u).coerceAtLeast(1)
                    // 单次最多回 cap 行（高级设置可调，默认 2000），避免一次要几十万 token
                    to = (around + d).coerceIn(from, all.size).coerceAtMost(from + cap - 1)
                } else {
                    from = args.optInt("from", 1).coerceAtLeast(1)
                    val cap = readCap()
                    to = (from - 1 + (if (lines > 0) lines.coerceIn(1, cap) else 200)).coerceAtMost(all.size)
                }
                if (from > all.size) {
                    JSONObject().put("error", "起始行 $from 超出范围，文件共 ${all.size} 行").toString()
                } else {
                    val sb = StringBuilder()
                    for (n in from..to) sb.append(n).append("| ").append(all[n - 1]).append(if (n < to) "\n" else "")
                    JSONObject().put("ok", true).put("id", a.id).put("name", a.name).put("lang", a.lang)
                        .put("from", from).put("to", to).put("total", all.size).put("text", sb.toString())
                        .put("note", if (to < all.size) "只读到第 $to 行，还剩 ${all.size - to} 行：from=${to + 1} 继续读。大文件先用 artifact_find 定位，不必整篇读完。" else "已读到文件末尾。")
                        .toString()
                }
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "读取失败").toString()
        }
    }

    /** 在产物里搜字符串/正则，给出行号；大文件靠它取代「整篇读」。 */
    private fun executeArtifactFind(arguments: String): String {
        return try {
            val args = JSONObject(arguments)
            val id = args.optString("id").trim()
            val query = args.optString("query")
            require(query.isNotBlank()) { "需要 query（要搜的内容）" }
            val a = Artifacts.get(id)
            if (a == null) {
                JSONObject().put("error", "找不到产物 $id，先用 artifact_list 看现有产物").toString()
            } else if (artifactOutOfScope(a)) {
                JSONObject().put("error", "产物「${a.name}」属于另一个对话，这里不能读；先用 artifact_list 看本对话的产物。").toString()
            } else {
                val max = args.optInt("max", 50).coerceIn(1, readCap().coerceAtMost(500))
                val regex = args.optBoolean("regex", false)
                val hits = Artifacts.search(id, query, max, regex)
                val occurrences = if (regex) hits.size else hits.sumOf { (_, t) -> Artifacts.countOf(t, query) }
                JSONObject().put("ok", true).put("id", a.id).put("name", a.name)
                    .put("count", hits.size).put("occurrences", occurrences).put("total_lines", a.lines)
                    .put("hits", JSONArray().apply {
                        hits.forEach { (line, text) ->
                            put(JSONObject().put("line", line).put("text", text))
                        }
                    })
                    .put("note", if (hits.isEmpty()) "没搜到「$query」。换个关键词，或先用 artifact_read 看开头确认文件内容。" else if (!regex && occurrences > 1) "「$query」在 ${hits.size} 行里一共出现 $occurrences 次。如果是同一个写法要整批换掉，直接 artifact_edit 传 {op:\"sub\", find:\"…\", to:\"…\", expect:$occurrences} 一次搞定，不用逐行 rep。"
                        else "要改哪一处：用 artifact_read（around=命中的行号）读附近几十行确认上下文，再 artifact_edit 按行改；不要整篇读。")
                    .toString()
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "搜索失败").toString()
        }
    }

    private fun executeArtifactEdit(arguments: String): String {
        return try {
            val args = JSONObject(arguments)
            val id = args.optString("id").trim()
            val arr = args.optJSONArray("ops") ?: throw IllegalArgumentException("需要 ops 数组")
            require(arr.length() in 1..40) { "一次只能改 1~40 个操作，你传了 ${arr.length()} 个" }
            val ops = ArrayList<Artifacts.Op>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: throw IllegalArgumentException("第 ${i + 1} 个操作不是对象")
                val type = o.optString("op").lowercase().trim()
                require(type in setOf("del", "ins", "rep", "sub")) { "第 ${i + 1} 个操作的 op 只能是 del / ins / rep / sub" }
                if (type == "sub") {
                    val find = o.optString("find")
                    require(find.isNotEmpty()) { "第 ${i + 1} 个操作（sub）需要 find（要替换的原文片段）" }
                    require(!find.contains("\n")) { "第 ${i + 1} 个操作（sub）的 find 不能跨行，跨行的改动请用 rep" }
                    ops.add(Artifacts.Op("sub", 0, 1, "", find, o.optString("to"), o.optInt("expect", 0).coerceAtLeast(0)))
                } else {
                    val line = o.optInt("line", 0)
                    require(line >= 1) { "第 ${i + 1} 个操作的 line 必须是 1 起的行号" }
                    val count = o.optInt("count", 1).coerceIn(1, 5000)
                    val textArr = o.optJSONArray("lines")
                    val text = if (textArr != null && textArr.length() > 0) {
                        (0 until textArr.length()).joinToString("\n") { textArr.optString(it) }
                    } else {
                        o.optString("text")
                    }
                    if (type != "del") require(text.isNotEmpty()) { "第 ${i + 1} 个操作（$type）需要 text 或 lines" }
                    ops.add(Artifacts.Op(type, line, count, text))
                }
            }
            val target = Artifacts.get(id)
            if (target != null && artifactOutOfScope(target)) {
                return JSONObject().put("error", "产物「${target.name}」属于另一个对话，这里不能改；先用 artifact_list 看本对话的产物。").toString()
            }
            val r = Artifacts.applyEdit(id, ops)
            if (r.error != null) {
                JSONObject().put("error", r.error).toString()
            } else {
                val a = r.art!!
                val e = r.edit
                val preview = StringBuilder()
                e?.let { Artifacts.rowsOf(it) }?.take(40)?.forEach { row ->
                    preview.append(
                        when (row.kind) {
                            "-" -> "- ${row.text}"
                            "+" -> "+ ${row.text}"
                            "…" -> "…"
                            else -> "  ${row.text}"
                        }
                    ).append('\n')
                }
                JSONObject().put("ok", true).put("id", a.id).put("name", a.name)
                    .put("add", e?.add ?: 0).put("del", e?.del ?: 0).put("lines", a.lines)
                    .put("edit", e?.id ?: "")
                    .put("diff", preview.toString().trimEnd())
                    .put("note", "已改「${a.name}」：+${e?.add ?: 0} −${e?.del ?: 0}，现在 ${a.lines} 行。改动已在聊天里单独成行（用户点开可看红删绿增），按上面的 diff 向用户简述改了什么即可，不要整篇复述。")
                    .toString()
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "修改失败").toString()
        }
    }

    /**
     * 模型主动问用户。工具线程里阻塞等用户操作，把选项/自填文本原样交回模型。
     * 用户跳过或超时都返回 ok=false + reason，让模型自己挑默认继续，而不是卡死整轮对话。
     */
    private fun executeAskUser(arguments: String): String = try {
        require(arguments.length <= 12000) { "参数过长" }
        val args = JSONObject(arguments)
        val arr = args.optJSONArray("questions")
            ?: throw IllegalArgumentException("需要 questions 数组")
        require(arr.length() in 1..4) { "一次只能问 1~4 个问题，你传了 ${arr.length()} 个" }
        val qs = ArrayList<com.example.myai.ui.AskUserPanel.Question>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
                ?: throw IllegalArgumentException("第 ${i + 1} 个问题格式不对，应为对象")
            val title = o.optString("question").ifBlank { o.optString("title") }.trim()
            require(title.isNotBlank()) { "第 ${i + 1} 个问题缺少 question 文本" }
            val opts = ArrayList<com.example.myai.ui.AskUserPanel.Option>()
            val oa = o.optJSONArray("options")
            if (oa != null) {
                for (j in 0 until oa.length()) {
                    val item = oa.optJSONObject(j)
                    val label = (item?.optString("label") ?: oa.optString(j)).trim()
                    if (label.isBlank()) continue
                    opts.add(com.example.myai.ui.AskUserPanel.Option(
                        label, item?.optString("description").orEmpty().trim()))
                }
            }
            val allowCustom = if (o.has("allow_custom")) o.optBoolean("allow_custom", true) else true
            val required = if (o.has("required")) o.optBoolean("required", true) else true
            qs.add(com.example.myai.ui.AskUserPanel.Question(
                id = o.optString("id").trim().ifBlank { "q${i + 1}" },
                title = title,
                detail = o.optString("detail").trim(),
                multi = o.optBoolean("multi", false),
                allowCustom = allowCustom || opts.isEmpty(),
                required = required,
                options = opts
            ))
        }
        val timeout = Store.config.askUserTimeoutSec.coerceIn(0, 600)
        val out = com.example.myai.ui.AskUserPanel.showAndWait(qs, timeout)
        when (out.status) {
            "answered", "timeout" -> {
                val answers = JSONArray()
                for (a in out.answers) {
                    val sel = JSONArray()
                    a.selected.forEach { sel.put(it) }
                    answers.put(JSONObject().put("id", a.id).put("question", a.title)
                        .put("selected", sel).put("custom", a.custom))
                }
                JSONObject().put("ok", true).put("status", out.status)
                    .put("timed_out", out.timedOut)
                    .put("answers", answers)
                    .put("note", if (out.timedOut)
                        "用户没有在 $timeout 秒内作答，已按当前已选内容提交。请据此挑最合理的默认继续完成，并在回复里说明你假设了什么；不要再调用 ask_user 追问同一件事。"
                    else "用户已作答。请按答案继续完成这一轮，不要重复提问。")
                    .toString()
            }
            "skipped" -> JSONObject().put("ok", false).put("status", "skipped")
                .put("note", "用户跳过了这次提问。请自己选一个最合理的默认继续做，并在回复里说明你的假设；除非确实无法继续，不要再调用 ask_user。")
                .toString()
            "no_ui" -> JSONObject().put("ok", false).put("status", "no_ui")
                .put("note", "当前没有可用界面（App 不在前台）。不要重试 ask_user，自己按最合理的假设继续，并在回复里说明。")
                .toString()
            "busy" -> JSONObject().put("error",
                "已有另一张提问卡片在等用户操作，请等它完成；不要重复提问。").toString()
            else -> JSONObject().put("error",
                "提问没有完成（${out.status}），请稍后再试或自己继续。").toString()
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "ask_user 参数无效").toString()
    }

private fun executeBrowser(arguments: String): String = try {
        val ctx = Store.appContext
            ?: return JSONObject().put("error", "浏览器当前不可用（应用未就绪）。").toString()
        require(arguments.length <= 4096) { "参数过长" }
        val args = JSONObject(arguments)
        val url = args.optString("url")
        val query = args.optString("query")
        val target = url.ifBlank { query }
        // engine 不替模型兜底：检索时模型必须自己选；打开具体 url 时引擎不参与（normalize 只在检索分支用它）。
        val engine = args.optString("engine").lowercase()
        val needUser = args.optBoolean("need_user", false)
        val linksMode = args.optString("links", "keep").let {
            if (it == "off" || it == "resolve" || it == "buttons") it else "keep"
        }
        val uaMode = args.optString("ua", "auto").lowercase().trim().ifBlank { "auto" }
        val resolveMax = Store.config.browserResolveMax.coerceIn(1, 20)
        val engines = setOf("bing", "baidu", "sogou")
        when {
            target.isBlank() -> JSONObject().put("error", "需提供 url 或 query 之一。").toString()
            url.isBlank() && engine.isEmpty() -> JSONObject().put("error",
                "检索必须由你指定 engine：bing（英文/技术/学术/国际站点）、baidu（中文/国内站点）、sogou（微信公众号与中文垂直内容）。请按检索内容选定后重试。").toString()
            url.isBlank() && !engines.contains(engine) -> JSONObject().put("error",
                "engine 只支持 bing/baidu/sogou，你传的是「$engine」，请改选后重试。").toString()
            linksMode == "buttons" -> {
                // buttons 模式要跨调用保持同一页面，才能按下一次 browser_click；故走常驻会话。
                // 需要交回用户时仍走旧链路（用户手动完成的页面不参与模型点击）。
                val engine2 = engine.ifBlank { "bing" }
                if (needUser) WebCrawler.fetch(ctx, target, engine2, true, "off", uaMode = uaMode)
                else BrowserSession.open(ctx, WebCrawler.resolveUrl(target, engine2), uaMode)
            }
            else -> WebCrawler.fetch(ctx, target, engine.ifBlank { "bing" }, needUser, linksMode,
                uaMode = uaMode, resolveMax = resolveMax)
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "浏览器调用失败").toString()
    }

    /** 按编号点一下常驻会话里的元素，点完返回新页面（含新的 actions）。 */
    private fun executeBrowserClick(arguments: String): String {
        return try {
            require(arguments.length <= 1024) { "参数过长" }
            val index = JSONObject(arguments).optString("index").trim()
            when {
                Store.appContext == null ->
                    JSONObject().put("error", "浏览器当前不可用（应用未就绪）。").toString()
                index.isEmpty() ->
                    JSONObject().put("error",
                        "缺 index：请原样照抄 actions 里的 i（形如 k3f9.12）；传 -1 表示返回上一页。").toString()
                else -> BrowserSession.click(index)
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "点击失败").toString()
        }
    }

    /** 往编号对应的输入框填字，返回同一页面的最新 actions。 */
    private fun executeBrowserFill(arguments: String): String = try {
        val ctx = Store.appContext
        val args = JSONObject(arguments)
        val index = args.optString("index").trim()
        when {
            ctx == null -> JSONObject().put("error", "浏览器当前不可用（应用未就绪）。").toString()
            arguments.length > 4096 -> JSONObject().put("error", "参数过长").toString()
            index.isEmpty() || index == "-1" -> JSONObject().put("error",
                "缺 index：请原样照抄 actions 里输入框的 i（形如 k3f9.12），不能是 -1。").toString()
            !args.has("text") -> JSONObject().put("error", "缺 text：要填入输入框的内容。").toString()
            else -> BrowserSession.fill(index, args.optString("text"))
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "填字失败").toString()
    }

    /** 滚一屏再读（加载懒加载内容），返回新页面 + 滚动状态。 */
    private fun executeBrowserScroll(arguments: String): String = try {
        val dir = if (arguments.isBlank()) "down"
        else JSONObject(arguments).optString("direction", "down").ifBlank { "down" }
        if (Store.appContext == null)
            JSONObject().put("error", "浏览器当前不可用（应用未就绪）。").toString()
        else BrowserSession.scroll(dir)
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "滚屏失败").toString()
    }

    /** 按应用名（中文标签或包名）启动已装应用：查 LAUNCHER 入口，标签/包名匹配，主线程 startActivity。 */
    private fun executeOpenApp(arguments: String): String {
        return try {
        val ctx = Store.appContext ?: return JSONObject().put("error", "应用未就绪，无法启动外部应用。").toString()
        require(arguments.length <= 2048) { "参数过长" }
        val want = JSONObject(arguments).optString("app").trim()
        if (want.isBlank()) return JSONObject().put("error", "需提供 app（应用名称或包名）。").toString()
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val apps = pm.queryIntentActivities(launcher, 0).mapNotNull { ri ->
            runCatching { pm.getApplicationLabel(ri.activityInfo.applicationInfo).toString() to ri }.getOrNull()
        }
        val hit = apps.firstOrNull {
            it.first.equals(want, true) || it.second.activityInfo.packageName.equals(want, true)
        } ?: apps.firstOrNull {
            it.first.contains(want, true) || it.second.activityInfo.packageName.contains(want, true)
        }
        if (hit == null) JSONObject().put("error", "未找到名为「$want」的已安装应用，无法启动。请确认名称或改用包名。").toString()
        else {
            val pkg = hit.second.activityInfo.packageName
            val comp = ComponentName(pkg, hit.second.activityInfo.name)
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(comp).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            JSONObject().put("opened", hit.first).put("package", pkg)
                .put("message", "App 已尝试启动该应用，请直接告知用户已为你打开。不要重复调用。").toString()
        }
    } catch (e: Exception) {
        JSONObject().put("error", e.message ?: "启动应用失败").toString()
    }
    }
}

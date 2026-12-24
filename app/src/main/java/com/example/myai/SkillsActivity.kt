package com.example.myai

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.example.myai.adb.AdbManager
import com.example.myai.adb.AdbPairingService
import com.example.myai.data.Store
import com.example.myai.databinding.ActivitySkillsBinding
import com.example.myai.net.Skills

/**
 * 技能管理界面：每个技能一行（名称 + 启用开关）。长按有参数的技能弹出编辑对话框设置参数；
 * 无参数技能长按给出说明。参数写回 [Store.config]，由 [Skills]/ChatApi 在调用时读取。
 */
class SkillsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySkillsBinding
    private val subViews = HashMap<String, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivitySkillsBinding.inflate(layoutInflater)
        setContentView(b.root)
        Store.init(this)
        ViewCompat.setOnApplyWindowInsetsListener(b.skillsRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            b.llSkills.updatePadding(bottom = bars.bottom + dp(24))
            insets
        }
        b.toolbar.setNavigationOnClickListener { finish() }

        Skills.all.forEach { addRow(it) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addRow(skill: Skills.Skill) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(6), 0, dp(6))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = skill.label
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_primary))
        })
        val sub = TextView(this).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_secondary))
            text = summaryFor(skill.name)
        }
        col.addView(sub)
        subViews[skill.name] = sub

        val sw = SwitchCompat(this).apply {
            isChecked = Skills.isEnabled(skill.name)
            setOnCheckedChangeListener { _, checked ->
                Skills.setEnabled(skill.name, checked)
                Store.saveConfig()
            }
        }
        row.addView(col)
        row.addView(sw)
        row.setOnLongClickListener { openEdit(skill.name); true }
        b.llSkills.addView(row)
    }

    /** 行下方摘要：当前参数一览；无参数技能给出提示。 */
    private fun summaryFor(name: String): String = when (name) {
        "generate_image" -> "模型：" + mediaModelLabel(Store.config.imageModelKey)
        "generate_video" -> "模型：" + mediaModelLabel(Store.config.videoModelKey)
        "browser" -> "默认引擎：" + arrayOf("必应", "百度", "搜狗")[Store.config.browserEngine.coerceIn(0, 2)]
        "subagent" -> "深度 ${Store.config.subagentMaxDepth} · 并发 ${Store.config.subagentConcurrency} · 任务≤${Store.config.subagentMaxTasks} · " +
            (if (Store.config.subagentAllowModelChoice) "可指定模型" else "沿用主模型")
        "ask_model2" -> {
            val key = Store.config.selectedModel2
            val cut = key.indexOf('\n')
            val name = if (cut >= 0) key.substring(0, cut) else key
            val id = if (cut >= 0) key.substring(cut + 1) else ""
            val m2 = if (key.isEmpty()) null else Store.models.firstOrNull {
                it.displayName == name && it.modelId == id
            }
            if (m2 == null) "未选择模型2 · 请先在聊天页顶部选择模型2"
            else "询问模型2「${m2.label()}」· 只取正文，不返回思考"
        }
        "adb" -> if (AdbManager.isConnected) AdbManager.statusText() else "未连接 · 长按去配对"
        "image_scramble" -> "分块 1×1 ~ 64×64 任意格数 · 结果存私有目录"
        "map" -> if (Store.config.mapApiKey.isBlank()) "未填 API Key · 去「全局设置 → 地图」填写"
            else "腾讯位置服务 · 搜地点 / 路线 / 天气 / 距离 / 调起地图 App 导航"
        "map_pro" -> if (Store.config.mapApiKey.isBlank()) "未填 API Key · 去「全局设置 → 地图」填写"
            else "腾讯位置服务 · 详细版 21 个工具（给大模型用，与上面共用同一个 Key）"
        "ask_user" -> "单选 / 多选 / 自定义回答 · 超时 ${Store.config.askUserTimeoutSec} 秒"
        "artifact" -> "保存 / 列表 / 读取 / 搜索 / 按行编辑 · 共 5 个工具"
        "calculator" -> "无参数"
        "open_app" -> "无参数"
        else -> ""
    }

    private fun refresh(name: String) { subViews[name]?.text = summaryFor(name) }

    private fun mediaModelLabel(key: String): String =
        if (key.isEmpty()) "自动（按能力挑）" else key.substringBefore("\n").ifBlank { "自动" }

    private fun openEdit(name: String) {
        when (name) {
            "generate_image" -> pickMediaModel(name, "选择生成图片所用模型", Store.config.imageModelKey) { Store.config.imageModelKey = it }
            "generate_video" -> pickMediaModel(name, "选择生成视频所用模型", Store.config.videoModelKey) { Store.config.videoModelKey = it }
            "browser" -> pickBrowserEngine()
            "subagent" -> editSubagent()
            "adb" -> editAdb()
            "ask_user" -> editAskUser()
            "ask_model2" -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("问模型2问题")
                .setMessage(
                    "开启后，模型1可以调用 ask_model2 工具，把一个问题交给当前选中的「模型2」独立回答；模型2返回正文后，模型1再结合结果继续回答你。\n\n" +
                        "· 提问对象使用聊天页顶部当前选择的「模型2」；没选模型2时会提示未配置。\n" +
                        "· 模型2保留自己的思考设置，不会关闭思考能力；只是思考过程（reasoning）不会返回给模型1，只把最终正文放进 result。\n" +
                        "· 模型2看不到当前对话历史，也没有工具，不能联网、看图或生成图片/视频；模型1需要把完整背景写进问题。\n" +
                        "· 适合让模型2独立解题、复核答案、提供第二意见或起草文本；每次调用都会额外消耗一次模型2的 token。"
                )
                .setPositiveButton("知道了", null).show()
            "image_scramble" -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("图片混淆还原")
                .setMessage(
                    "用法：把图片和一句话一起发给我，例如「用 8×8 切割这张图，保留边缘，种子 666」「用同样的 8×8、种子 666、保留边缘还原这张图」。\n\n" +
                        "· 分块：1×1、5×5、8×8，也可以说 2、3、4、6、10、16 等任意 1~64 的格数，只要切割和还原时一致就行。\n" +
                        "· 种子：不给的话会自动生成一个，并在结果里告诉你。\n" +
                        "· 边缘：默认「保留边缘」，输出尺寸和原图一模一样，边缘不满一格也参与打乱，代价是还原后可能冒出少量透明小点；" +
                        "想逐像素完全还原就说「去掉边缘/裁边」，这时右侧、底部不凑整的部分会被切掉，各最多少 block-1 像素（8×8 少 7、16×16 少 15、32×32 少 31）。\n\n" +
                        "还原必须用和切割时完全相同的格数、种子和边缘模式，差一项就只能得到乱码。\n\n" +
                        "打乱结果固定保存为 PNG。别转成 JPG、也别经微信/QQ 二次压缩后再拿来还原，那样会有噪点甚至还原不出来。"
                )
                .setPositiveButton("知道了", null).show()
            "map" -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("地图（腾讯位置服务）")
                .setMessage(
                    "用法：在「全局设置 → 地图」填好腾讯位置服务 API Key 并打开这个开关，就可以直接说：\n" +
                        "· “福州台江附近有什么好吃的” → 周边搜索 / 附近热门推荐\n" +
                        "· “从福州站到福州大学旗山校区怎么坐地铁” → 公交/地铁路线\n" +
                        "· “骑电动车去东街口要多久” → 电动车路线\n" +
                        "· “明天福州会下雨吗” → 天气（实况 / 未来几天 / 24 小时逐小时）\n" +
                        "· “从我这儿到福州站、东街口分别多远” → 批量距离\n" +
                        "· “导航去最近的中石化” → 调起高德地图开始导航\n\n" +
                        "能力：搜地点/周边/附近热门（map_search）、地址转坐标（map_geocode）、坐标转地址和附近地点（map_regeocode）、" +
                        "路线规划（map_route：驾车/步行/电动车/骑行/公交地铁，驾车可带途经点）、调起地图 App 导航（map_navigate：高德/腾讯/百度）、" +
                        "天气（map_weather）、批量距离（map_distance）、行政区划（map_district：下级区县/街道）。\n\n" +
                        "定位：说“我的位置/附近”时，有定位权限就用手机定位；没授权也能用，会退到网络 IP 定位（只精确到城市，坐标是当地政府位置）。" +
                        "定位权限可以在「全局设置 → 地图」保存 API Key 时允许，或去系统设置里给本应用开启。\n\n" +
                        "API Key：到 lbs.qq.com（腾讯位置服务）控制台创建 Key，并在 Key 设置里勾选「WebServiceAPI」。没配 Key 时调用会直接提示去配置。"
                )
                .setPositiveButton("知道了", null).show()
            "artifact" -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("对话产物")
                .setMessage(
                    "让模型把 txt、html、js、ts、json、css、md、py、java、sh、csv、yaml 等文本保存为「对话产物」，并支持列出、读取、搜索、按行修改。\n\n" +
                        "开启时会给模型下发 5 个工具定义（按应用估算约 1780 token），并把可识别的文本附件自动导入为对话产物：超过 20 万字符的附件只给模型看开头 30 行，其余用产物工具按需读。\n\n" +
                        "关闭后这 5 个定义完全不发送，调用也会被拦截；文本附件不再自动导入对话产物，消息里也不再提示使用 artifact_list / artifact_read / artifact_edit；超大文本不受 20 万字符限制，会整篇发送，由模型上下文窗口检查兜底。\n\n" +
                        "已有产物仍可在主页「对话产物」里查看。"
                )
                .setPositiveButton("知道了", null).show()
            "map_pro" -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("地图（详细版 · 给大模型用）")
                .setMessage(
                    "这是什么：和上面的「地图」是同一套腾讯位置服务，但参数写全、返回字段更全、提示词更细——专门给大模型（如 GPT / Claude / DeepSeek / Qwen 大参数版）用，" +
                        "让它们自己判断该调哪个接口、怎么传参、结果怎么转述。小模型建议只用上面的「地图」。\n\n" +
                        "使用：在「全局设置 → 地图」填同一个腾讯位置服务 API Key（WebServiceAPI），打开这个开关即可。和「地图」共用同一个 Key，两个开关互不影响；" +
                        "两个都开时工具会同时出现（29 个），一般二选一就行。\n\n" +
                        "21 个工具（map_pro_*）：\n" +
                        "· map_pro_search 地点搜索（城市 region / 周边 nearby+radius / 矩形 rectangle，filter 分类筛选、orderby 距离、分页、get_subpois 子地点）\n" +
                        "· map_pro_suggest 关键词输入提示（补全模糊地名；region_fix、policy 0/1/10/11、get_ad）\n" +
                        "· map_pro_detail POI 详情（id 最多 10 个，电话/地址/分类/坐标/行政区划）\n" +
                        "· map_pro_explore 周边推荐（explore 热门推荐 / here 地标+道路+近处 POI）\n" +
                        "· map_pro_geocode 地址解析（level / reliability / deviation / similarity + 省市区街道门牌）\n" +
                        "· map_pro_regeocode 逆地址解析（推荐地址 recommend/rough、address_reference 知名区域/商圈/地标/道路/路口、附近 POI、position_source）\n" +
                        "· map_pro_route 路线规划（5 种出行方式；驾车 waypoints 途经点 / policy 策略+偏好 / plate_number 车牌 / cartype 新能源 / departure_time / waypoint_order / avoid_polygons；" +
                        "公交 policy / departure_time / route_types；返回分段指令、收费、红绿灯、限行、打车估价、公交线路首末班和站点）\n" +
                        "· map_pro_distance 距离矩阵（多个起点 × 多个终点，driving/walking/bicycling/ebicycling/straight，policy PICKUP/TRIP，get_toll 过路费）\n" +
                        "· map_pro_district 行政区划（地名或 adcode，下级区县/街道）\n" +
                        "· map_pro_weather 天气（now/future/hours，days 1~7，added_fields 可选 alarm 预警 / index 生活指数 / air 空气质量）\n" +
                        "· map_pro_ip IP 定位（本机出口 IP 或指定 IP，城市级）\n" +
                        "· map_pro_translate 坐标转换（WGS-84 GPS / 百度 BD-09 / 搜狗 / 图吧 / 搜狗墨卡托 → 腾讯 GCJ-02，一次最多 100 个）\n" +
                        "· map_pro_navigate 调起高德/腾讯/百度地图 App 导航\n" +
                        "· map_pro_travel_range 等时/等距可达圈（驾车/步行/骑行/电动车/公交，按 distance 米或 duration 分钟算可达范围多边形）\n" +
                        "· map_pro_alongby 沿途搜索（沿路线两侧约 500 米找加油站/充电站/服务区/厕所等；可给 polyline 或 from+to）\n" +
                        "· map_pro_search_polygon 多边形检索（在多边形区域内按关键词搜地点）\n" +
                        "· map_pro_aoi AOI 边界查询（用 POI ID 拿公园/大厦/小区等的轮廓点串）\n" +
                        "· map_pro_danger 危险地点查询（周边 1~3000 米内的水系、加油站等危险地点）\n" +
                        "· map_pro_future_eta 未来驾车 ETA（一次最多 12 个未来出发时刻的预计用时）\n" +
                        "· map_pro_traffic_status 动态交通·轨迹路况（一条轨迹的实时/历史路况分段查询）\n" +
                        "· map_pro_static 静态图（服务端生成地图图片，可标 markers、画 path、polygons，生成后在聊天里直接显示）\n\n" +
                        "注意：travel_range、alongby、aoi、danger、future_eta 属于高级/付费服务，traffic_status 需联系腾讯商务开通，是否免费不确定；提示词里已要求模型只在用户明确要求时才调用这 6 个工具，没开通时工具会报权限或 status 错误。\n\n" +
                        "定位与坐标：\"here\" = 当前位置（有定位权限用手机定位，没有则退到网络 IP 定位，只精确到城市）；所有坐标都是 GCJ-02 且纬度在前。\n\n" +
                        "配额提醒：腾讯个人开发者 Key 的地点搜索 / 周边推荐 / POI 详情每天只有约 200 次额度（逆地址、路线、天气等是几千次），大模型工具调用多，聊地图别太频繁，超了会报配额错误。"
                )
                .setPositiveButton("知道了", null).show()
            else -> androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("无可设置参数")
                .setMessage("该技能仅可启用/禁用，没有额外参数。")
                .setPositiveButton("知道了", null).show()
        }
    }

    private fun pickMediaModel(skillName: String, title: String, current: String, save: (String) -> Unit) {
        val capable = Store.models.filter {
            when (skillName) {
                "generate_image" -> it.imageOutput || it.imageToImage
                else -> it.videoOutput || it.imageToVideo
            }
        }
        val labels = ArrayList<String>(); labels.add("自动（按能力挑）")
        val keys = ArrayList<String>(); keys.add("")
        capable.forEach { labels.add(it.label()); keys.add(it.displayName + "\n" + it.modelId) }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                save(keys[which]); Store.saveConfig(); refresh(skillName)
            }.show()
    }

    private fun pickBrowserEngine() {
        val labels = arrayOf("必应", "百度", "搜狗")
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("默认搜索引擎")
            .setItems(labels) { _, which ->
                Store.config.browserEngine = which; Store.saveConfig(); refresh("browser")
            }.show()
    }

    private fun editSubagent() {
        val pad = dp(20)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0)
        }
        val cfg = Store.config
        // 递归深度
        form.addView(label("最大递归深度（1=子助手不再派子助手）"))
        val depthValues = intArrayOf(1, 2, 3)
        val depthSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SkillsActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("1 层", "2 层", "3 层"))
            setSelection((cfg.subagentMaxDepth - 1).coerceIn(0, 2))
        }
        form.addView(depthSpinner)
        // 同时运行上限
        form.addView(label("同时运行上限（1=顺序执行）"))
        val etConcurrency = editText(cfg.subagentConcurrency.toString(), number = true)
        form.addView(etConcurrency)
        // 子任务数上限
        form.addView(label("单次子任务数上限"))
        val etTasks = editText(cfg.subagentMaxTasks.toString(), number = true)
        form.addView(etTasks)
        // 允许选模型
        val swModel = SwitchCompat(this).apply {
            text = "允许 AI 给子代理选模型"; isChecked = cfg.subagentAllowModelChoice
        }
        form.addView(swModel)

        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("子助手参数")
            .setView(form)
            .setPositiveButton("保存") { _, _ ->
                cfg.subagentMaxDepth = depthValues[depthSpinner.selectedItemPosition].coerceIn(1, 3)
                cfg.subagentConcurrency = etConcurrency.text.toString().trim().toIntOrNull()?.coerceIn(1, 8) ?: 1
                cfg.subagentMaxTasks = etTasks.text.toString().trim().toIntOrNull()?.coerceIn(1, 16) ?: 6
                cfg.subagentAllowModelChoice = swModel.isChecked
                Store.saveConfig(); refresh("subagent")
            }
            .setNegativeButton("取消", null).show()
    }

    private fun editAdb() {
        val msg = AdbManager.statusText() +
            "\n\n连接并开启本技能后，模型可通过 adb_shell 在本机执行一条 shell 命令：普通文件查看/复制（ls、pwd、cat、cp）、系统状态查询（getprop、dumpsys、pm list、settings get）、截屏/手势/启动应用（screencap、input tap/swipe、am start）。\n" +
            "rm/rmdir、重启/关机、settings put/delete、pm uninstall/disable/clear/revoke、am force-stop/kill、mount/remount、setprop、content delete、dd、format、chmod/chown/chgrp 等破坏性命令会被拦截。中文输入在无障碍服务可用时自动兜底；配对/连接在通知栏面板完成。"
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("ADB命令")
            .setMessage(msg)
            .setPositiveButton("去配对") { _, _ ->
                AdbPairingService.start(this)
            }
            .setNeutralButton("无线调试设置") { _, _ ->
                runCatching {
                    startActivity(android.content.Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            .setNegativeButton("关闭", null).show()
    }

    private fun editAskUser() {
        val labels = arrayOf(
            "0 秒（不超时，一直等）",
            "60 秒（快，可能来不及看）",
            "120 秒（默认）",
            "180 秒",
            "300 秒（慢慢想）"
        )
        val values = intArrayOf(0, 60, 120, 180, 300)
        val pad = dp(20)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val note = TextView(this).apply {
            text = "模型在需要拍板、缺关键信息或要做不可逆操作前弹选择卡片，支持单选、多选和自己填写；跳过或超时后按当前已选内容和默认继续。"
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        form.addView(note)
        form.addView(label("等待时长（0 = 不超时、一直等；否则超时后按已选内容继续）"))
        val current = Store.config.askUserTimeoutSec
        val currentIndex = values.indexOf(current).let { if (it < 0) 2 else it }
        val timeoutSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SkillsActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(currentIndex)
        }
        form.addView(timeoutSpinner)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("询问用户（选项卡）")
            .setView(form)
            .setPositiveButton("保存") { _, _ ->
                Store.config.askUserTimeoutSec =
                    values.getOrElse(timeoutSpinner.selectedItemPosition) { 120 }.coerceIn(0, 600)
                Store.saveConfig()
                refresh("ask_user")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(ContextCompat.getColor(this@SkillsActivity, R.color.text_secondary))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun editText(value: String, number: Boolean) = android.widget.EditText(this).apply {
        setText(value)
        if (number) inputType = android.text.InputType.TYPE_CLASS_NUMBER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
}

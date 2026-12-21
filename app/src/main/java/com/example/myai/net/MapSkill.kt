package com.example.myai.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.myai.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 地图技能：腾讯位置服务（WebService API，GET + key 鉴权）+ 调起手机地图 App 导航。
 * 思路参考「简易导航」项目（E:\AndroidProject\jianyidaohang）：搜地点、步行/电动车/驾车/公交路线、
 * 以及跳转高德地图继续导航；这里把能力放到云端接口（不用塞地图 SDK，APK 不变大），由模型按需调用。
 *
 * 接口（https://apis.map.qq.com/ws/...，返回 status=0 为正常）：
 *  - 地点搜索  /place/v1/search       boundary=region(城市,1) / nearby(lat,lng,半径,1)
 *  - 周边推荐  /place/v1/explore      boundary=nearby(lat,lng,半径) 不带关键词，返回周边热门地点
 *  - 地理编码  /geocoder/v1/?address=  地址 → 坐标
 *  - 逆地址    /geocoder/v1/?location= 坐标 → 地址 + 周边 POI
 *  - 路线规划  /direction/v1/{driving|walking|bicycling|ebicycling|transit}/?from=&to=（驾车支持 waypoints 途经点）
 *  - 距离矩阵  /distance/v1/matrix    一个起点 → 多个终点的距离/时间
 *  - 天气查询  /weather/v1/           实况 now / 未来几天 future / 24 小时逐小时 hours（adcode 或坐标）
 *  - 行政区划  /district/v1/search|getchildren  地名 → adcode + 下级区县/街道
 *  - IP 定位   /location/v1/ip       没给定位权限时的兜底（只精确到城市）
 *
 * 「当前位置」= 有定位权限就读系统最近一次定位（太旧则现要一次，最多等 3 秒）；
 * 没有权限或拿不到 → 退到 IP 定位（城市级），结果里会注明来源，不冒充精确定位。
 */
object MapSkill {

    private const val BASE = "https://apis.map.qq.com/ws"

    // ---------------- 工具定义 ----------------

    fun toolDefs(): List<JSONObject> = listOf(
        searchTool(), geocodeTool(), regeocodeTool(), routeTool(), navigateTool(), weatherTool(), distanceTool(), districtTool()
    )

    private fun prop(type: String, desc: String): JSONObject = JSONObject().put("type", type).put("description", desc)

    private fun fn(name: String, desc: String, props: JSONObject, required: List<String>): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", props)
                .put("required", JSONArray(required)).put("additionalProperties", false)))

    private fun searchTool(): JSONObject = fn(
        "map_search",
        "腾讯地图·找地点/周边。按关键词搜真实地点（餐馆、酒店、加油站、景点、车站、商场、医院、小区…），返回名称、地址、坐标、距离、电话。\n" +
            "什么时候用：用户问“附近/周边哪有XX”“XX附近有什么好吃的”“福州有哪些XX”“帮我找XX在哪”。\n" +
            "怎么填：找用户附近 → keyword=要搜的东西，location=\"here\"；找某个城市/省份（用户不在当地）→ keyword=要搜的东西，city=\"城市名或省份名\"；\n" +
            "用户只说“附近有什么好吃的/好玩的”、没给具体词 → keyword 不填，location=\"here\"，会推荐周边热门地点。\n" +
            "例：用户“台江附近有什么加油站”→ {keyword:\"加油站\", location:\"here\"}；用户“福州有什么好玩的”→ {keyword:\"景点\", city:\"福州\"}；用户“黑龙江附近有什么加油站”→ {keyword:\"加油站\", city:\"黑龙江\"}。\n" +
            "注意：用户问的是外地（如“黑龙江附近…”），不要填 location=\"here\"（那是用户手机所在位置）。\n" +
            "返回的 name 可以直接填进 map_route / map_navigate 的 from/to，不用再查坐标。",
        JSONObject()
            .put("keyword", prop("string", "搜什么，一个词最好，如“加油站”“海底捞”“福州站”“酒店”。用户没指定类型、只想看附近热门推荐时可不填（要配合 location 或 city）"))
            .put("city", prop("string", "在哪个城市/省份搜，如“福州”“北京”“黑龙江”。用户说了城市或省份、又不在当地时填（工具会自动换成当地行政区划代码）"))
            .put("location", prop("string", "搜索中心：\"here\"=当前位置；或 \"lat,lng\"。填了就是“以这个点为中心找周边”"))
            .put("radius", prop("integer", "周边半径（米），10~1000，默认 1000。有 location 才生效"))
            .put("page_size", prop("integer", "返回几条，1~20，默认 10"))
            .put("sort", prop("string", "distance=按距离从近到远（默认）；default=综合推荐")),
        emptyList()
    )

    private fun geocodeTool(): JSONObject = fn(
        "map_geocode",
        "腾讯地图·地址转坐标。把文字地址（如“福州市台江区五一中路51号”“福州大学旗山校区”）解析成经纬度 lat,lng 和省市区。\n" +
            "什么时候用：用户给了一段地址，问“这个地址在哪/具体位置/帮我定位这个地址”时用。\n" +
            "注意：找店名、景点名、车站名（如“海底捞”“福州站”）用 map_search 更准；地址写全一点（市+区+路+门牌号），另填 city 更准。",
        JSONObject()
            .put("address", prop("string", "必填：要解析的地址文字，如“福州市台江区五一中路51号”"))
            .put("city", prop("string", "可选：地址所在城市（如“福州”），地址里已经写了城市可不填")),
        listOf("address")
    )

    private fun regeocodeTool(): JSONObject = fn(
        "map_regeocode",
        "腾讯地图·坐标转地址（逆地址解析）。给坐标或 \"here\"（当前位置），返回标准地址、推荐描述、省市区街道和附近的地点列表。\n" +
            "什么时候用：用户问“我在哪 / 这是什么地方 / 我这儿附近有什么”时用它，location 填 \"here\" 就是查当前位置。\n" +
            "返回里的 position_source 会写定位来源：手机定位才是精确位置；显示“网络 IP 定位”时只精确到城市（坐标是政府位置），回答时必须说明只是大概城市，别当成精确位置。",
        JSONObject()
            .put("location", prop("string", "必填：\"here\"=当前位置；或 \"lat,lng\" 坐标（纬度在前）"))
            .put("nearby", prop("boolean", "可选：是否返回附近地点列表，默认 true"))
            .put("radius", prop("integer", "可选：附近地点搜索半径（米），100~5000，默认 1000")),
        listOf("location")
    )

    private fun routeTool(): JSONObject = fn(
        "map_route",
        "腾讯地图·路线规划：查两地之间怎么走、多远、大概多久、坐哪路公交地铁，返回距离（米）、耗时（分钟）和分步走法。\n" +
            "什么时候用：用户问“从A到B怎么走 / 多远 / 要多久 / 坐什么车 / 骑电动车多久”。只是查路线用它；用户说“导航去/带我去/打开地图”（要跳到地图 App 开始导航）用 map_navigate。\n" +
            "mode 必填：driving 驾车｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交地铁（用户没指定就按语境选，默认 driving）。\n" +
            "from/to 必填：直接写地点名（写全一点，如“福州站”“福州大学旗山校区”）、\"here\"（当前位置）或 \"lat,lng\"，不用先查坐标。\n" +
            "例：用户“从福州站到三坊七巷坐地铁怎么走”→ {mode:\"transit\", from:\"福州站\", to:\"三坊七巷\"}。\n" +
            "回答时挑重点（距离、大概时间、关键换乘/走法），不要整段照搬 steps。",
        JSONObject()
            .put("mode", prop("string", "必填：driving 驾车｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交地铁"))
            .put("from", prop("string", "必填：起点，\"here\" / \"lat,lng\" / 地点名或地址"))
            .put("to", prop("string", "必填：终点，\"here\" / \"lat,lng\" / 地点名或地址"))
            .put("city", prop("string", "可选：起终点所在城市（如“福州”），地点名解析不准时填上"))
            .put("via", prop("string", "可选：途经点，仅驾车有效；多个用英文分号隔开（如“东街口;福州站”），最多 5 个，超出只取前 5 个"))
            .put("policy", prop("string", "可选：驾车填 LEAST_TIME 时间短 / AVOID_HIGHWAY 不走高速 / HIGHWAY_FIRST 高速优先 / LEAST_FEE 少收费；公交地铁填 LEAST_TIME 时间短 / LEAST_TRANSFER 少换乘 / LEAST_WALKING 少步行 / SUBWAY_FIRST 地铁优先，逗号组合如 LEAST_TRANSFER,NO_SUBWAY")),
        listOf("mode", "from", "to")
    )

    private fun navigateTool(): JSONObject = fn(
        "map_navigate",
        "腾讯地图·调起手机里的地图 App 真正开始导航（会切到高德/腾讯/百度地图）。\n" +
            "什么时候用：用户说“导航去XX”“带我去XX”“打开高德/腾讯/百度地图导航到XX”。只问怎么走、多远、多久用 map_route，别用这个。\n" +
            "to 必填：地点名（如“福州站”）或 \"lat,lng\"；from 不填=从当前位置出发；mode 不填=驾车；app 不填=高德，用户点名腾讯/百度就换。\n" +
            "成功后手机会跳到地图界面：直接告诉用户“已在 XX 地图打开，导航到 XX”即可，不要重复调用；失败就照实说，建议换一个 app 或用 map_route。",
        JSONObject()
            .put("to", prop("string", "必填：导航终点，地点名（如“福州站”）或 \"lat,lng\" 坐标"))
            .put("from", prop("string", "可选：起点，不填 = 当前位置"))
            .put("mode", prop("string", "可选：driving 驾车（默认）｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交"))
            .put("app", prop("string", "可选：amap 高德地图（默认）｜qq 腾讯地图｜baidu 百度地图"))
            .put("city", prop("string", "可选：地点所在城市，解析终点不准时填")),
        listOf("to")
    )

    private fun weatherTool(): JSONObject = fn(
        "map_weather",
        "腾讯地图·查天气：实况天气、未来几天预报、未来 24 小时逐小时预报，含天气、温度、风力、湿度、空气质量和预警。\n" +
            "什么时候用：用户问“今天/明天/这几天天气怎么样”“会下雨吗”“空气质量”“冷不冷”。天气必须查这个工具，不要凭记忆回答。\n" +
            "location：城市或区县名（如“福州”“北京市朝阳区”），或 \"here\"（当前位置）；不填默认当前位置。\n" +
            "type：now 实况（默认，问“现在/今天天气”）；future 未来几天（问“明天/周末/这几天”）；hours 未来 24 小时逐小时（问“下午/几小时后会不会下雨”）。\n" +
            "例：用户“明天福州会下雨吗”→ {location:\"福州\", type:\"future\"}；用户“现在冷不冷”→ {type:\"now\"}。\n" +
            "返回后用自己的话概括（地点、天气、温度、要不要带伞/加衣），不要贴 JSON。",
        JSONObject()
            .put("location", prop("string", "城市/区县名（如“福州”“朝阳区”），或 \"here\"，或 \"lat,lng\"；不填=当前位置"))
            .put("type", prop("string", "now 实况（默认）｜future 未来几天｜hours 未来24小时逐小时"))
            .put("days", prop("integer", "可选：仅 future 有效，预报几天，1~7，默认 4（当天+3天）")),
        emptyList()
    )

    private fun distanceTool(): JSONObject = fn(
        "map_distance",
        "腾讯地图·批量算距离：一个起点到多个终点分别有多远、要多久。\n" +
            "什么时候用：用户问“从我这到A、B、C分别多远 / 哪个最近 / 都算一下”。只查一个终点就用 map_route（有详细走法）。\n" +
            "from 必填：起点（\"here\" / 地点名 / \"lat,lng\"）；to 必填：终点，多个用英文分号隔开，如 \"福州站;东街口;福州大学旗山校区\"；\n" +
            "mode：driving 驾车（默认）｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜straight 直线距离。\n" +
            "返回每个终点的 distance_m（米）和 duration_min（分钟）。",
        JSONObject()
            .put("from", prop("string", "必填：起点，\"here\"=当前位置 / 地点名 / \"lat,lng\""))
            .put("to", prop("string", "必填：终点，多个用英文分号隔开，如“福州站;东街口;福州大学旗山校区”；每个可以是地点名或“lat,lng”"))
            .put("mode", prop("string", "可选：driving 驾车（默认）｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜straight 直线距离"))
            .put("city", prop("string", "可选：起终点所在城市（如“福州”），地点名解析不准时填")),
        listOf("from", "to")
    )

    private fun districtTool(): JSONObject = fn(
        "map_district",
        "腾讯地图·行政区划查询：查某个省/市/区县的 adcode、中心坐标，以及它的下级区划（有哪些区县、街道、乡镇）。\n" +
            "什么时候用：用户问“XX属于哪个省/市”“XX有哪些区县/街道/乡镇”时用。\n" +
            "keyword 填地名或 adcode，如“福州”“台江区”；children 默认 true 同时列出下级区划。\n" +
            "例：用户“福州有哪些区”→ {keyword:\"福州\", children:true}。",
        JSONObject()
            .put("keyword", prop("string", "必填：地名或 adcode，如“福州”“台江区”“350000”"))
            .put("children", prop("boolean", "可选：是否列出下级区划，默认 true")),
        listOf("keyword")
    )

    // ---------------- 详细版（给大模型用）工具定义：map_pro_* ----------------
    // 与精简版共用同一套 Key / HTTP / 定位 / 地名解析逻辑，但参数写全、返回字段更全、描述更细（含用法与坑）。

    fun proToolDefs(): List<JSONObject> = listOf(
        proSearchTool(), proSuggestTool(), proDetailTool(), proExploreTool(), proGeocodeTool(), proRegeocodeTool(),
        proRouteTool(), proDistanceTool(), proDistrictTool(), proWeatherTool(), proIpTool(), proTranslateTool(), proNavigateTool(),
        proTravelRangeTool(), proAlongbyTool(), proSearchPolygonTool(), proAoiTool(), proDangerTool(),
        proFutureEtaTool(), proTrafficStatusTool(), proStaticTool()
    )

    private fun proSearchTool(): JSONObject = fn(
        "map_pro_search",
        "腾讯地图·地点搜索（/ws/place/v1/search，详细版）。按关键词在指定范围内检索真实 POI（餐馆、酒店、景点、车站、商场、医院、小区、公司……），返回 id、名称、地址、坐标（GCJ-02，纬度在前）、距离、电话、分类和行政区划。\n" +
            "范围三选一：①周边搜索：location（\"here\"｜\"lat,lng\"｜地点名）+ radius（10~1000 米，默认 1000）；②城市/省份搜索：city（城市名如“福州”、省份名如“黑龙江”、或 adcode；工具会自动解析成行政区划代码）；③矩形搜索：rectangle（\"lat1,lng1,lat2,lng2\"，左下角+右上角）。都不给则按网络 IP 所在城市搜。\n" +
            "注意：用户问的是外地（如“黑龙江附近有什么加油站”）时用 city=\"黑龙江\"，不要填 location=\"here\"（那是用户手机所在位置）。\n" +
            "参数：filter 支持分类筛选（如 \"category=美食\"、\"category=大学,中学\"、\"tel<>null\"）；orderby=\"_distance\" 按距离排序（仅周边/矩形有效）；page_size 最大 20；page_index 翻页从 1 开始（最多返回 200 条）；get_subpois=true 返回子地点（出入口/停车场）。\n" +
            "返回的 id 可传给 map_pro_detail 查详情；name 可直接作为 map_pro_route / map_pro_navigate 的 from/to。",
        JSONObject()
            .put("keyword", prop("string", "必填：搜索关键词，单个词，最多 96 字节，如“加油站”“海底捞”“福州站”“酒店”"))
            .put("city", prop("string", "可选：城市名、省份名（如“黑龙江”）或 adcode，做范围 region(city,auto_extend)，或给 location 的地点名做解析参考"))
            .put("location", prop("string", "可选：周边搜索中心，\"here\"=当前位置 / \"lat,lng\" / 地点名。给了就按它周边 radius 米内搜"))
            .put("radius", prop("integer", "可选：周边半径（米），10~1000，默认 1000；只有 location 时才生效"))
            .put("auto_extend", prop("integer", "可选：0=不自动扩大范围，1=无结果自动扩大（默认，依次 1km/2km/5km 直到全城），2=仅当前区县（region 边界下）"))
            .put("rectangle", prop("string", "可选：矩形范围 \"lat1,lng1,lat2,lng2\"（左下角纬度,经度,右上角纬度,经度），优先级最高"))
            .put("filter", prop("string", "可选：筛选条件。指定分类 category=分类名1,分类名2；排除分类 category<>分类名；筛选有电话 tel<>null"))
            .put("orderby", prop("string", "可选：\"_distance\"=按距离从近到远；留空=综合排序"))
            .put("page_size", prop("integer", "可选：每页条数 1~20，默认 10"))
            .put("page_index", prop("integer", "可选：页码，从 1 开始，默认 1"))
            .put("get_subpois", prop("boolean", "可选：true 返回子地点（出入口、停车场等），默认 false")),
        listOf("keyword")
    )

    private fun proSuggestTool(): JSONObject = fn(
        "map_pro_suggest",
        "腾讯地图·关键词输入提示（/ws/place/v1/suggestion，详细版）。给一段不完整/模糊的地名（如“北京大”→ 北京大学、“海底”→ 海底捞…），返回补全后的候选地点（含 id、名称、地址、坐标、分类、距离）。适合：用户输入的地名可能写错/写一半、需要确认准确名称时先补全，再拿返回的 id 去 map_pro_detail 或 name 去 map_pro_route。\n" +
            "region 限制城市范围，region_fix=true 只返回该城市的结果；location 会优先返回附近候选（可传 \"here\" 或地点名/坐标）；policy=1 收/寄地址场景（提高小区/楼宇排序），10=网约车起点，11=网约车终点；get_ad=true 返回行政区划结果。",
        JSONObject()
            .put("keyword", prop("string", "必填：用户输入的关键词/不完整地名"))
            .put("region", prop("string", "可选：城市名（如“北京”“福州”），限制在该城市内提示"))
            .put("region_fix", prop("boolean", "可选：true=严格只返回 region 城市内的结果，默认 false"))
            .put("location", prop("string", "可选：位置参考（\"here\" / \"lat,lng\" / 地点名），搜索类别词时优先返回附近地点，并返回 distance_m"))
            .put("policy", prop("string", "可选：0 常规（默认）｜1 收货地址/上门服务（提高小区楼宇排序）｜10 网约车起点｜11 网约车终点"))
            .put("filter", prop("string", "可选：分类过滤，如 \"category=大学,中学\"（最多 5 个分类）"))
            .put("get_subpois", prop("boolean", "可选：true 返回子地点，默认 false"))
            .put("get_ad", prop("boolean", "可选：true 同时返回行政区划结果，默认 false"))
            .put("page_size", prop("integer", "可选：每页条数 1~20"))
            .put("page_index", prop("integer", "可选：页码，从 1 开始")),
        listOf("keyword")
    )

    private fun proDetailTool(): JSONObject = fn(
        "map_pro_detail",
        "腾讯地图·POI 详情（/ws/place/v1/detail，详细版）。用 POI ID 查地点的基础详情：名称、地址、电话、分类、坐标（GCJ-02）、行政区划（adcode/省/市/区）。id 必须来自 map_pro_search / map_pro_suggest / map_pro_explore 的返回，支持一次最多 10 个 id（英文逗号分隔）。",
        JSONObject()
            .put("id", prop("string", "必填：POI ID（一个或多个，英文逗号分隔，最多 10 个），从搜索结果里的 id 原样复制")),
        listOf("id")
    )

    private fun proExploreTool(): JSONObject = fn(
        "map_pro_explore",
        "腾讯地图·周边推荐（/ws/place/v1/explore 或 /ws/place/v1/here，详细版）。不用关键词，给一个中心点，返回周边热门地点（explore，适合“这附近有什么好吃的/逛的/住的”）或侧重地标+主要道路+近距离 POI 描述当前位置（here，适合“我在哪、周围是什么地方”）。\n" +
            "必须给 location（\"here\"｜\"lat,lng\"｜地点名）；radius 200~1000 米（默认 1000）；policy：explore 下 1=地点签到热门优先（默认），2=位置共享场景（含公交站/公厕等小点）；filter 可按分类筛选（如 \"category=美食\"）；orderby=\"_distance\" 按距离排序；short_address=true 返回短地址；page_size 最大 20。",
        JSONObject()
            .put("api", prop("string", "可选：explore（默认，周边热门推荐）｜here（地标+道路+近处 POI，侧重描述当前位置）"))
            .put("location", prop("string", "必填：中心点，\"here\"=当前位置 / \"lat,lng\" / 地点名"))
            .put("radius", prop("integer", "可选：半径（米），200~1000，默认 1000"))
            .put("policy", prop("string", "可选：explore 下 1=签到热门优先（默认）｜2=位置共享场景；here 下按接口默认"))
            .put("filter", prop("string", "可选：分类筛选，如 \"category=美食\"（最多 5 个分类）"))
            .put("orderby", prop("string", "可选：\"_distance\"=按距离从近到远；留空=综合推荐"))
            .put("short_address", prop("boolean", "可选：true 返回不含省市区的短地址"))
            .put("page_size", prop("integer", "可选：每页条数 1~20，默认 10"))
            .put("page_index", prop("integer", "可选：页码，从 1 开始")),
        listOf("location")
    )

    private fun proGeocodeTool(): JSONObject = fn(
        "map_pro_geocode",
        "腾讯地图·地址解析（/ws/geocoder/v1/?address=，详细版）。把结构化文字地址解析成经纬度（GCJ-02）和结构化行政区划：title、location(lat,lng)、省/市/区/街道/门牌、adcode、level、reliability、deviation（米）、similarity。\n" +
            "建议 address 写全（含城市名），并传 region 指定城市提高准确率；policy=1 宽松策略允许地址缺城市。level：1 城市 / 2 区县 / 3 乡镇 / 7 道路 / 9 门址 / 10 小区大厦 / 11 POI；reliability≥7 较准确；deviation 大说明地址不够精确，建议改用 map_pro_search 搜地名。返回的 lat,lng 可直接给路线/天气/逆地址工具。",
        JSONObject()
            .put("address", prop("string", "必填：地址文字，尽量写全（市+区+路+门牌号），如“北京市海淀区中关村大街1号”"))
            .put("region", prop("string", "可选：城市名（如“北京”“福州”），提高解析准确率"))
            .put("policy", prop("string", "可选：\"0\" 标准（默认，地址需含城市）｜\"1\" 宽松（允许地址缺城市）")),
        listOf("address")
    )

    private fun proRegeocodeTool(): JSONObject = fn(
        "map_pro_regeocode",
        "腾讯地图·逆地址解析（/ws/geocoder/v1/?location=，详细版）。坐标 → 地址：标准地址 address、推荐描述 recommend/rough/standard_address、省市区街道、adcode/city_code、address_reference（知名区域/商圈/乡镇/地标/道路/路口），以及附近 POI 列表（get_poi=true 时，含 id/名称/地址/分类/距离/方位）。\n" +
            "location 填 \"here\" 表示当前位置（有定位权限走手机定位，否则退到 IP 定位——来源见 position_source，IP 定位只到城市，回答要说明）。poi_options 可调：radius（1~5000 米，默认 1000）、policy（1 地标+道路+近处 POI 默认｜2 到家场景精确到楼栋｜3 出行场景过滤不易到达｜4 社交签到｜5 位置共享）、page_size（默认 10）、orderby=\"_distance\"、short_address=true 返回短地址。",
        JSONObject()
            .put("location", prop("string", "必填：\"here\"=当前位置，或 \"lat,lng\"（纬度在前，GCJ-02）"))
            .put("get_poi", prop("boolean", "可选：是否返回附近 POI 列表，默认 true"))
            .put("radius", prop("integer", "可选：POI 搜索半径（米），1~5000，默认 1000"))
            .put("policy", prop("string", "可选：场景策略 1 地标+道路+近处POI（默认）｜2 到家（精确到楼栋）｜3 出行｜4 社交签到｜5 位置共享"))
            .put("page_size", prop("integer", "可选：返回 POI 条数 1~20，默认 10"))
            .put("orderby", prop("string", "可选：\"_distance\"=按距离排序（默认）"))
            .put("short_address", prop("boolean", "可选：true 返回不含省市区的短地址")),
        listOf("location")
    )

    private fun proRouteTool(): JSONObject = fn(
        "map_pro_route",
        "腾讯地图·路线规划（/ws/direction/v1/{mode}/，详细版）。返回距离（米）、耗时（分钟）、多方案（驾车最多 3 条）、分步导航指令/路段距离/动作；驾车含收费、红绿灯数、限行、打车估价；公交含换乘明细（线路、上/下车站、站数、方向、票价、首末班时间）、方案摘要和总步行距离。\n" +
            "mode：driving 驾车（默认）｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交地铁。from/to 必填，可写 \"here\"（当前位置）、\"lat,lng\" 或 地点名/地址（自动解析坐标）。\n" +
            "驾车专属：waypoints（途经点，多个英文分号隔开，最多 30 个＝腾讯接口上限，超出只取前 30 个）；policy 可组合：策略 LEAST_TIME 时间短（默认）/PICKUP 网约车接驾/TRIP 网约车送驾 + 偏好 REAL_TRAFFIC 实时路况 / LEAST_FEE 少收费 / HIGHWAY_FIRST 高速优先 / AVOID_HIGHWAY 不走高速 / HIGHROAD_FIRST 大路优先；plate_number 车牌（限行避让）；cartype=\"1\" 新能源；departure_time 出发时间（Unix 秒或 \"yyyy-MM-dd HH:mm\"，未来路线规划）；waypoint_order=true 自动优化途经点顺序；avoid_polygons 避让区域。\n" +
            "公交专属：policy 可组合 LEAST_TIME / LEAST_TRANSFER 少换乘 / LEAST_WALKING 少步行 / RECOMMEND 推荐 + NO_SUBWAY 不坐地铁 / ONLY_SUBWAY / SUBWAY_FIRST；departure_time 出发时间；route_types 方案类型 DEFAULT,ONLY_WALKING,ONLY_BICYCLING,BICYCLING_TRANSIT。",
        JSONObject()
            .put("mode", prop("string", "必填：driving 驾车｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交地铁"))
            .put("from", prop("string", "必填：起点，\"here\" / \"lat,lng\" / 地点名或地址"))
            .put("to", prop("string", "必填：终点，\"here\" / \"lat,lng\" / 地点名或地址"))
            .put("city", prop("string", "可选：起终点所在城市，地点名解析不准时填"))
            .put("waypoints", prop("string", "可选：途经点，仅驾车；多个用英文分号隔开（如“东街口;福州站”），最多 30 个（腾讯接口上限），超出只取前 30 个"))
            .put("policy", prop("string", "可选：路线偏好，逗号组合。驾车：LEAST_TIME/PICKUP/TRIP + REAL_TRAFFIC/LEAST_FEE/HIGHWAY_FIRST/AVOID_HIGHWAY/HIGHROAD_FIRST；公交：LEAST_TIME/LEAST_TRANSFER/LEAST_WALKING/RECOMMEND + NO_SUBWAY/ONLY_SUBWAY/SUBWAY_FIRST"))
            .put("plate_number", prop("string", "可选：仅驾车。车牌号（如“闽A12345”），用于限行避让"))
            .put("cartype", prop("string", "可选：仅驾车。\"0\" 普通汽车（默认）｜\"1\" 新能源"))
            .put("departure_time", prop("string", "可选：驾车/公交。出发时间，Unix 秒时间戳或 \"yyyy-MM-dd HH:mm\"；不填=现在"))
            .put("waypoint_order", prop("boolean", "可选：仅驾车。true=自动优化途经点顺序（总路程最短）"))
            .put("route_types", prop("string", "可选：仅公交。方案类型逗号组合：DEFAULT / ONLY_WALKING / ONLY_BICYCLING / BICYCLING_TRANSIT"))
            .put("avoid_polygons", prop("string", "可选：仅驾车。避让区域，格式 \"lat,lng;lat,lng|lat,lng;lat,lng\"（最多 32 个）")),
        listOf("mode", "from", "to")
    )

    private fun proDistanceTool(): JSONObject = fn(
        "map_pro_distance",
        "腾讯地图·距离矩阵（/ws/distance/v1/matrix，详细版）。一次计算 多个起点 × 多个终点 的距离和耗时（路面距离，非直线）。\n" +
            "from / to 都是一个或多个点，多个用英文分号隔开（也接受字符串数组）；每个点可写 \"here\"、\"lat,lng\" 或地点名。点太多会截断到 10×10 以内（接口上限：一对多 ≤200、多对多乘积 ≤625）。\n" +
            "mode：driving 驾车（默认，结合实时路况）｜walking 步行｜bicycling 骑行｜ebicycling 电动车｜straight 直线距离；policy 仅驾车：PICKUP/TRIP（网约车）；get_toll=true 返回驾车高速费。返回 matrix[i].targets[j]（distance_m 米、distance_km、duration_min 分钟、toll_yuan）。",
        JSONObject()
            .put("from", prop("string", "必填：起点，一个或多个，多个用英文分号隔开，如 \"here\" 或 \"福州站;东街口\"（也接受字符串数组）"))
            .put("to", prop("string", "必填：终点，一个或多个，多个用英文分号隔开，如 \"福州站;东街口;福州大学旗山校区\"（也接受字符串数组）"))
            .put("mode", prop("string", "可选：driving 驾车（默认）｜walking 步行｜bicycling 骑行｜ebicycling 电动车｜straight 直线距离"))
            .put("policy", prop("string", "可选：仅驾车：PICKUP 网约车接驾｜TRIP 网约车送驾"))
            .put("get_toll", prop("boolean", "可选：仅驾车。true 返回预估高速过路费"))
            .put("city", prop("string", "可选：地名所在城市，解析不准时填")),
        listOf("from", "to")
    )

    private fun proDistrictTool(): JSONObject = fn(
        "map_pro_district",
        "腾讯地图·行政区划（/ws/district/v1/search + getchildren，详细版）。按地名或 adcode 查行政区划：返回匹配列表（全称、adcode、level、中心坐标、完整区划地址），并列出最匹配区划的下级区划（某个市有哪些区县、某个区有哪些街道/乡镇）。level：1 省 / 2 市 / 3 区县 / 4 街道乡镇。直接给 id（6 位 adcode）可跳过搜索直接列下级。adcode 可用于天气查询和搜索的城市限定。",
        JSONObject()
            .put("keyword", prop("string", "可选（与 id 二选一）：地名，如“福州”“台江区”“鼓楼区”"))
            .put("id", prop("string", "可选（与 keyword 二选一）：6 位 adcode，如 \"350000\"，直接查它的下级区划"))
            .put("children", prop("boolean", "可选：是否列出最匹配区划的下级区划，默认 true")),
        emptyList()
    )

    private fun proWeatherTool(): JSONObject = fn(
        "map_pro_weather",
        "腾讯地图·天气查询（/ws/weather/v1/，详细版）。\n" +
            "type：now 实况（默认，当前天气/温度/风向风力/湿度/气压/空气质量/预警）；future 未来天气预报（默认当天+3天，days>4 时扩展到当天+6天；含白天/夜间天气、温度、风向风力、湿度、生活指数、空气质量）；hours 未来 24 小时逐小时预报。\n" +
            "location：城市/区县名（如“福州”“朝阳区”）、6 位 adcode、\"here\"（当前位置）、\"lat,lng\"；不填默认当前位置。城市名会先走行政区划接口拿 adcode。\n" +
            "added_fields 逗号组合：alarm 预警（仅 now 有效）、index 生活指数（仅 future 有效）、air 空气质量；默认 now=\"alarm,air\"、future=\"index,air\"、hours=\"air\"；传 \"none\" 不要附加字段。",
        JSONObject()
            .put("location", prop("string", "可选：城市/区县名、adcode、\"here\" 或 \"lat,lng\"；不填=当前位置"))
            .put("type", prop("string", "可选：now 实况（默认）｜future 未来几天预报｜hours 未来24小时逐小时"))
            .put("days", prop("integer", "可选：仅 future。预报天数 1~7，默认 4（1~4 返回当天+3天，5~7 返回当天+6天）"))
            .put("added_fields", prop("string", "可选：附加字段，逗号分隔：alarm 预警（仅 now）｜index 生活指数（仅 future）｜air 空气质量；\"none\" 表示都不要")),
        emptyList()
    )

    private fun proIpTool(): JSONObject = fn(
        "map_pro_ip",
        "腾讯地图·IP 定位（/ws/location/v1/ip，详细版）。根据公网 IP 获取所在地（国家/省/市/区、adcode、中心坐标），精度只到城市级，坐标是当地行政中心位置，不代表设备真实位置。不传 ip 时用本机网络出口 IP；也可传指定公网 IP 查归属地。",
        JSONObject()
            .put("ip", prop("string", "可选：要查询的公网 IP（如 114.242.249.146）；不填=当前设备的网络出口 IP")),
        emptyList()
    )

    private fun proTranslateTool(): JSONObject = fn(
        "map_pro_translate",
        "腾讯地图·坐标转换（/ws/coord/v1/translate，详细版）。把其他坐标系批量转成腾讯坐标（GCJ-02）：from=gps（WGS-84，最常用）｜baidu（BD-09）｜sogou｜mapbar｜sogou_mc。locations 格式 \"lat1,lng1;lat2,lng2\"（最多 100 个，总长 ≤2048 字符）。注意：只支持转入腾讯坐标，不支持反向转出；返回顺序与输入一致。",
        JSONObject()
            .put("locations", prop("string", "必填：要转换的坐标串，格式 \"lat1,lng1;lat2,lng2\"（纬度在前）"))
            .put("from", prop("string", "必填：源坐标系：gps（WGS-84）｜baidu（BD-09）｜sogou｜mapbar｜sogou_mc（也可直接填 type 数字 1/2/3/4/6）")),
        listOf("locations", "from")
    )

    private fun proNavigateTool(): JSONObject = fn(
        "map_pro_navigate",
        "腾讯地图·调起手机地图 App 开始导航（详细版）。会切到高德/腾讯/百度地图并显示到终点的路线。仅当用户明确要“导航/带我去/打开地图导航”时用；只是问怎么走、多远、多久，用 map_pro_route。\n" +
            "to 必填（地点名 / \"lat,lng\"，自动解析坐标）；from 不填=当前定位出发；mode：driving 驾车（默认）｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交；app：amap 高德（默认）｜qq 腾讯地图｜baidu 百度地图。调用后手机会跳走：成功后告诉用户“已在 XX 地图打开，导航到 XX”，不要重复调用；失败就照实说，建议换 app 或用 map_pro_route。",
        JSONObject()
            .put("to", prop("string", "必填：导航终点，地点名或 \"lat,lng\" 坐标"))
            .put("from", prop("string", "可选：起点，不填=当前位置"))
            .put("mode", prop("string", "可选：driving 驾车（默认）｜walking 步行｜ebicycling 电动车｜bicycling 骑行｜transit 公交"))
            .put("app", prop("string", "可选：amap 高德地图（默认）｜qq 腾讯地图｜baidu 百度地图"))
            .put("city", prop("string", "可选：地点所在城市，解析终点不准时填")),
        listOf("to")
    )

    private fun proTravelRangeTool(): JSONObject = fn(
        "map_pro_travel_range",
        "腾讯地图·等时/等距可达圈（/ws/travel_range/v2，POST，详细版）。从一个起点出发，按指定时间或距离算出“能到达的范围”（可达圈多边形），适合回答“从XX出发开车 15 分钟能到哪 / 步行 1 公里范围多大 / XX 的 30 分钟生活圈”。\n" +
            "⚠【谨慎调用·高级付费服务，是否免费不确定】仅当用户明确要求“可达圈 / 等时圈 / 等距圈 / 多久能到哪 / XX 分钟生活圈”这类查询时才调用；不要为了补充回答、顺手或主动展示而调用。\n" +
            "location 必填（\"here\"｜\"lat,lng\"｜地点名）；mode：driving 驾车（默认）｜walking 步行｜bicycling 骑行｜ebicycling 电动车｜transit 公交；distance（路面距离，米，50~30000）与 duration（耗时，分钟，10~60）二选一；day_type：0 工作日（默认）｜1 节假日（只对驾车、公交有效）。\n" +
            "返回可达圈多边形（Polygon/MultiPolygon，已转成 lat,lng 坐标串并按等间隔抽稀，另附每个轮廓的真实点数 points_total 和外接矩形 bbox）；rings[i].polygon 可直接填给 map_pro_static 画图。属于高级付费服务，Key 需开通。",
        JSONObject()
            .put("location", prop("string", "必填：出发点，\"here\"=当前位置 / \"lat,lng\" / 地点名"))
            .put("mode", prop("string", "可选：driving 驾车（默认）｜walking 步行｜bicycling 骑行｜ebicycling 电动车｜transit 公交"))
            .put("distance", prop("integer", "可选（与 duration 二选一）：路面距离（米），50~30000"))
            .put("duration", prop("integer", "可选（与 distance 二选一）：耗时（分钟），10~60"))
            .put("day_type", prop("integer", "可选：0 工作日（默认）｜1 节假日（只对驾车、公交有效）"))
            .put("city", prop("string", "可选：地点名解析不准时填城市")),
        listOf("location")
    )

    private fun proAlongbyTool(): JSONObject = fn(
        "map_pro_alongby",
        "腾讯地图·沿途搜索（/ws/place/v1/alongby，详细版）。沿一条路线两侧约 500 米范围内找地点（加油站、充电站、服务区、厕所、停车场、便利店、购物、银行ATM、汽车维修、加气站、中石油、中石化，或自定义关键词）——适合“从A开车去B，路上哪有加油站/服务区/厕所”。\n" +
            "⚠【谨慎调用·高级付费服务，是否免费不确定】仅当用户明确要求“路上/沿途/顺路找 XX”这类沿途搜索时才调用；普通“A 到 B 怎么走”用 map_pro_route，普通“附近哪有 XX”用 map_pro_search，需要搜周边时不要用本工具。\n" +
            "两种给路线的方式：①直接给 polyline（路线坐标串 \"lat,lng;lat,lng;…\"，或 \"lat,lng,lat,lng,…\"，也可传字符串数组）；②给 from + to（可选 waypoints 驾车途经点），工具会先规划驾车路线再沿途搜。坐标点太多会自动抽稀（接口约 350 点上限、URL ≤8KB）。\n" +
            "返回 POI 列表（id、名称、地址、坐标、距离、电话、分类、行政区划）。属于高级付费服务，Key 需开通。",
        JSONObject()
            .put("keyword", prop("string", "必填：搜什么。常用分类：加油站、充电站、服务区、厕所、停车场、便利店、购物、银行ATM、汽车维修、加气站、中石油、中石化"))
            .put("polyline", prop("string", "可选（与 from+to 二选一）：路线坐标串 \"lat,lng;lat,lng;…\" 或 \"lat,lng,lat,lng,…\"，也可传 [\"lat,lng\",…] 数组"))
            .put("from", prop("string", "可选（与 polyline 二选一）：起点，\"here\" / \"lat,lng\" / 地点名"))
            .put("to", prop("string", "可选（与 polyline 二选一）：终点，\"here\" / \"lat,lng\" / 地点名"))
            .put("waypoints", prop("string", "可选：驾车途经点，多个用英文分号隔开（如“东街口;福州站”）"))
            .put("city", prop("string", "可选：起终点所在城市，解析不准时填")),
        listOf("keyword")
    )

    private fun proSearchPolygonTool(): JSONObject = fn(
        "map_pro_search_polygon",
        "腾讯地图·多边形检索（/ws/place/v1/search_by_polygon，详细版）。在一个自定义多边形区域内按关键词搜地点：适合“这个多边形范围里有哪些酒店/便利店”。\n" +
            "polygon 必填：多边形顶点坐标串 \"lat,lng;lat,lng;…\"（至少 3 个顶点，顺/逆时针都行，首尾点不用重复；支持凸/凹多边形、不能自相交，面积 <30 平方公里，不跨城市）。keyword 必填（单个词，≤96 字节）。filter 可分类筛选（如 \"category=美食\"、\"category<>商务楼宇\"）；page_size 1~20；page_index 从 1 开始（最多 200 条）。\n" +
            "返回 count 与 POI 列表（id、名称、地址、坐标、距离、电话、分类、行政区划）。",
        JSONObject()
            .put("polygon", prop("string", "必填：多边形顶点坐标串 \"lat,lng;lat,lng;lat,lng\"（≥3 个点，纬经度用英文逗号、点之间用英文分号；也可传 [\"lat,lng\",…] 数组）"))
            .put("keyword", prop("string", "必填：搜索关键词，单个词，最多 96 字节，如“酒店”“加油站”“便利店”"))
            .put("filter", prop("string", "可选：分类筛选，category=分类名1,分类名2 或 category<>排除分类（最多 5 个）"))
            .put("page_size", prop("integer", "可选：每页条数 1~20，默认 10"))
            .put("page_index", prop("integer", "可选：页码，从 1 开始，默认 1")),
        listOf("polygon", "keyword")
    )

    private fun proAoiTool(): JSONObject = fn(
        "map_pro_aoi",
        "腾讯地图·AOI 边界查询（/ws/place/v1/aoi，详细版）。用 POI ID 查这个兴趣区域（公园、大厦、小区、学校、商场……）的轮廓边界点串。\n" +
            "⚠【谨慎调用·高级付费服务，是否免费不确定】仅当用户明确要求“轮廓 / 边界 / 形状 / 占地范围 / 把某地圈出来”时才调用；普通查地点信息用 map_pro_search 或 map_pro_detail，不要主动调用本工具。\n" +
            "id 必填，来自 map_pro_search / map_pro_suggest / map_pro_explore 的返回。返回 POI 信息（名称、地址、电话、分类、坐标、行政区划）和轮廓 outlines（一个对象可能有多个不相连的闭合轮廓，已转成 lat,lng 坐标串并简化，另附点数与 bbox）。outlines[i].polygon 可直接传给 map_pro_static 的 polygons 画出来，也可给 map_pro_search_polygon 在轮廓内搜地点。属于高级付费服务，Key 需开通；没有轮廓数据时返回 has_polygon=false。",
        JSONObject()
            .put("id", prop("string", "必填：POI ID，从 map_pro_search / map_pro_suggest / map_pro_explore 的返回里原样复制")),
        listOf("id")
    )

    private fun proDangerTool(): JSONObject = fn(
        "map_pro_danger",
        "腾讯地图·危险地点查询（/ws/dangerous_place/v1，详细版）。查指定位置周边 1~3000 米内存在的潜在危险地点/区域（水系、加油站、加气站等约 10 类场所），返回名称、坐标、距离、行政区划，最多约 10 条。适合“这附近有没有河/加油站等危险源、住的地方周边安全吗”。\n" +
            "⚠【谨慎调用·付费功能，是否免费不确定】仅当用户明确要求查“危险地点 / 危险源 / 附近有没有河或加油站等安全隐患”时才调用；不要主动推荐或顺手调用。\n" +
            "location 必填（\"here\"｜\"lat,lng\"｜地点名）；radius 搜索半径（米），1~3000，默认 1000。属于付费功能，需要在腾讯位置服务申请开通，未开通时接口会报权限/status 错误。",
        JSONObject()
            .put("location", prop("string", "必填：搜索中心，\"here\"=当前位置 / \"lat,lng\" / 地点名"))
            .put("radius", prop("integer", "可选：搜索半径（米），1~3000，默认 1000"))
            .put("city", prop("string", "可选：地点名解析不准时填城市")),
        listOf("location")
    )

    private fun proFutureEtaTool(): JSONObject = fn(
        "map_pro_future_eta",
        "腾讯地图·未来驾车 ETA（/ws/traffic_status/future_eta，详细版）。算出“从A开车到B，未来若干个出发时刻分别要多久”——一次最多 12 个未来时间点。适合“我 18:00 出发堵不堵 / 晚点走会不会快一些”。\n" +
            "⚠【谨慎调用·高级付费服务，是否免费不确定】仅当用户明确要求“未来某时刻出发要多久 / 晚点走会不会快点 / 未来路况预判”时才调用；普通“从 A 到 B 多久”用 map_pro_route，不要主动调用本工具。\n" +
            "from/to 必填（\"here\"｜\"lat,lng\"｜地点名；工具会先调驾车路线规划拿 route_id 并缓存，再查未来 ETA）。departure_times：出发时间列表，最多 12 个，可写 Unix 秒时间戳或 \"yyyy-MM-dd HH:mm\" / \"yyyy-MM-dd HH:mm:ss\"，多个用英文逗号隔开或传数组；建议各时间点间隔 ≥10 分钟；不填=从现在起每 30 分钟一个、共 6 个。\n" +
            "返回每个出发时刻的出发时间 depart_at、预估耗时 duration_min（分钟）和预计到达 eta_at。属于高级付费服务，Key 需开通。",
        JSONObject()
            .put("from", prop("string", "必填：起点，\"here\" / \"lat,lng\" / 地点名"))
            .put("to", prop("string", "必填：终点，\"here\" / \"lat,lng\" / 地点名"))
            .put("departure_times", prop("string", "可选：未来出发时间列表（最多 12 个），Unix 秒或 \"yyyy-MM-dd HH:mm\"，英文逗号隔开或数组；不填=现在起每 30 分钟一个共 6 个"))
            .put("city", prop("string", "可选：起终点所在城市，解析不准时填")),
        listOf("from", "to")
    )

    private fun proTrafficStatusTool(): JSONObject = fn(
        "map_pro_traffic_status",
        "腾讯地图·动态交通·轨迹路况（POST /ws/traffic_status，详细版）。查一条轨迹所经过道路的实时路况或 3 个月内某时刻的历史路况：分段返回道路名称、道路类型、当前路况速度、拥堵评价（0 畅行 / 1 缓行 / 2 拥堵 / 3 极度拥堵 / 4 无路况）和该段经纬度点数。\n" +
            "⚠【谨慎调用·需商务开通，是否免费不确定】仅当用户明确要求“查路况 / 这条路堵不堵 / 某条轨迹的实时或历史路况”时才调用；不要主动调用或用它给普通路线规划“补充路况”。\n" +
            "路线二选一：①track（轨迹点串，\"lat,lng\" 或 \"lat,lng,时间戳\"，多个用英文分号隔开，也可传 [[lat,lng,time],…] 数组；单次不超过 300 个点，建议 ≥50 个点）；②from + to（会先规划驾车路线取路线点串）。mode：realtime 实时路况（默认）｜history 历史路况（需 timestamp，Unix 秒或 \"yyyy-MM-dd HH:mm\"，支持 3 个月内）。\n" +
            "返回 data 分段数组。该接口需要联系腾讯位置服务商务开通权限。",
        JSONObject()
            .put("track", prop("string", "可选（与 from+to 二选一）：轨迹点串 \"lat,lng\" 或 \"lat,lng,时间戳\"，多个用英文分号隔开"))
            .put("from", prop("string", "可选（与 track 二选一）：起点，\"here\" / \"lat,lng\" / 地点名"))
            .put("to", prop("string", "可选（与 track 二选一）：终点，\"here\" / \"lat,lng\" / 地点名"))
            .put("mode", prop("string", "可选：realtime 实时路况（默认）｜history 历史路况（需 timestamp）"))
            .put("timestamp", prop("string", "可选：仅 history。查询历史时刻，Unix 秒或 \"yyyy-MM-dd HH:mm\"（3 个月内）"))
            .put("city", prop("string", "可选：起终点所在城市，解析不准时填")),
        emptyList()
    )

    private fun proStaticTool(): JSONObject = fn(
        "map_pro_static",
        "腾讯地图·静态图（/ws/staticmap/v2，详细版）。服务端直接生成一张地图图片（不用打开地图 App、不用地图 SDK），可标中心点/缩放、卫星图、标注点 markers、路线 path、多边形 polygons、文字 labels，生成后在聊天里直接显示这张图片。\n" +
            "适合：用户说“画张地图看看 / 帮我把位置标在地图上 / 把这条路线画出来 / 把这个范围画出来→发张图”。\n" +
            "参数：center（\"here\"｜\"lat,lng\"｜地点名；给了 markers/path/polygons 时可不填，会自动框住这些要素）与 zoom（4~18，默认 13）；size 图片尺寸 \"宽*高\"（宽 50~1680、高 50~1200，默认 \"600*400\"；scale=2 时建议 ≤\"900*900\"）；scale=1 普清 / 2 高清（默认 2）；maptype=roadmap 普通路网（默认）/ satellite 卫星 / hybrid 卫星叠加路网。\n" +
            "markers：标注点，字符串（如 \"label:A|color:red|lat,lng|lat,lng\"）或对象数组 [{lat,lng,label:\"A\",color:\"red\",size:\"mid\"}]；color：blue/red/green/yellow/purple/orange/brown/black/gray/white；size：large/mid/small/tiny；label：单个数字/大写字母/一个汉字；总数 ≤50。\n" +
            "path：路线，字符串（\"color:0xff0000|weight:5|lat,lng|lat,lng|…\"）或点串数组；最多 800 个点、256 条；也可给 from + to 让工具先规划驾车路线再画（长路线自动压缩坐标）。polygons：多边形，字符串（\"border-color:0xff0000|border-width:2|fillcolor:0x0000ff33|lat,lng|lat,lng|…\"）或顶点串数组；最多 50 个、每个 3~256 点；可直接用 map_pro_travel_range / map_pro_aoi 返回的 polygon。",
        JSONObject()
            .put("center", prop("string", "可选：地图中心，\"here\" / \"lat,lng\" / 地点名；有 markers/path/polygons 时可不填"))
            .put("zoom", prop("integer", "可选：缩放级别 4~18，默认 13（satellite/hybrid 最大 17）"))
            .put("size", prop("string", "可选：图片尺寸 \"宽*高\"，宽 50~1680、高 50~1200，默认 \"600*400\"；scale=2 时建议 ≤\"900*900\""))
            .put("scale", prop("integer", "可选：1 普清｜2 高清（默认 2）"))
            .put("maptype", prop("string", "可选：roadmap 普通路网（默认）｜satellite 卫星｜hybrid 卫星叠加路网"))
            .put("markers", prop("string", "可选：标注点。字符串 \"label:A|color:red|lat,lng|lat,lng…\" 或对象数组 [{lat,lng,label,color,size}]；总数 ≤50"))
            .put("path", prop("string", "可选：路线。字符串 \"color:0xff0000|weight:5|lat,lng|lat,lng…\"，也可直接传 [\"lat,lng\",…] 点串；或用 from+to 自动画驾车路线"))
            .put("from", prop("string", "可选（配合 to，代替 path）：路线起点，\"here\" / \"lat,lng\" / 地点名"))
            .put("to", prop("string", "可选（配合 from，代替 path）：路线终点，\"here\" / \"lat,lng\" / 地点名"))
            .put("polygons", prop("string", "可选：多边形。字符串 \"border-color:0x…|border-width:2|fillcolor:0x…|lat,lng|lat,lng…\"，也可传 [\"lat,lng\",…] 顶点串或 map_pro_travel_range/map_pro_aoi 的 polygon 字段"))
            .put("labels", prop("string", "可选：文字标注。字符串 \"size:14|color:0x000000|bgcolor:0xffffff|文字|lat,lng|…\"（最多 30 组）"))
            .put("city", prop("string", "可选：center/from/to 是地点名时，解析不准可填城市")),
        emptyList()
    )

    // ---------------- 统一入口 ----------------

    fun execute(name: String, arguments: String): String {
        return try {
            require(arguments.length <= 8000) { "参数过长" }
            val ctx = Store.appContext ?: return err("应用未就绪，无法使用地图技能。")
            val key = Store.config.mapApiKey.trim()
            if (key.isEmpty()) {
                return err("还没配置腾讯位置服务 API Key：请到「设置 → 全局设置 → 地图」里填写" +
                    "（在 lbs.qq.com 控制台创建 Key，并在 Key 设置里勾选 WebServiceAPI）。")
            }
            val args = if (arguments.isBlank()) JSONObject() else JSONObject(arguments)
            when (name) {
                "map_search" -> doSearch(args, ctx, key)
                "map_geocode" -> doGeocode(args, key)
                "map_regeocode" -> doRegeocode(args, ctx, key)
                "map_route" -> doRoute(args, ctx, key)
                "map_navigate" -> doNavigate(args, ctx, key)
                "map_weather" -> doWeather(args, ctx, key)
                "map_distance" -> doDistance(args, ctx, key)
                "map_district" -> doDistrict(args, key)
                else -> err("未知地图工具 $name")
            }
        } catch (e: IllegalArgumentException) {
            err(e.message ?: "参数无效")
        } catch (e: Exception) {
            err("地图技能执行失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** 详细版（map_pro_*）统一入口：校验 Key 后分发；与精简版共用 Key 和全部底层逻辑。 */
    fun executePro(name: String, arguments: String): String {
        return try {
            require(arguments.length <= 8000) { "参数过长" }
            val ctx = Store.appContext ?: return err("应用未就绪，无法使用地图技能。")
            val key = Store.config.mapApiKey.trim()
            if (key.isEmpty()) {
                return err("还没配置腾讯位置服务 API Key：请到「设置 → 全局设置 → 地图」里填写" +
                    "（在 lbs.qq.com 控制台创建 Key，并在 Key 设置里勾选 WebServiceAPI）。")
            }
            val args = if (arguments.isBlank()) JSONObject() else JSONObject(arguments)
            when (name) {
                "map_pro_search" -> proDoSearch(args, ctx, key)
                "map_pro_suggest" -> proDoSuggestion(args, ctx, key)
                "map_pro_detail" -> proDoDetail(args, key)
                "map_pro_explore" -> proDoExplore(args, ctx, key)
                "map_pro_geocode" -> proDoGeocode(args, key)
                "map_pro_regeocode" -> proDoRegeocode(args, ctx, key)
                "map_pro_route" -> proDoRoute(args, ctx, key)
                "map_pro_distance" -> proDoDistance(args, ctx, key)
                "map_pro_district" -> proDoDistrict(args, key)
                "map_pro_weather" -> proDoWeather(args, ctx, key)
                "map_pro_ip" -> proDoIp(args, key)
                "map_pro_translate" -> proDoTranslate(args, key)
                "map_pro_navigate" -> doNavigate(args, ctx, key)
                "map_pro_travel_range" -> proDoTravelRange(args, ctx, key)
                "map_pro_alongby" -> proDoAlongby(args, ctx, key)
                "map_pro_search_polygon" -> proDoSearchPolygon(args, key)
                "map_pro_aoi" -> proDoAoi(args, key)
                "map_pro_danger" -> proDoDanger(args, ctx, key)
                "map_pro_future_eta" -> proDoFutureEta(args, ctx, key)
                "map_pro_traffic_status" -> proDoTrafficStatus(args, ctx, key)
                "map_pro_static" -> proDoStatic(args, ctx, key)
                else -> err("未知地图工具 $name")
            }
        } catch (e: IllegalArgumentException) {
            err(e.message ?: "参数无效")
        } catch (e: Exception) {
            err("地图技能执行失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun err(msg: String): String = JSONObject().put("error", msg).toString()

    // ---------------- HTTP ----------------

    /** GET 并解析 JSON；返回 (json, 错误)。复用 ChatApi 的代理客户端（全局设置里的 HTTP 代理对地图同样生效）。 */
    private fun httpGet(url: String): Pair<JSONObject?, String?> {
        val client = ChatApi.buildClient(Store.config.proxy).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        return try {
            client.newCall(req).execute().use { resp ->
                val text = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
                if (!resp.isSuccessful) {
                    null to "HTTP ${resp.code}：${text.take(160)}"
                } else {
                    val node = runCatching { JSONObject(text) }.getOrNull()
                    if (node == null) null to "响应解析失败：${text.take(120)}" else node to null
                }
            }
        } catch (e: Exception) {
            null to ("无法连接腾讯位置服务：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    /** POST JSON 请求（等时可达圈、轨迹路况等接口要求 JSON 请求体）；key 由本方法放进 body。 */
    private fun apiPostJson(path: String, body: JSONObject, key: String): Pair<JSONObject?, String?> {
        val client = ChatApi.buildClient(Store.config.proxy).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val payload = JSONObject(body.toString()).put("key", key)
        val req = Request.Builder().url(BASE + path)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val text = runCatching { resp.body?.string() ?: "" }.getOrDefault("")
                if (!resp.isSuccessful) return null to "HTTP ${resp.code}：${text.take(160)}"
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return null to "响应解析失败：${text.take(120)}"
                val st = json.optInt("status", -1)
                if (st != 0) {
                    val msg = json.optString("message").ifBlank { "未知错误" }
                    val keyIssue = st in setOf(110, 111, 112, 113, 120, 121, 190, 199, 311)
                    val hint = if (keyIssue) "（请到 lbs.qq.com 控制台检查：这个 Key 是否勾选了 WebServiceAPI、是否开通了该服务、配额是否用完）" else ""
                    return null to "腾讯位置服务返回 status=$st：$msg$hint"
                }
                json to null
            }
        } catch (e: Exception) {
            null to ("无法连接腾讯位置服务：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** 调腾讯位置服务接口：拼参数 + key，status≠0 统一翻成人话。 */
    private fun apiGet(path: String, params: List<Pair<String, String>>, key: String): Pair<JSONObject?, String?> {
        val sb = StringBuilder(BASE).append(path).append('?')
        for ((k, v) in params) sb.append(enc(k)).append('=').append(enc(v)).append('&')
        sb.append("key=").append(enc(key))
        val (json, netErr) = httpGet(sb.toString())
        if (netErr != null) return null to netErr
        if (json == null) return null to "响应解析失败"
        val st = json.optInt("status", -1)
        if (st != 0) {
            val msg = json.optString("message").ifBlank { "未知错误" }
            val keyIssue = st in setOf(110, 111, 112, 113, 120, 121, 190, 199, 311)
            val hint = if (keyIssue) "（请到 lbs.qq.com 控制台检查：这个 Key 是否勾选了 WebServiceAPI、是否设了来源/签名限制、配额是否用完）" else ""
            return null to "腾讯位置服务返回 status=$st：$msg$hint"
        }
        return json to null
    }

    // ---------------- 坐标 / 位置基础 ----------------

    private data class Pt(val lat: Double, val lng: Double) {
        fun text(): String = String.format(Locale.US, "%.6f,%.6f", lat, lng)
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.6f", v)

    /** 解析 "lat,lng"（容忍全角逗号、空格；如果明显把经度写在前面会自动纠正）。不是坐标返回 null。 */
    private fun parsePt(raw: String): Pt? {
        val s = raw.trim().replace("，", ",").replace(" ", "")
        val m = Regex("^(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)$").find(s) ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val b = m.groupValues[2].toDoubleOrNull() ?: return null
        if (a !in -90.0..90.0 || b !in -180.0..180.0) return null
        // 国内纬度 18~54、经度 73~136：第一位数大得像经度、第二位数像纬度 → 写反了，换回来
        return if (a > 60 && b in 3.0..60.0) Pt(b, a) else Pt(a, b)
    }

    private fun isHere(s: String): Boolean {
        val t = s.trim().lowercase(Locale.ROOT).replace(" ", "")
        return t == "here" || t == "my" || t == "me" || t == "current" || t == "currentlocation" ||
            t == "我的位置" || t == "当前位置"
    }

    private data class Here(val lat: Double, val lng: Double, val source: String, val city: String, val province: String, val district: String) {
        fun pt() = Pt(lat, lng)
    }

    private fun hasLocationPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 有定位权限时读系统最近一次定位；缓存超过 10 分钟就现要一次（最多等 3 秒），拿不到就返回旧缓存。 */
    @SuppressLint("MissingPermission")
    private fun gpsHere(ctx: Context): Location? {
        if (!hasLocationPermission(ctx)) return null
        val lm = runCatching { ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager }.getOrNull() ?: return null
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
            if (best == null || loc.time > best.time) best = loc
        }
        if (best == null || System.currentTimeMillis() - best.time > 10 * 60_000L) {
            val fresh = requestOnce(lm)
            if (fresh != null) return fresh
        }
        return best
    }

    @SuppressLint("MissingPermission")
    private fun requestOnce(lm: LocationManager): Location? {
        val latch = CountDownLatch(1)
        val got = arrayOfNulls<Location>(1)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                got[0] = location
                latch.countDown()
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        val ok = runCatching { lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, Looper.getMainLooper()) }.isSuccess ||
            runCatching { lm.requestSingleUpdate(LocationManager.GPS_PROVIDER, listener, Looper.getMainLooper()) }.isSuccess
        if (!ok) return null
        return try {
            latch.await(3, TimeUnit.SECONDS)
            got[0]
        } catch (e: Exception) {
            null
        } finally {
            runCatching { lm.removeUpdates(listener) }
        }
    }

    /** optString 碰到 JSON null 时有的系统版本会返回字面量 "null"，统一清成空串。 */
    private fun safeStr(o: JSONObject?, name: String): String {
        val v = o?.optString(name).orEmpty()
        return if (v == "null") "" else v
    }

    /** IP 定位（城市级）：没给定位权限时的兜底。坐标是所属行政区划政府位置，不代表用户真实所在点。 */
    private fun ipHere(key: String): Pair<Here?, String?> {
        val (json, e) = apiGet("/location/v1/ip", emptyList(), key)
        if (e != null) return null to e
        val r = json?.optJSONObject("result") ?: return null to "IP 定位没有返回结果"
        val loc = r.optJSONObject("location") ?: return null to "IP 定位没有返回坐标"
        val ad = r.optJSONObject("ad_info")
        return Here(
            loc.optDouble("lat", 0.0), loc.optDouble("lng", 0.0), "ip",
            safeStr(ad, "city"), safeStr(ad, "province"), safeStr(ad, "district")
        ) to null
    }

    private fun resolveHere(ctx: Context, key: String): Pair<Here?, String?> {
        val g = gpsHere(ctx)
        if (g != null) {
            var here = Here(g.latitude, g.longitude, "gps", "", "", "")
            // 用逆地址解析补一下省市/区（失败不影响定位本身）
            val (json, _) = apiGet("/geocoder/v1/", listOf("location" to here.pt().text(), "get_poi" to "0"), key)
            val comp = json?.optJSONObject("result")?.optJSONObject("address_component")
            if (comp != null) {
                here = here.copy(
                    city = safeStr(comp, "city"), province = safeStr(comp, "province"), district = safeStr(comp, "district")
                )
            }
            return here to null
        }
        val (ip, err) = ipHere(key)
        if (ip != null) return ip to null
        return null to ("未授予定位权限，且 IP 定位也失败：" + (err ?: "未知原因") +
            "。请到「设置 → 全局设置 → 地图」保存一次 API Key 时允许定位，或在系统设置里给本应用定位权限。")
    }

    /** 解析后的地点：pt 坐标；name 展示名；kind = coords（坐标）/ here（当前位置）/ geocode（地址解析）/ search（地点搜索）。 */
    private data class Place(val pt: Pt, val name: String, val kind: String)

    private fun placeText(p: Place): String = when (p.kind) {
        "here" -> "我的位置"
        "coords" -> p.pt.text()
        else -> p.name
    }

    private fun placeDisplayName(p: Place?): String = when {
        p == null -> "我的位置"
        p.kind == "coords" || p.kind == "here" -> "起点"
        else -> p.name
    }

    private fun searchPlaces(keyword: String, boundary: String, pageSize: Int, orderBy: String, key: String): Pair<JSONObject?, String?> {
        val params = ArrayList<Pair<String, String>>()
        params.add("keyword" to keyword)
        params.add("boundary" to boundary)
        params.add("page_size" to pageSize.coerceIn(1, 20).toString())
        params.add("page_index" to "1")
        if (orderBy.isNotBlank()) params.add("orderby" to orderBy)
        return apiGet("/place/v1/search", params, key)
    }

    /** 地址 → 坐标（原始地理编码）。返回 (地点, 偏差米, 错误)。 */
    private fun geocodeRaw(address: String, cityHint: String, key: String): Triple<Place?, Int, String?> {
        val params = ArrayList<Pair<String, String>>()
        params.add("address" to address)
        if (cityHint.isNotBlank()) params.add("region" to cityHint)
        val (json, err) = apiGet("/geocoder/v1/", params, key)
        if (err != null) return Triple(null, 0, err)
        val r = json?.optJSONObject("result")
        val loc = r?.optJSONObject("location") ?: return Triple(null, 0, "没有解析出坐标")
        val p = Place(Pt(loc.optDouble("lat"), loc.optDouble("lng")), r.optString("title").ifBlank { address }, "geocode")
        return Triple(p, r.optInt("deviation", 0), null)
    }

    /** 把 "here" / "lat,lng" / 地点名 / 地址 统一解析成坐标：先地理编码，偏差大就再搜一次地点。 */
    private fun resolvePlace(spec: String, cityHint: String, ctx: Context, key: String): Pair<Place?, String?> {
        val s = spec.trim().trim('"', '“', '”').trim()
        if (s.isEmpty()) return null to "地点不能为空"
        parsePt(s)?.let { return Place(it, it.text(), "coords") to null }
        if (isHere(s)) {
            val (h, err) = resolveHere(ctx, key)
            if (h == null) return null to err
            return Place(h.pt(), "我的位置", "here") to null
        }
        // 1) 地理编码（地址 → 坐标）
        val (geo, geoDeviation, geoErr) = geocodeRaw(s, cityHint, key)
        // 偏差不大直接信地理编码
        if (geo != null && geoDeviation <= 3000) return geo to null
        // 2) 不准（或失败）→ 按地点名搜一次，第一条例通常就是用户说的那个地方
        var city = cityHint
        if (city.isBlank()) city = ipHere(key).first?.city.orEmpty()
        if (city.isNotBlank()) {
            val (json, e2) = searchPlaces(s, "region($city,1)", 5, "", key)
            val first = json?.optJSONArray("data")?.optJSONObject(0)
            val loc = first?.optJSONObject("location")
            if (first != null && loc != null) {
                return Place(Pt(loc.optDouble("lat"), loc.optDouble("lng")), first.optString("title").ifBlank { s }, "search") to null
            }
            if (geo == null && e2 != null) return null to "无法解析地点「$s」：$e2"
        }
        if (geo != null) return geo to null
        return null to "无法解析地点「$s」：请写得更完整一些（带上城市、区、路名或门牌号）。" + (geoErr?.let { "（$it）" } ?: "")
    }

    // ---------------- map_search ----------------

    private fun doSearch(args: JSONObject, ctx: Context, key: String): String {
        val keyword = args.optString("keyword").trim()
        val city = args.optString("city").trim()
        val locSpec = args.optString("location").trim()
        val radius = args.optInt("radius", 1000).coerceIn(10, 1000)
        val pageSize = args.optInt("page_size", 10).coerceIn(1, 20)
        val sort = args.optString("sort").trim().lowercase(Locale.ROOT)
        val preferDistance = sort != "default" && sort != "recommend"

        // 没给 keyword = “附近有什么好吃的/好玩的” → 走周边推荐（explore），只要中心点不要关键词
        if (keyword.isEmpty()) return doExplore(ctx, key, city, locSpec, radius.coerceIn(200, 1000), pageSize, preferDistance)

        val boundary: String
        val areaText: String
        var orderBy = ""
        if (locSpec.isNotEmpty()) {
            val (place, err) = resolvePlace(locSpec, city, ctx, key)
            if (place == null) return err("找不到搜索中心「$locSpec」：$err")
            boundary = "nearby(${fmt(place.pt.lat)},${fmt(place.pt.lng)},$radius,1)"
            areaText = "以「${placeText(place)}」为中心，周边 ${radius} 米内"
            if (preferDistance) orderBy = "_distance"
        } else if (city.isNotEmpty()) {
            // 城市/省份名先换成 adcode（如“黑龙江”→230000），腾讯 region() 对省份名不一定认；已经是纯数字 adcode 就直接用
            val regionArg = if (city.all { it.isDigit() }) city else districtMatchOf(city, key)?.let { safeStr(it, "id") }.orEmpty().ifBlank { city }
            boundary = "region($regionArg,1)"
            areaText = "城市：$city"
        } else {
            val (ip, err) = ipHere(key)
            if (ip == null) return err("需要 city（城市名）或 location（\"here\" 或 \"lat,lng\" 坐标）：未指定时想按网络 IP 定位，但失败了（$err）")
            val c = ip.city.ifBlank { ip.province }
            if (c.isBlank()) return err("没指定城市，IP 也没定位出城市，请告诉我在哪个城市搜（city 参数）。")
            boundary = "region($c,1,${fmt(ip.lat)},${fmt(ip.lng)})"
            areaText = "城市：$c（没指定城市和位置，按网络 IP 大致所在城市搜的）"
            if (preferDistance) orderBy = "_distance"
        }

        val (json, e) = searchPlaces(keyword, boundary, pageSize, orderBy, key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until minOf(data.length(), pageSize)) {
            val o = data.optJSONObject(i) ?: continue
            val loc = o.optJSONObject("location") ?: continue
            val item = JSONObject()
                .put("name", o.optString("title"))
                .put("address", o.optString("address"))
                .put("lat", loc.optDouble("lat"))
                .put("lng", loc.optDouble("lng"))
            if (o.has("_distance")) item.put("distance_m", o.optInt("_distance"))
            val tel = o.optString("tel")
            if (tel.isNotBlank()) item.put("tel", tel)
            val cat = o.optString("category")
            if (cat.isNotBlank() && cat != "无") item.put("category", cat)
            out.put(item)
        }
        val total = json?.optInt("count", out.length()) ?: out.length()
        val note = if (out.length() == 0) {
            "没搜到「$keyword」。可以换个说法、放宽半径，或改用城市范围（city）再搜一次。"
        } else {
            "结果按${if (orderBy == "_distance") "距离从近到远" else "综合推荐"}排序，total 是匹配总数。用自己的话挑重点告诉用户（名称、地址、距离/电话），不要把 JSON 原样贴出来。"
        }
        return JSONObject().put("ok", true).put("keyword", keyword).put("area", areaText)
            .put("total", total).put("results", out).put("note", note).toString()
    }

    /** map_search 没给 keyword 的分支：腾讯“周边推荐 explore”接口，只要中心点 + 半径，不用关键词。 */
    private fun doExplore(ctx: Context, key: String, city: String, locSpec: String, radius: Int, pageSize: Int, preferDistance: Boolean): String {
        val center: Pt
        val areaText: String
        if (locSpec.isNotEmpty()) {
            val (place, e) = resolvePlace(locSpec, city, ctx, key)
            if (place == null) return err("找不到搜索中心「$locSpec」：$e")
            center = place.pt
            areaText = "以「${placeText(place)}」为中心，周边 ${radius} 米内"
        } else if (city.isNotEmpty()) {
            val (geo, _, e) = geocodeRaw(city, "", key)
            if (geo == null) return err("找不到城市「$city」的中心位置（$e）。可以改成 location=\"here\" 或填具体地点名再试。")
            center = geo.pt
            areaText = "城市「$city」中心周边 ${radius} 米内"
        } else {
            val (ip, e) = ipHere(key)
            if (ip == null) return err("需要 location（\"here\" 或坐标）或 city（城市名）：没给时想按网络 IP 定位，但失败了（$e）")
            center = ip.pt()
            val c = listOf(ip.province, ip.city).filter { it.isNotBlank() }.joinToString("")
            areaText = "以网络 IP 大致位置（${c.ifBlank { "未知城市" }}）为中心，周边 ${radius} 米内"
        }
        val params = ArrayList<Pair<String, String>>()
        params.add("boundary" to "nearby(${fmt(center.lat)},${fmt(center.lng)},$radius,1)")
        params.add("page_size" to pageSize.toString())
        params.add("page_index" to "1")
        params.add("policy" to "1")
        if (preferDistance) params.add("orderby" to "_distance")
        val (json, e) = apiGet("/place/v1/explore", params, key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until minOf(data.length(), pageSize)) {
            val o = data.optJSONObject(i) ?: continue
            val loc = o.optJSONObject("location") ?: continue
            val item = JSONObject()
                .put("name", o.optString("title"))
                .put("address", o.optString("address"))
                .put("lat", loc.optDouble("lat"))
                .put("lng", loc.optDouble("lng"))
            if (o.has("_distance")) item.put("distance_m", o.optInt("_distance"))
            val cat = o.optString("category")
            if (cat.isNotBlank() && cat != "无") item.put("category", cat)
            out.put(item)
        }
        val total = json?.optInt("count", out.length()) ?: out.length()
        val note = if (out.length() == 0)
            "附近没找到热门地点。可以带上关键词再搜（如 keyword=\"美食\"、\"景点\"），或换个城市/位置。"
        else "这是附近的热门地点推荐（没按关键词筛选），total 是总数。用自己的话挑几个告诉用户（名称、地址、距离）；要找特定类型就带上 keyword 再调一次 map_search。"
        return JSONObject().put("ok", true).put("mode", "explore").put("area", areaText)
            .put("total", total).put("results", out).put("note", note).toString()
    }

    // ---------------- map_geocode ----------------

    private fun doGeocode(args: JSONObject, key: String): String {
        val address = args.optString("address").trim()
        require(address.isNotEmpty()) { "需要 address（要解析的地址文字，如“福州市台江区五一中路51号”）" }
        val city = args.optString("city").trim()
        val params = ArrayList<Pair<String, String>>()
        params.add("address" to address)
        if (city.isNotEmpty()) params.add("region" to city)
        val (json, e) = apiGet("/geocoder/v1/", params, key)
        if (e != null) return err(e)
        val r = json?.optJSONObject("result") ?: return err("没有解析出结果：地址「$address」可能不够具体")
        val loc = r.optJSONObject("location") ?: return err("没有解析出坐标：地址「$address」可能不够具体")
        val ad = r.optJSONObject("ad_info")
        val comp = r.optJSONObject("address_components") ?: r.optJSONObject("address_component")
        val deviation = r.optInt("deviation", 0)
        val out = JSONObject().put("ok", true)
            .put("name", r.optString("title").ifBlank { address })
            .put("lat", loc.optDouble("lat")).put("lng", loc.optDouble("lng"))
            .put("province", safeStr(comp, "province").ifBlank { ad?.optString("province").orEmpty() })
            .put("city", safeStr(comp, "city").ifBlank { ad?.optString("city").orEmpty() })
            .put("district", safeStr(comp, "district").ifBlank { ad?.optString("district").orEmpty() })
        if (deviation > 0) out.put("deviation_m", deviation)
        return out.put("note", if (deviation > 1000)
            "偏差约 ${deviation} 米，这个地址可能写得不够精确；要导航的话建议先用 map_search 搜具体地点名确认坐标。"
        else "坐标可直接用于 map_route / map_navigate。").toString()
    }

    // ---------------- map_regeocode ----------------

    private fun doRegeocode(args: JSONObject, ctx: Context, key: String): String {
        val locSpec = args.optString("location").trim().ifEmpty { "here" }
        val nearby = args.optBoolean("nearby", true)
        val radius = args.optInt("radius", 1000).coerceIn(100, 5000)
        val pt: Pt
        var hereInfo: Here? = null
        if (isHere(locSpec)) {
            val (h, e) = resolveHere(ctx, key)
            if (h == null) return err(e ?: "获取当前位置失败")
            hereInfo = h
            pt = h.pt()
        } else {
            pt = parsePt(locSpec) ?: return err("location 需要 \"lat,lng\" 坐标或 \"here\"（当前位置），收到：$locSpec")
        }
        val params = ArrayList<Pair<String, String>>()
        params.add("location" to pt.text())
        params.add("get_poi" to if (nearby) "1" else "0")
        if (nearby) params.add("poi_options" to "address_format=short;radius=$radius;policy=1;page_size=10;orderby=_distance")
        val (json, e) = apiGet("/geocoder/v1/", params, key)
        if (e != null) return err(e)
        val r = json?.optJSONObject("result") ?: return err("逆地址解析没有返回结果")
        val comp = r.optJSONObject("address_component")
        val fa = r.optJSONObject("formatted_addresses")
        val out = JSONObject().put("ok", true)
            .put("lat", pt.lat).put("lng", pt.lng)
            .put("address", r.optString("address"))
            .put("recommend", fa?.optString("recommend").orEmpty())
            .put("province", comp?.optString("province").orEmpty())
            .put("city", comp?.optString("city").orEmpty())
            .put("district", comp?.optString("district").orEmpty())
            .put("street", comp?.optString("street").orEmpty())
            .put("street_number", comp?.optString("street_number").orEmpty())
        if (hereInfo != null) {
            out.put("position_source", if (hereInfo.source == "gps") "手机定位（GPS/网络定位）"
            else "网络 IP 定位：只精确到城市，坐标是当地政府位置，不代表用户真实所在点")
        }
        if (nearby) {
            val pois = r.optJSONArray("pois")
            val arr = JSONArray()
            if (pois != null) for (i in 0 until minOf(pois.length(), 10)) {
                val p = pois.optJSONObject(i) ?: continue
                val item = JSONObject().put("name", p.optString("title")).put("address", p.optString("address"))
                if (p.has("_distance")) item.put("distance_m", p.optInt("_distance"))
                val d = p.optString("_dir_desc")
                if (d.isNotBlank()) item.put("dir", d)
                arr.put(item)
            }
            out.put("nearby", arr)
        }
        return out.put("note", "address / recommend 是位置描述，nearby 是附近的地点（已按距离从近到远）。用自己的话自然地告诉用户，position_source 是 IP 定位时要说明只精确到城市。").toString()
    }

    // ---------------- map_route ----------------

    private fun normalizeMode(raw: String): String? = when (raw.trim().lowercase(Locale.ROOT)) {
        "driving", "drive", "car", "驾车", "开车" -> "driving"
        "walking", "walk", "步行" -> "walking"
        "ebicycling", "ebike", "ebicycle", "电动车", "电瓶车" -> "ebicycling"
        "bicycling", "bike", "bicycle", "cycling", "骑行", "自行车" -> "bicycling"
        "transit", "bus", "公交", "公交地铁", "地铁", "公共交通" -> "transit"
        else -> null
    }

    private fun modeLabel(mode: String): String = when (mode) {
        "driving" -> "驾车"
        "walking" -> "步行"
        "ebicycling" -> "电动车"
        "bicycling" -> "骑行"
        "transit" -> "公交/地铁"
        else -> mode
    }

    private fun normalizeTransitPolicy(raw: String): String {
        val s = raw.trim().uppercase(Locale.ROOT)
        if (s.isEmpty()) return ""
        // 只放行腾讯接口认识的策略词，避免把奇怪的值发过去
        val allowed = setOf("LEAST_TIME", "LEAST_TRANSFER", "LEAST_WALKING", "RECOMMEND", "NO_SUBWAY", "ONLY_SUBWAY", "SUBWAY_FIRST")
        val parts = s.replace("，", ",").replace(";", ",").replace(" ", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return if (parts.isNotEmpty() && parts.all { it in allowed }) parts.joinToString(",") else ""
    }

    /** 驾车路线偏好：只放行接口认识的词（也认几个中文说法），不认识的就忽略。 */
    private fun normalizeDrivingPolicy(raw: String): String {
        val s = raw.trim().uppercase(Locale.ROOT)
        if (s.isEmpty()) return ""
        val allowed = setOf("LEAST_TIME", "PICKUP", "TRIP", "REAL_TRAFFIC", "LEAST_FEE", "HIGHWAY_FIRST", "AVOID_HIGHWAY", "HIGHROAD_FIRST")
        val parts = s.replace("，", ",").replace(";", ",").replace(" ", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val mapped = parts.mapNotNull {
            when (it) {
                in allowed -> it
                "时间最短", "最快" -> "LEAST_TIME"
                "少收费", "不走收费" -> "LEAST_FEE"
                "高速优先" -> "HIGHWAY_FIRST"
                "不走高速" -> "AVOID_HIGHWAY"
                "大路优先" -> "HIGHROAD_FIRST"
                "实时路况" -> "REAL_TRAFFIC"
                "接驾", "网约车接驾" -> "PICKUP"
                "送驾", "网约车送驾" -> "TRIP"
                else -> null
            }
        }
        return mapped.joinToString(",")
    }

    private fun tagLabel(tag: String): String = when (tag.uppercase(Locale.ROOT)) {
        "LEAST_TIME" -> "时间最短"
        "LEAST_DISTANCE" -> "距离最短"
        "LEAST_LIGHT" -> "红绿灯少"
        "LEAST_FEE" -> "少收费"
        "EXPERIENCE" -> "经验路线"
        "RECOMMEND" -> "推荐路线"
        else -> tag
    }

    private fun yuanNumber(cents: Int): Double = cents / 100.0

    private fun doRoute(args: JSONObject, ctx: Context, key: String): String {
        val modeRaw = args.optString("mode").trim()
        val mode = normalizeMode(modeRaw)
            ?: return err("mode 只能是 driving(驾车) / walking(步行) / ebicycling(电动车) / bicycling(骑行) / transit(公交地铁)，收到：$modeRaw")
        val fromSpec = args.optString("from").trim()
        val toSpec = args.optString("to").trim()
        require(fromSpec.isNotEmpty()) { "需要 from（起点：\"here\" 或 \"lat,lng\" 或地点名）" }
        require(toSpec.isNotEmpty()) { "需要 to（终点：\"here\" 或 \"lat,lng\" 或地点名）" }
        val city = args.optString("city").trim()
        val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
        if (from == null) return err("起点「$fromSpec」解析失败：$e1")
        val (to, e2) = resolvePlace(toSpec, city, ctx, key)
        if (to == null) return err("终点「$toSpec」解析失败：$e2")
        // 途经点：只有驾车路线支持 waypoints（多个用分号隔开，最多 5 个）
        val viaRaw = args.optString("via").trim()
        val waypoints = ArrayList<Pt>()
        if (viaRaw.isNotEmpty()) {
            if (mode != "driving") return err("via（途经点）只支持驾车（mode=driving）；其它出行方式请拆成两段分别查 map_route。")
            for (part in viaRaw.replace("；", ";").split(";")) {
                val p = part.trim()
                if (p.isEmpty()) continue
                val (mid, em) = resolvePlace(p, city, ctx, key)
                if (mid == null) return err("途经点「$p」解析失败：$em")
                waypoints.add(mid.pt)
                if (waypoints.size >= 5) break
            }
        }

        val params = ArrayList<Pair<String, String>>()
        params.add("from" to from.pt.text())
        params.add("to" to to.pt.text())
        if (mode == "driving") {
            params.add("get_mp" to "1") // 驾车多给几条方案（最多 3 条）
            if (waypoints.isNotEmpty()) params.add("waypoints" to waypoints.joinToString(";") { it.text() })
            val dPolicy = normalizeDrivingPolicy(args.optString("policy"))
            if (dPolicy.isNotBlank()) params.add("policy" to dPolicy)
        }
        if (mode == "transit") {
            params.add("price_unit" to "1") // 票价统一成「分」
            val policy = normalizeTransitPolicy(args.optString("policy"))
            if (policy.isNotBlank()) params.add("policy" to policy)
        }
        val (json, e) = apiGet("/direction/v1/$mode/", params, key)
        if (e != null) return err(e)
        val routes = json?.optJSONObject("result")?.optJSONArray("routes")
        if (routes == null || routes.length() == 0) {
            return err("没有规划出路线：两地可能太近/太远，或这种出行方式不可达（步行、骑行单次距离有限制，公交一般限同城或相邻城市）。可以换一种 mode 再试。")
        }
        val out = JSONObject().put("ok", true).put("mode", mode).put("mode_label", modeLabel(mode))
            .put("from", placeText(from)).put("to", placeText(to))
        val arr = JSONArray()
        val n = minOf(routes.length(), 3)
        for (i in 0 until n) {
            val r = routes.optJSONObject(i) ?: continue
            if (mode == "transit") arr.put(transitRoute(r)) else arr.put(simpleRoute(r))
        }
        out.put("routes", arr)
        return out.put("note", "distance_m 单位米，duration_min 单位分钟（腾讯地图的估算，含路况），routes 按推荐顺序排（最多 3 条）。回答时给出距离、大概耗时和关键走法，步骤精简成几句，不要整段照搬。").toString()
    }

    private fun simpleRoute(r: JSONObject): JSONObject {
        val out = JSONObject()
        out.put("distance_m", r.optInt("distance"))
        out.put("duration_min", r.optInt("duration"))
        val toll = r.optDouble("toll", 0.0)
        if (toll > 0) out.put("toll_yuan", toll)
        val tl = r.optInt("traffic_light_count", -1)
        if (tl >= 0) out.put("traffic_lights", tl)
        val tags = r.optJSONArray("tags")
        if (tags != null && tags.length() > 0) {
            val names = ArrayList<String>()
            for (i in 0 until tags.length()) {
                val t = tags.optString(i)
                if (t.isNotBlank()) names.add(tagLabel(t))
            }
            if (names.isNotEmpty()) out.put("tags", names.joinToString("、"))
        }
        val steps = r.optJSONArray("steps")
        val arr = JSONArray()
        if (steps != null) for (i in 0 until minOf(steps.length(), 30)) {
            val s = steps.optJSONObject(i) ?: continue
            val ins = s.optString("instruction").ifBlank { s.optString("road_name") }.trim()
            if (ins.isNotEmpty()) arr.put(ins)
        }
        out.put("steps", arr)
        if (steps != null && steps.length() > 30) out.put("steps_omitted", steps.length() - 30)
        return out
    }

    private fun transitRoute(r: JSONObject): JSONObject {
        val out = JSONObject()
        out.put("distance_m", r.optInt("distance"))
        out.put("duration_min", r.optInt("duration"))
        val price = r.optInt("price", -1)
        if (price >= 0) out.put("price_yuan", yuanNumber(price))
        val steps = r.optJSONArray("steps")
        val segs = JSONArray()
        val brief = ArrayList<String>()
        var walkTotal = 0
        if (steps != null) for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: continue
            when (s.optString("mode").uppercase(Locale.ROOT)) {
                "WALKING" -> {
                    val d = s.optInt("distance")
                    walkTotal += d
                    val text = if (d >= 1) "步行约 ${d} 米" else "步行"
                    segs.put(JSONObject().put("type", "walk").put("text", text))
                    brief.add(text)
                }
                "TRANSIT" -> {
                    val lines = s.optJSONArray("lines")
                    val ln = if (lines != null && lines.length() > 0) lines.optJSONObject(0) else null
                    if (ln != null) {
                        val vehicle = ln.optString("vehicle").uppercase(Locale.ROOT)
                        val title = ln.optString("title")
                        val geton = ln.optJSONObject("geton")?.optString("title").orEmpty()
                        val getoff = ln.optJSONObject("getoff")?.optString("title").orEmpty()
                        val toward = ln.optJSONObject("destination")?.optString("title").orEmpty()
                        val count = ln.optInt("station_count", 0)
                        val seg = JSONObject()
                            .put("type", when (vehicle) { "SUBWAY" -> "subway"; "RAIL" -> "rail"; else -> "bus" })
                            .put("line", title).put("from", geton).put("to", getoff).put("stations", count)
                        if (toward.isNotBlank()) seg.put("toward", toward)
                        val lp = ln.optInt("price", -1)
                        if (lp >= 0) seg.put("price_yuan", yuanNumber(lp))
                        segs.put(seg)
                        brief.add("乘 $title（$geton 上车 → $getoff 下车，$count 站）")
                    }
                }
            }
        }
        out.put("summary", brief.joinToString(" → "))
        out.put("walk_total_m", walkTotal)
        out.put("steps", segs)
        return out
    }

    // ---------------- map_navigate ----------------

    private fun doNavigate(args: JSONObject, ctx: Context, key: String): String {
        val toSpec = args.optString("to").trim()
        require(toSpec.isNotEmpty()) { "需要 to（导航终点：地点名或 \"lat,lng\" 坐标）" }
        val app = args.optString("app").trim().lowercase(Locale.ROOT).ifEmpty { "amap" }
        val mode = normalizeMode(args.optString("mode").trim().ifEmpty { "driving" })
            ?: return err("mode 只能是 driving / walking / ebicycling / bicycling / transit，收到：${args.optString("mode")}")
        val fromSpec = args.optString("from").trim()
        val city = args.optString("city").trim()

        val (to, e2) = resolvePlace(toSpec, city, ctx, key)
        if (to == null) return err("终点「$toSpec」解析失败：$e2")
        val from: Place? = if (fromSpec.isEmpty() || isHere(fromSpec)) null else {
            val (f, e1) = resolvePlace(fromSpec, city, ctx, key)
            if (f == null) return err("起点「$fromSpec」解析失败：$e1")
            f
        }
        val toName = if (to.kind == "coords" || to.kind == "here") "目的地" else to.name
        val fromName = placeDisplayName(from)

        val pkg: String
        val uri: String
        val appLabel: String
        when (app) {
            "amap", "gaode", "高德", "高德地图" -> {
                pkg = "com.autonavi.minimap"; appLabel = "高德地图"
                // t：0 驾车 1 公交 2 步行 3 骑行；电动车 = 骑行 + rideType=elebike
                val t = when (mode) { "driving" -> 0; "transit" -> 1; "walking" -> 2; else -> 3 }
                val ride = if (mode == "ebicycling") "&rideType=elebike" else ""
                val sLat = if (from == null) "" else fmt(from.pt.lat)
                val sLon = if (from == null) "" else fmt(from.pt.lng)
                uri = "amapuri://route/plan/?slat=$sLat&slon=$sLon&sname=${enc(fromName)}" +
                    "&dlat=${fmt(to.pt.lat)}&dlon=${fmt(to.pt.lng)}&dname=${enc(toName)}&dev=0&t=$t$ride"
            }
            "qq", "tencent", "腾讯", "腾讯地图" -> {
                pkg = "com.tencent.map"; appLabel = "腾讯地图"
                val type = when (mode) { "driving" -> "drive"; "transit" -> "bus"; "walking" -> "walk"; else -> "bike" }
                val fromCoord = if (from == null) "CurrentLocation" else from.pt.text()
                uri = "qqmap://map/routeplan?type=$type&from=${enc(fromName)}&fromcoord=${enc(fromCoord)}" +
                    "&to=${enc(toName)}&tocoord=${to.pt.text()}&referer=${enc(key)}"
            }
            "baidu", "百度", "百度地图" -> {
                pkg = "com.baidu.BaiduMap"; appLabel = "百度地图"
                val bmode = when (mode) {
                    "driving" -> "driving"; "transit" -> "transit"; "walking" -> "walking"; else -> "riding"
                }
                val safeTo = toName.replace("&", " ").replace("#", " ").replace("?", " ")
                val origin = if (from == null) "" else
                    "origin=latlng:${fmt(from.pt.lat)},${fmt(from.pt.lng)}|name:${fromName.replace("&", " ")}&"
                uri = "baidumap://map/direction?${origin}destination=latlng:${fmt(to.pt.lat)},${fmt(to.pt.lng)}|name:$safeTo" +
                    "&coord_type=gcj02&mode=$bmode&src=andr.myai.app"
            }
            else -> return err("app 只支持 amap（高德，默认）/ qq（腾讯地图）/ baidu（百度地图），收到：$app")
        }

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            setPackage(pkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val latch = CountDownLatch(1)
        val launchErr = arrayOfNulls<String>(1)
        Handler(Looper.getMainLooper()).post {
            try {
                ctx.startActivity(intent)
            } catch (e: Exception) {
                launchErr[0] = e.message ?: e.javaClass.simpleName
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        if (launchErr[0] != null) {
            return err("没能调起 $appLabel（多半是没安装，或系统拦截了跳转）：${launchErr[0]}。可以换一个 app（amap / qq / baidu），或者用 map_route 查好路线直接告诉用户怎么走。")
        }
        return JSONObject().put("ok", true).put("launched", appLabel)
            .put("to", toName).put("mode", modeLabel(mode))
            .put("message", "已调起 $appLabel，正在显示前往「$toName」的${modeLabel(mode)}路线。请直接告诉用户已在 ${appLabel} 打开，不要重复调用本工具。").toString()
    }

    // ---------------- map_weather ----------------

    /** 天气接口：/ws/weather/v1/ 支持按 adcode 或坐标查；type=now（实况）/future（未来几天）/hours（未来24小时）。 */
    private fun doWeather(args: JSONObject, ctx: Context, key: String): String {
        val typeRaw = args.optString("type").trim().lowercase(Locale.ROOT)
        val type = when (typeRaw) {
            "", "now", "realtime", "real", "实况", "实时", "当前", "现在", "今天" -> "now"
            "future", "forecast", "预报", "未来", "未来几天", "多天", "明天", "后天", "这周", "一周" -> "future"
            "hours", "hour", "hourly", "逐小时", "逐小时预报", "24小时", "24h" -> "hours"
            else -> return err("type 只能是 now（实况，默认）/ future（未来几天）/ hours（未来24小时逐小时），收到：$typeRaw")
        }
        val days = args.optInt("days", 4).coerceIn(1, 7)
        val locSpec = args.optString("location").trim()

        val params = ArrayList<Pair<String, String>>()
        var areaLabel = ""
        var hereSource = ""
        if (locSpec.isEmpty() || isHere(locSpec)) {
            val (h, e) = resolveHere(ctx, key)
            if (h == null) return err(e ?: "获取当前位置失败")
            hereSource = h.source
            areaLabel = listOf(h.province, h.city, h.district).filter { it.isNotBlank() }.joinToString("")
            params.add("location" to h.pt().text())
        } else {
            val pt = parsePt(locSpec)
            if (pt != null) {
                params.add("location" to pt.text())
                areaLabel = locSpec
            } else {
                // 城市/区县名 → 先用行政区划搜索拿 adcode（更准），拿不到再地理编码拿坐标
                val d = districtMatchOf(locSpec, key)
                if (d != null) {
                    val id = safeStr(d, "id")
                    if (id.isNotBlank()) params.add("adcode" to id)
                    areaLabel = safeStr(d, "fullname").ifBlank { safeStr(d, "name") }
                }
                if (params.isEmpty()) {
                    val (geo, _, ge) = geocodeRaw(locSpec, "", key)
                    if (geo == null) return err("找不到地点「$locSpec」：$ge。location 可以填城市/区县名（如“福州”）、\"here\" 或 \"lat,lng\"。")
                    params.add("location" to geo.pt.text())
                    areaLabel = locSpec
                }
            }
        }
        params.add("type" to type)
        when (type) {
            "now" -> params.add("added_fields" to "alarm,air")
            "future" -> {
                if (days > 4) params.add("get_md" to "1")
                params.add("added_fields" to "air")
            }
            "hours" -> params.add("added_fields" to "air")
        }
        val (json, e) = apiGet("/weather/v1/", params, key)
        if (e != null) return err(e)
        val result = json?.optJSONObject("result") ?: return err("天气接口没有返回数据")
        val out = JSONObject().put("ok", true).put("type", type)
        val fromHere = locSpec.isEmpty() || isHere(locSpec)
        val whereText = if (fromHere) "当前位置" + (if (hereSource == "ip") "（网络 IP 定位，城市级）" else "") else areaLabel.ifBlank { locSpec }
        out.put("where", whereText)
        when (type) {
            "now" -> {
                val rt = result.optJSONArray("realtime")?.optJSONObject(0) ?: return err("天气接口没有返回实况数据")
                val infos = rt.optJSONObject("infos")
                val area = listOf(safeStr(rt, "province"), safeStr(rt, "city"), safeStr(rt, "district")).filter { it.isNotBlank() }.joinToString("")
                val m = JSONObject().put("area", area.ifBlank { areaLabel })
                if (infos != null) {
                    m.put("weather", safeStr(infos, "weather"))
                    if (infos.has("temperature")) m.put("temperature_c", infos.optDouble("temperature"))
                    val wd = safeStr(infos, "wind_direction")
                    val wp = safeStr(infos, "wind_power")
                    if (wd.isNotBlank() || wp.isNotBlank()) m.put("wind", (wd + " " + wp).trim())
                    if (infos.has("humidity")) m.put("humidity_percent", infos.optInt("humidity"))
                    if (infos.has("air_pressure")) m.put("air_pressure_hpa", infos.optInt("air_pressure"))
                }
                safeStr(rt, "update_time").takeIf { it.isNotBlank() }?.let { m.put("update_time", it) }
                val air = rt.optJSONObject("air")
                if (air != null && air.has("aqi")) m.put("aqi", air.optInt("aqi"))
                val alarms = rt.optJSONArray("alarms")
                if (alarms != null && alarms.length() > 0) {
                    val arr = JSONArray()
                    for (i in 0 until minOf(alarms.length(), 5)) {
                        val a = alarms.optJSONObject(i) ?: continue
                        val title = safeStr(a, "title").ifBlank { (safeStr(a, "type_name") + safeStr(a, "level_name") + "预警").trim() }
                        if (title.isNotBlank()) arr.put(title)
                    }
                    if (arr.length() > 0) m.put("alarms", arr)
                }
                out.put("realtime", m)
                out.put("note", "用大白话概括天气、温度、要不要带伞/加衣；有预警一定要说；有 aqi 可以顺便说空气质量。不要贴 JSON 原文。")
            }
            "future" -> {
                val fc = result.optJSONArray("forecast")?.optJSONObject(0) ?: return err("天气接口没有返回预报数据")
                val area = listOf(safeStr(fc, "province"), safeStr(fc, "city"), safeStr(fc, "district")).filter { it.isNotBlank() }.joinToString("")
                out.put("area", area.ifBlank { areaLabel })
                safeStr(fc, "update_time").takeIf { it.isNotBlank() }?.let { out.put("update_time", it) }
                val airMap = HashMap<String, Int>()
                fc.optJSONArray("air")?.let { a ->
                    for (i in 0 until a.length()) {
                        val o = a.optJSONObject(i) ?: continue
                        val d = safeStr(o, "air_date")
                        if (d.isNotBlank() && o.has("aqi")) airMap[d] = o.optInt("aqi")
                    }
                }
                val infos = fc.optJSONArray("infos")
                val arr = JSONArray()
                if (infos != null) for (i in 0 until minOf(infos.length(), days)) {
                    val d = infos.optJSONObject(i) ?: continue
                    val item = JSONObject().put("date", safeStr(d, "date")).put("week", safeStr(d, "week"))
                    d.optJSONObject("day")?.let { day ->
                        val o = JSONObject().put("weather", safeStr(day, "weather"))
                        if (day.has("temperature")) o.put("temperature_c", day.optDouble("temperature"))
                        val wd = safeStr(day, "wind_direction")
                        val wp = safeStr(day, "wind_power")
                        if (wd.isNotBlank() || wp.isNotBlank()) o.put("wind", (wd + " " + wp).trim())
                        item.put("day", o)
                    }
                    d.optJSONObject("night")?.let { night ->
                        val o = JSONObject().put("weather", safeStr(night, "weather"))
                        if (night.has("temperature")) o.put("temperature_c", night.optDouble("temperature"))
                        item.put("night", o)
                    }
                    airMap[safeStr(d, "date")]?.let { item.put("aqi", it) }
                    arr.put(item)
                }
                out.put("days", arr)
                out.put("note", "按天用大白话概括天气和温度范围（白天/夜间）、会不会下雨、要不要带伞/加衣。不要贴 JSON 原文，不用逐字段念。")
            }
            "hours" -> {
                val fh = result.optJSONArray("forecast_hours")?.optJSONObject(0) ?: return err("天气接口没有返回逐小时数据")
                val area = listOf(safeStr(fh, "province"), safeStr(fh, "city"), safeStr(fh, "district")).filter { it.isNotBlank() }.joinToString("")
                out.put("area", area.ifBlank { areaLabel })
                safeStr(fh, "update_time").takeIf { it.isNotBlank() }?.let { out.put("update_time", it) }
                val infos = fh.optJSONArray("infos")
                val arr = JSONArray()
                if (infos != null) for (i in 0 until minOf(infos.length(), 24)) {
                    val h = infos.optJSONObject(i) ?: continue
                    val item = JSONObject().put("time", safeStr(h, "hour").take(16))
                    h.optJSONObject("info")?.let { info ->
                        item.put("weather", safeStr(info, "weather"))
                        if (info.has("temperature")) item.put("temperature_c", info.optDouble("temperature"))
                    }
                    arr.put(item)
                }
                out.put("hours", arr)
                out.put("note", "挑关键时段（什么时候下雨、降温、升温）用大白话告诉用户，不用把 24 小时逐条念完。")
            }
        }
        if (fromHere && hereSource == "ip") {
            out.put("position_note", "当前位置来自网络 IP 定位，只精确到城市，回答时说明是大概城市。")
        }
        return out.toString()
    }

    // ---------------- map_distance ----------------

    /** 距离矩阵：一个起点到多个终点（/ws/distance/v1/matrix）。duration 单位是秒，这里换算成分钟。 */
    private fun doDistance(args: JSONObject, ctx: Context, key: String): String {
        val fromSpec = args.optString("from").trim().ifEmpty { "here" }
        val rawTo = args.opt("to")
        val toList = ArrayList<String>()
        when (rawTo) {
            is JSONArray -> for (i in 0 until rawTo.length()) {
                val s = rawTo.optString(i).trim()
                if (s.isNotEmpty()) toList.add(s)
            }
            is String -> rawTo.replace("；", ";").replace("，", ";").split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { toList.add(it) }
        }
        if (toList.isEmpty()) return err("需要 to（终点）：多个终点用英文分号隔开，例如 \"福州站;东街口;福州大学旗山校区\"")
        val destSpecs = if (toList.size > 10) toList.subList(0, 10) else toList
        val truncated = toList.size > 10
        val modeRaw = args.optString("mode").trim().lowercase(Locale.ROOT)
        val mode = when (modeRaw) {
            "", "driving", "drive", "car", "驾车", "开车" -> "driving"
            "walking", "walk", "步行" -> "walking"
            "bicycling", "bike", "bicycle", "骑行", "自行车" -> "bicycling"
            "ebicycling", "ebike", "ebicycle", "电动车", "电瓶车" -> "ebicycling"
            "straight", "直线", "直线距离" -> "straight"
            else -> return err("mode 只能是 driving（驾车，默认）/ walking（步行）/ bicycling（骑行）/ straight（直线距离），收到：$modeRaw")
        }
        val city = args.optString("city").trim()
        val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
        if (from == null) return err("起点「$fromSpec」解析失败：$e1")
        val dests = ArrayList<Place>()
        for (t in destSpecs) {
            val (p, et) = resolvePlace(t, city, ctx, key)
            if (p == null) return err("终点「$t」解析失败：$et")
            dests.add(p)
        }
        val params = ArrayList<Pair<String, String>>()
        params.add("mode" to mode)
        params.add("from" to from.pt.text())
        params.add("to" to dests.joinToString(";") { it.pt.text() })
        val (json, e) = apiGet("/distance/v1/matrix", params, key)
        if (e != null) return err(e)
        val elements = json?.optJSONObject("result")?.optJSONArray("rows")?.optJSONObject(0)?.optJSONArray("elements")
            ?: return err("距离计算没有返回结果")
        val arr = JSONArray()
        for (i in 0 until minOf(dests.size, elements.length())) {
            val el = elements.optJSONObject(i) ?: continue
            val d = dests[i]
            val item = JSONObject().put("name", placeText(d))
            val dist = el.optDouble("distance", -1.0)
            if (!dist.isNaN() && dist >= 0) {
                item.put("distance_m", Math.round(dist).toInt())
                if (dist >= 1000) item.put("distance_km", Math.round(dist / 100.0) / 10.0)
            }
            val dur = el.optInt("duration", -1) // 秒
            if (dur >= 0 && mode != "straight") item.put("duration_min", Math.max(1, Math.round(dur / 60.0).toInt()))
            if (el.optInt("status", 0) == 4) item.put("extra", "附近没有路，给的是直线距离")
            arr.put(item)
        }
        val out = JSONObject().put("ok", true).put("mode", mode).put("from", placeText(from)).put("destinations", arr)
        if (truncated) out.put("truncated", "终点超过 10 个，只算了前 10 个")
        return out.put("note", "distance_m 是距离（米），duration_min 是预计时间（分钟，腾讯估算" +
            (if (mode == "straight") "；直线距离没有时间" else "，含路况") + "）。把每个终点的距离/时间说清楚，可以顺便说哪个最近、哪个最远。").toString()
    }

    // ---------------- map_district ----------------

    /** 行政区划接口的 result 是“数组套数组”，统一拍平成一串区划对象。 */
    private fun flattenDistricts(result: JSONArray?): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        if (result == null) return out
        for (i in 0 until result.length()) {
            when (val v = result.opt(i)) {
                is JSONArray -> for (j in 0 until v.length()) v.optJSONObject(j)?.let { out.add(it) }
                is JSONObject -> out.add(v)
            }
        }
        return out
    }

    /** 按地名或 adcode 查行政区划，返回第一个匹配（没有返回 null）。 */
    private fun districtMatchOf(keyword: String, key: String): JSONObject? {
        val (json, e) = apiGet("/district/v1/search", listOf("keyword" to keyword), key)
        if (e != null) return null
        return flattenDistricts(json?.optJSONArray("result")).firstOrNull()
    }

    private fun doDistrict(args: JSONObject, key: String): String {
        val kw = args.optString("keyword").trim()
        require(kw.isNotEmpty()) { "需要 keyword（地名或 adcode，例如“福州”“台江区”）" }
        val children = args.optBoolean("children", true)
        val (json, e) = apiGet("/district/v1/search", listOf("keyword" to kw), key)
        if (e != null) return err(e)
        val matches = flattenDistricts(json?.optJSONArray("result"))
        if (matches.isEmpty()) return err("没查到行政区划「$kw」。换个说法试试，比如只写市或区县名（“福州”“台江区”）。")
        val outMatches = JSONArray()
        for (i in 0 until minOf(matches.size, 5)) {
            val d = matches[i]
            val item = JSONObject()
                .put("name", safeStr(d, "fullname").ifBlank { safeStr(d, "name") })
                .put("adcode", safeStr(d, "id"))
            val lv = d.optInt("level", 0)
            if (lv > 0) item.put("level", lv)
            val addr = safeStr(d, "address")
            if (addr.isNotBlank()) item.put("address", addr)
            d.optJSONObject("location")?.let { item.put("lat", it.optDouble("lat")).put("lng", it.optDouble("lng")) }
            outMatches.put(item)
        }
        val best = matches[0]
        val bestId = safeStr(best, "id")
        val bestName = safeStr(best, "fullname").ifBlank { safeStr(best, "name") }
        val out = JSONObject().put("ok", true).put("keyword", kw).put("matches", outMatches)
        if (children && bestId.isNotEmpty()) {
            val (cj, ce) = apiGet("/district/v1/getchildren", listOf("id" to bestId), key)
            if (ce == null) {
                val kids = flattenDistricts(cj?.optJSONArray("result"))
                val arr = JSONArray()
                for (k in kids) {
                    if (arr.length() >= 80) break
                    val item = JSONObject()
                        .put("name", safeStr(k, "fullname").ifBlank { safeStr(k, "name") })
                        .put("adcode", safeStr(k, "id"))
                    val lv = k.optInt("level", 0)
                    if (lv > 0) item.put("level", lv)
                    arr.put(item)
                }
                out.put("district", bestName).put("children_count", arr.length()).put("children", arr)
            }
        }
        return out.put("note", if (children)
            "matches 是搜到的区划（第一个最匹配）；children 是「$bestName」的下级区划（最多列 80 个）。用大白话回答，不用把 adcode 念给用户。"
        else "matches 是搜到的区划，第一个最匹配。用大白话回答。").toString()
    }

    // ================= 详细版（给大模型用）实现：map_pro_* =================
    // 复用上面的 apiGet / resolvePlace / resolveHere / normalize* 等底层逻辑，参数更全、返回字段更全。

    // ---------------- map_pro_search ----------------

    private fun proDoSearch(args: JSONObject, ctx: Context, key: String): String {
        val keyword = args.optString("keyword").trim()
        require(keyword.isNotEmpty()) { "需要 keyword（搜索关键词，单个词、最多 96 字节，如“加油站”“海底捞”）" }
        val city = args.optString("city").trim()
        val locSpec = args.optString("location").trim()
        val rectangle = args.optString("rectangle").trim()
        val radius = args.optInt("radius", 1000).coerceIn(10, 1000)
        val autoExtend = args.optInt("auto_extend", 1).coerceIn(0, 2)
        val pageSize = args.optInt("page_size", 10).coerceIn(1, 20)
        val pageIndex = args.optInt("page_index", 1).coerceAtLeast(1)
        val filter = args.optString("filter").trim()
        val orderByRaw = args.optString("orderby").trim().lowercase(Locale.ROOT)
        val getSubpois = args.optBoolean("get_subpois", false)

        val boundary: String
        val areaText: String
        var orderBy = ""
        if (rectangle.isNotEmpty()) {
            val nums = rectangle.replace("，", ",").split(",").map { it.trim().toDoubleOrNull() }
            if (nums.size != 4 || nums.any { it == null }) {
                return err("rectangle 格式应为 \"lat1,lng1,lat2,lng2\"（左下角纬度,经度,右上角纬度,经度），收到：$rectangle")
            }
            boundary = "rectangle(${fmt(nums[0]!!)},${fmt(nums[1]!!)},${fmt(nums[2]!!)},${fmt(nums[3]!!)})"
            areaText = "矩形范围：$rectangle"
            if (orderByRaw == "_distance") orderBy = "_distance"
        } else if (locSpec.isNotEmpty()) {
            val (place, e0) = resolvePlace(locSpec, city, ctx, key)
            if (place == null) return err("找不到搜索中心「$locSpec」：$e0")
            boundary = "nearby(${fmt(place.pt.lat)},${fmt(place.pt.lng)},$radius,${autoExtend.coerceIn(0, 1)})"
            areaText = "以「${placeText(place)}」为中心，周边 ${radius} 米内（auto_extend=${autoExtend.coerceIn(0, 1)}）"
            if (orderByRaw == "_distance") orderBy = "_distance"
        } else if (city.isNotEmpty()) {
            // 城市/省份名先换成 adcode（如“黑龙江”→230000），腾讯 region() 对省份名不一定认；已经是纯数字 adcode 就直接用
            val regionArg = if (city.all { it.isDigit() }) city else districtMatchOf(city, key)?.let { safeStr(it, "id") }.orEmpty().ifBlank { city }
            boundary = "region($regionArg,$autoExtend)"
            areaText = "城市/区域：$city（auto_extend=$autoExtend）"
        } else {
            val (ip, e0) = ipHere(key)
            if (ip == null) return err("需要 city（城市名/adcode）、location（\"here\" 或坐标）或 rectangle：没指定时想按网络 IP 定位，但失败了（$e0）")
            val c = ip.city.ifBlank { ip.province }
            if (c.isBlank()) return err("没指定城市，IP 也没定位出城市，请传 city 参数。")
            boundary = "region($c,1,${fmt(ip.lat)},${fmt(ip.lng)})"
            areaText = "城市：$c（未指定范围，按网络 IP 所在城市搜索）"
            if (orderByRaw == "_distance") orderBy = "_distance"
        }

        val params = ArrayList<Pair<String, String>>()
        params.add("keyword" to keyword)
        params.add("boundary" to boundary)
        params.add("page_size" to pageSize.toString())
        params.add("page_index" to pageIndex.toString())
        if (filter.isNotEmpty()) params.add("filter" to filter)
        if (orderBy.isNotEmpty()) params.add("orderby" to orderBy)
        if (getSubpois) params.add("get_subpois" to "1")
        val (json, e) = apiGet("/place/v1/search", params, key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until data.length()) {
            val o = data.optJSONObject(i) ?: continue
            val item = proPoiItem(o)
            if (getSubpois) {
                val subs = o.optJSONArray("sub_pois")
                if (subs != null && subs.length() > 0) {
                    val sa = JSONArray()
                    for (j in 0 until minOf(subs.length(), 10)) {
                        val s = subs.optJSONObject(j) ?: continue
                        val so = JSONObject().put("name", safeStr(s, "title")).put("address", safeStr(s, "address"))
                        val sl = s.optJSONObject("location")
                        if (sl != null) so.put("lat", sl.optDouble("lat")).put("lng", sl.optDouble("lng"))
                        sa.put(so)
                    }
                    if (sa.length() > 0) item.put("sub_pois", sa)
                }
            }
            out.put(item)
        }
        val total = json?.optInt("count", out.length()) ?: out.length()
        val note = if (out.length() == 0) {
            "没搜到「$keyword」。换个关键词/放宽 radius/改用 city 城市范围/去掉 filter 再试；page_index 别超范围。"
        } else {
            "共 $total 条匹配，当前第 $pageIndex 页。条目含 id（可给 map_pro_detail）、name、address、lat/lng（GCJ-02，纬度在前）、distance_m、tel、category、ad_info。用自己的话挑重点回答用户；筛选/排序条件已生效（${if (orderBy == "_distance") "按距离从近到远" else "综合排序"}）。"
        }
        return JSONObject().put("ok", true).put("keyword", keyword).put("boundary", boundary).put("area", areaText)
            .put("count", total).put("page_index", pageIndex).put("page_size", pageSize)
            .put("results", out).put("note", note).toString()
    }

    /** 把腾讯 POI 对象（search/suggest/explore 通用结构）转成详细版统一输出条目。 */
    private fun proPoiItem(o: JSONObject): JSONObject {
        val item = JSONObject()
        val id = safeStr(o, "id")
        if (id.isNotBlank()) item.put("id", id)
        item.put("name", safeStr(o, "title"))
        val addr = safeStr(o, "address")
        if (addr.isNotBlank()) item.put("address", addr)
        val loc = o.optJSONObject("location")
        if (loc != null) item.put("lat", loc.optDouble("lat")).put("lng", loc.optDouble("lng"))
        if (o.has("_distance")) item.put("distance_m", o.optInt("_distance"))
        val tel = safeStr(o, "tel")
        if (tel.isNotBlank()) item.put("tel", tel)
        val cat = safeStr(o, "category")
        if (cat.isNotBlank() && cat != "无") item.put("category", cat)
        val ad = o.optJSONObject("ad_info")
        if (ad != null) {
            val a = JSONObject()
            safeStr(ad, "province").takeIf { it.isNotBlank() }?.let { a.put("province", it) }
            safeStr(ad, "city").takeIf { it.isNotBlank() }?.let { a.put("city", it) }
            safeStr(ad, "district").takeIf { it.isNotBlank() }?.let { a.put("district", it) }
            safeStr(ad, "adcode").takeIf { it.isNotBlank() }?.let { a.put("adcode", it) }
            if (a.length() > 0) item.put("ad_info", a)
        }
        return item
    }

    // ---------------- map_pro_suggest ----------------

    private fun proDoSuggestion(args: JSONObject, ctx: Context, key: String): String {
        val keyword = args.optString("keyword").trim()
        require(keyword.isNotEmpty()) { "需要 keyword（用户输入的关键词/不完整地名，如“北京大”）" }
        val region = args.optString("region").trim()
        val regionFix = args.optBoolean("region_fix", false)
        val locSpec = args.optString("location").trim()
        val policy = args.optString("policy").trim()
        val filter = args.optString("filter").trim()
        val getSubpois = args.optBoolean("get_subpois", false)
        val getAd = args.optBoolean("get_ad", false)
        val pageSize = args.optInt("page_size", 10).coerceIn(1, 20)
        val pageIndex = args.optInt("page_index", 1).coerceAtLeast(1)

        val params = ArrayList<Pair<String, String>>()
        params.add("keyword" to keyword)
        if (region.isNotEmpty()) params.add("region" to region)
        if (regionFix) params.add("region_fix" to "1")
        if (locSpec.isNotEmpty()) {
            val pt = parsePt(locSpec)
            if (pt != null) params.add("location" to pt.text())
            else {
                val (p, _) = resolvePlace(locSpec, region, ctx, key)
                if (p != null) params.add("location" to p.pt.text())
            }
        }
        if (policy in setOf("0", "1", "10", "11")) params.add("policy" to policy)
        if (filter.isNotEmpty()) params.add("filter" to filter)
        if (getSubpois) params.add("get_subpois" to "1")
        if (getAd) params.add("get_ad" to "1")
        params.add("page_size" to pageSize.toString())
        params.add("page_index" to pageIndex.toString())
        val (json, e) = apiGet("/place/v1/suggestion", params, key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until data.length()) {
            val o = data.optJSONObject(i) ?: continue
            val item = proPoiItem(o)
            // suggestion 返回里行政区划字段是平铺的（adcode/province/city/district），不是 ad_info
            val ad = JSONObject()
            safeStr(o, "province").takeIf { it.isNotBlank() }?.let { ad.put("province", it) }
            safeStr(o, "city").takeIf { it.isNotBlank() }?.let { ad.put("city", it) }
            safeStr(o, "district").takeIf { it.isNotBlank() }?.let { ad.put("district", it) }
            safeStr(o, "adcode").takeIf { it.isNotBlank() }?.let { ad.put("adcode", it) }
            if (ad.length() > 0 && !item.has("ad_info")) item.put("ad_info", ad)
            out.put(item)
        }
        val note = if (out.length() == 0) {
            "没有匹配的提示词。可以换个说法，或加上 region（城市名）再试。"
        } else {
            "共 ${json?.optInt("count", out.length()) ?: out.length()} 条候选，按匹配度排序。把最可能的 1~3 个名称告诉用户确认；需要详情用返回的 id 调 map_pro_detail，需要路线就把 name 当 from/to。"
        }
        return JSONObject().put("ok", true).put("keyword", keyword)
            .put("count", json?.optInt("count", out.length()) ?: out.length())
            .put("results", out).put("note", note).toString()
    }

    // ---------------- map_pro_detail ----------------

    private fun proDoDetail(args: JSONObject, key: String): String {
        val raw = args.optString("id").trim()
        require(raw.isNotEmpty()) { "需要 id（POI ID，可用英文逗号分隔多个，最多 10 个；id 来自 map_pro_search / map_pro_suggest / map_pro_explore 的返回）" }
        val list = raw.replace("，", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(10)
        if (list.isEmpty()) return err("id 不能为空")
        val (json, e) = apiGet("/place/v1/detail", listOf("id" to list.joinToString(",")), key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until data.length()) {
            val o = data.optJSONObject(i) ?: continue
            out.put(proPoiItem(o))
        }
        val note = if (out.length() == 0) {
            "没查到详情：检查 id 是否从搜索结果原样复制的（不要手工拼/改）。"
        } else {
            "返回 ${out.length()} 个地点的详情（名称、地址、电话、分类、坐标、行政区划）。坐标可直接用于 map_pro_route / map_pro_weather。"
        }
        return JSONObject().put("ok", true).put("count", out.length()).put("results", out).put("note", note).toString()
    }

    // ---------------- map_pro_explore ----------------

    private fun proDoExplore(args: JSONObject, ctx: Context, key: String): String {
        val api = args.optString("api").trim().lowercase(Locale.ROOT).ifEmpty { "explore" }
        if (api != "explore" && api != "here") return err("api 只能是 explore（周边热门推荐，默认）或 here（地标+道路+近处 POI，侧重描述当前位置），收到：$api")
        val locSpec = args.optString("location").trim()
        if (locSpec.isEmpty()) return err("需要 location（\"here\"、\"lat,lng\" 或地点名），$api 必须给中心点")
        val city = args.optString("city").trim()
        val (place, e0) = resolvePlace(locSpec, city, ctx, key)
        if (place == null) return err("找不到中心点「$locSpec」：$e0")
        val radius = args.optInt("radius", 1000).coerceIn(200, 1000)
        val pageSize = args.optInt("page_size", 10).coerceIn(1, 20)
        val pageIndex = args.optInt("page_index", 1).coerceAtLeast(1)

        val params = ArrayList<Pair<String, String>>()
        params.add("boundary" to "nearby(${fmt(place.pt.lat)},${fmt(place.pt.lng)},$radius)")
        params.add("page_size" to pageSize.toString())
        params.add("page_index" to pageIndex.toString())
        val policy = args.optString("policy").trim()
        if (policy.isNotEmpty()) params.add("policy" to policy)
        val filter = args.optString("filter").trim()
        if (filter.isNotEmpty()) params.add("filter" to filter)
        if (args.optString("orderby").trim().lowercase(Locale.ROOT) == "_distance") params.add("orderby" to "_distance")
        if (args.optBoolean("short_address", false)) params.add("address_format" to "short")
        val (json, e) = apiGet("/place/v1/$api", params, key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until data.length()) {
            val o = data.optJSONObject(i) ?: continue
            out.put(proPoiItem(o))
        }
        val total = json?.optInt("count", out.length()) ?: out.length()
        val note = if (out.length() == 0) {
            "附近没有找到推荐地点。可以放宽 radius（最大 1000 米）、换个位置，或改用 map_pro_search 带关键词搜。"
        } else if (api == "here") {
            "here：以「${placeText(place)}」为中心 1 公里内的地标、道路与附近地点（共 $total 条）。适合回答“这是哪、周围有什么”；想找吃的/玩的用 explore 或 map_pro_search。"
        } else {
            "explore：以「${placeText(place)}」为中心 ${radius} 米内的热门地点推荐（共 $total 条，第 $pageIndex 页）。挑几个用大白话告诉用户（名称、地址、距离）。"
        }
        return JSONObject().put("ok", true).put("api", api)
            .put("center", placeText(place)).put("radius_m", radius)
            .put("count", total).put("page_index", pageIndex).put("page_size", pageSize)
            .put("results", out).put("note", note).toString()
    }

    // ---------------- map_pro_geocode ----------------

    private fun proDoGeocode(args: JSONObject, key: String): String {
        val address = args.optString("address").trim()
        require(address.isNotEmpty()) { "需要 address（要解析的地址文字，建议写全，如“北京市海淀区中关村大街1号”）" }
        val region = args.optString("region").trim().ifEmpty { args.optString("city").trim() }
        val policy = args.optString("policy").trim()
        val params = ArrayList<Pair<String, String>>()
        params.add("address" to address)
        if (region.isNotEmpty()) params.add("region" to region)
        if (policy == "1") params.add("policy" to "1")
        val (json, e) = apiGet("/geocoder/v1/", params, key)
        if (e != null) return err(e)
        val r = json?.optJSONObject("result") ?: return err("没有解析出结果：地址「$address」可能不够具体，可补全地址或加 region（城市名）。")
        val loc = r.optJSONObject("location") ?: return err("没有解析出坐标：地址「$address」可能不够具体，可补全地址或加 region。")
        val comp = r.optJSONObject("address_components") ?: r.optJSONObject("address_component")
        val ad = r.optJSONObject("ad_info")
        val deviation = r.optInt("deviation", 0)
        val level = r.optInt("level", 0)
        val out = JSONObject().put("ok", true)
            .put("title", safeStr(r, "title").ifBlank { address })
            .put("lat", loc.optDouble("lat")).put("lng", loc.optDouble("lng"))
        safeStr(comp, "province").takeIf { it.isNotBlank() }?.let { out.put("province", it) }
        safeStr(comp, "city").takeIf { it.isNotBlank() }?.let { out.put("city", it) }
        safeStr(comp, "district").takeIf { it.isNotBlank() }?.let { out.put("district", it) }
        safeStr(comp, "street").takeIf { it.isNotBlank() }?.let { out.put("street", it) }
        safeStr(comp, "street_number").takeIf { it.isNotBlank() }?.let { out.put("street_number", it) }
        safeStr(ad, "adcode").takeIf { it.isNotBlank() }?.let { out.put("adcode", it) }
        if (level > 0) out.put("level", level)
        if (r.has("reliability")) out.put("reliability", r.optInt("reliability"))
        if (deviation > 0) out.put("deviation_m", deviation)
        if (r.has("similarity")) out.put("similarity", r.optDouble("similarity"))
        val levelText = when (level) {
            1 -> "城市"; 2 -> "区县"; 3 -> "乡镇"; 7 -> "道路"; 9 -> "门址"; 10 -> "小区/大厦"; 11 -> "POI 点"; else -> ""
        }
        val note = buildString {
            if (levelText.isNotBlank()) append("解析级别：$levelText。")
            if (deviation > 1000) append("偏差约 ${deviation} 米，地址可能不够精确，建议用 map_pro_search 搜具体地名确认。")
            append("坐标 GCJ-02（纬度在前），可直接用于 map_pro_route / map_pro_weather / map_pro_regeocode。")
        }
        return out.put("note", note).toString()
    }

    // ---------------- map_pro_regeocode ----------------

    private fun proDoRegeocode(args: JSONObject, ctx: Context, key: String): String {
        val locSpec = args.optString("location").trim().ifEmpty { "here" }
        val pt: Pt
        var hereInfo: Here? = null
        if (isHere(locSpec)) {
            val (h, e) = resolveHere(ctx, key)
            if (h == null) return err(e ?: "获取当前位置失败")
            hereInfo = h
            pt = h.pt()
        } else {
            val p = parsePt(locSpec) ?: return err("location 需要 \"here\" 或 \"lat,lng\" 坐标（纬度在前），收到：$locSpec")
            pt = p
        }
        val getPoi = args.optBoolean("get_poi", true)
        val pageSize = args.optInt("page_size", 10).coerceIn(1, 20)
        val radius = args.optInt("radius", 1000).coerceIn(1, 5000)
        val policy = args.optString("policy").trim().let { if (it in setOf("1", "2", "3", "4", "5")) it else "1" }
        val orderBy = args.optString("orderby").trim().ifEmpty { "_distance" }
        val shortAddr = args.optBoolean("short_address", false)

        val params = ArrayList<Pair<String, String>>()
        params.add("location" to pt.text())
        params.add("get_poi" to if (getPoi) "1" else "0")
        if (getPoi) {
            val sb = StringBuilder()
            if (shortAddr) sb.append("address_format=short;")
            sb.append("radius=").append(radius).append(";policy=").append(policy).append(";page_size=").append(pageSize)
            if (orderBy.isNotEmpty()) sb.append(";orderby=").append(orderBy)
            params.add("poi_options" to sb.toString())
        }
        val (json, e) = apiGet("/geocoder/v1/", params, key)
        if (e != null) return err(e)
        val r = json?.optJSONObject("result") ?: return err("逆地址解析没有返回结果")

        val out = JSONObject().put("ok", true)
            .put("lat", fmt(pt.lat)).put("lng", fmt(pt.lng))
        // 注意：接口返回坐标字段在 result.location（保留原始精度）
        r.optJSONObject("location")?.let { out.put("lat", it.optDouble("lat")).put("lng", it.optDouble("lng")) }
        val comp = r.optJSONObject("address_component") ?: r.optJSONObject("address_components")
        val fa = r.optJSONObject("formatted_addresses")
        safeStr(r, "address").takeIf { it.isNotBlank() }?.let { out.put("address", it) }
        safeStr(fa, "recommend").takeIf { it.isNotBlank() }?.let { out.put("recommend", it) }
        safeStr(fa, "rough").takeIf { it.isNotBlank() }?.let { out.put("rough", it) }
        safeStr(fa, "standard_address").takeIf { it.isNotBlank() }?.let { out.put("standard_address", it) }
        safeStr(comp, "province").takeIf { it.isNotBlank() }?.let { out.put("province", it) }
        safeStr(comp, "city").takeIf { it.isNotBlank() }?.let { out.put("city", it) }
        safeStr(comp, "district").takeIf { it.isNotBlank() }?.let { out.put("district", it) }
        safeStr(comp, "street").takeIf { it.isNotBlank() }?.let { out.put("street", it) }
        safeStr(comp, "street_number").takeIf { it.isNotBlank() }?.let { out.put("street_number", it) }
        val ad = r.optJSONObject("ad_info")
        safeStr(ad, "adcode").takeIf { it.isNotBlank() }?.let { out.put("adcode", it) }
        safeStr(ad, "city_code").takeIf { it.isNotBlank() }?.let { out.put("city_code", it) }
        val ref = r.optJSONObject("address_reference")
        if (ref != null) {
            val refOut = JSONObject()
            for (f in listOf("famous_area", "business_area", "town", "landmark_l2", "street", "crossroad")) {
                val t = safeStr(ref.optJSONObject(f), "title")
                if (t.isNotBlank()) refOut.put(f, t)
            }
            if (refOut.length() > 0) out.put("address_reference", refOut)
        }
        if (getPoi) {
            val pois = r.optJSONArray("pois")
            val arr = JSONArray()
            if (pois != null) for (i in 0 until minOf(pois.length(), pageSize)) {
                val p = pois.optJSONObject(i) ?: continue
                val item = JSONObject()
                safeStr(p, "id").takeIf { it.isNotBlank() }?.let { item.put("id", it) }
                item.put("name", safeStr(p, "title"))
                safeStr(p, "address").takeIf { it.isNotBlank() }?.let { item.put("address", it) }
                safeStr(p, "category").takeIf { it.isNotBlank() && it != "无" }?.let { item.put("category", it) }
                if (p.has("_distance")) item.put("distance_m", p.optInt("_distance"))
                safeStr(p, "dir").takeIf { it.isNotBlank() }?.let { item.put("dir", it) }
                p.optJSONObject("location")?.let { item.put("lat", it.optDouble("lat")).put("lng", it.optDouble("lng")) }
                arr.put(item)
            }
            out.put("poi_count", r.optInt("poi_count", arr.length())).put("pois", arr)
        }
        if (hereInfo != null) {
            out.put("position_source", if (hereInfo.source == "gps") "gps（手机定位）" else "ip（网络 IP 定位，仅城市级）")
            if (hereInfo.source == "ip") out.put("position_note", "当前坐标来自 IP 定位，只精确到城市，回答时要说明是大概城市位置。")
        }
        return out.put("note", "recommend 是推荐的地址描述（最适合直接念给用户）；address 是标准地址；pois 是附近地点（含距离、方位）。用大白话回答“这里是哪、周围有什么”。").toString()
    }

    // ---------------- map_pro_route ----------------

    /** departure_time：兼容 Unix 秒时间戳和 "yyyy-MM-dd HH:mm[:ss]" 字符串；解析不了返回 0。 */
    private fun proDepartureTimestamp(args: JSONObject): Long {
        val raw = args.opt("departure_time")
        val s: String = when (raw) {
            null, JSONObject.NULL -> return 0
            is Number -> return if (raw.toLong() > 0) raw.toLong() else 0
            else -> raw.toString().trim()
        }
        if (s.isEmpty()) return 0
        s.toLongOrNull()?.let { return if (it > 0) it else 0 }
        val patterns = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/M/d H:mm", "yyyy-MM-dd'T'HH:mm")
        for (p in patterns) {
            val t = runCatching {
                java.text.SimpleDateFormat(p, Locale.CHINA).apply { isLenient = false }.parse(s)?.time
            }.getOrNull()
            if (t != null) return t / 1000
        }
        return 0
    }

    private fun proDoRoute(args: JSONObject, ctx: Context, key: String): String {
        val modeRaw = args.optString("mode").trim()
        val mode = normalizeMode(modeRaw.ifEmpty { "driving" })
            ?: return err("mode 只能是 driving 驾车 / walking 步行 / ebicycling 电动车 / bicycling 骑行 / transit 公交地铁，收到：$modeRaw")
        val fromSpec = args.optString("from").trim()
        val toSpec = args.optString("to").trim()
        require(fromSpec.isNotEmpty()) { "需要 from（起点：\"here\"、\"lat,lng\" 或地点名/地址）" }
        require(toSpec.isNotEmpty()) { "需要 to（终点：\"here\"、\"lat,lng\" 或地点名/地址）" }
        val city = args.optString("city").trim()
        val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
        if (from == null) return err("起点「$fromSpec」解析失败：$e1")
        val (to, e2) = resolvePlace(toSpec, city, ctx, key)
        if (to == null) return err("终点「$toSpec」解析失败：$e2")

        val params = ArrayList<Pair<String, String>>()
        params.add("from" to from.pt.text())
        params.add("to" to to.pt.text())

        val waypointNames = ArrayList<String>()
        var truncatedWp = 0
        if (mode == "driving") {
            val viaRaw = args.optString("waypoints").trim().ifEmpty { args.optString("via").trim() }
            if (viaRaw.isNotEmpty()) {
                val wps = ArrayList<Pt>()
                val allParts = viaRaw.replace("；", ";").split(";").map { it.trim() }.filter { it.isNotEmpty() }
                for ((idx, p) in allParts.withIndex()) {
                    if (wps.size >= 30) { truncatedWp = allParts.size - idx; break }
                    val (mid, em) = resolvePlace(p, city, ctx, key)
                    if (mid == null) return err("途经点「$p」解析失败：$em")
                    wps.add(mid.pt)
                    waypointNames.add(placeText(mid))
                }
                if (wps.isNotEmpty()) params.add("waypoints" to wps.joinToString(";") { it.text() })
            }
            if (args.optBoolean("waypoint_order", false)) params.add("waypoint_order" to "1")
            val dPolicy = normalizeDrivingPolicy(args.optString("policy"))
            if (dPolicy.isNotBlank()) params.add("policy" to dPolicy)
            args.optString("plate_number").trim().takeIf { it.isNotEmpty() }?.let { params.add("plate_number" to it) }
            if (args.optString("cartype").trim() == "1") params.add("cartype" to "1")
            args.optString("avoid_polygons").trim().takeIf { it.isNotEmpty() }?.let { params.add("avoid_polygons" to it) }
            val dep = proDepartureTimestamp(args)
            if (dep > 0) params.add("departure_time" to dep.toString())
            if (!args.has("get_mp") || args.optBoolean("get_mp", true)) params.add("get_mp" to "1")
        } else if (mode == "transit") {
            params.add("price_unit" to "1")
            val tPolicy = normalizeTransitPolicy(args.optString("policy"))
            if (tPolicy.isNotBlank()) params.add("policy" to tPolicy)
            val dep = proDepartureTimestamp(args)
            if (dep > 0) params.add("departure_time" to dep.toString())
            val rtRaw = args.optString("route_types").trim().uppercase(Locale.ROOT)
            if (rtRaw.isNotEmpty()) {
                val allowed = setOf("DEFAULT", "ONLY_WALKING", "ONLY_BICYCLING", "BICYCLING_TRANSIT")
                val parts = rtRaw.replace("，", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.isNotEmpty() && parts.all { it in allowed }) params.add("route_types" to parts.joinToString(","))
            }
        }
        val (json, e) = apiGet("/direction/v1/$mode/", params, key)
        if (e != null) return err(e)
        val routes = json?.optJSONObject("result")?.optJSONArray("routes")
        if (routes == null || routes.length() == 0) {
            return err("没有规划出路线：两地可能太近/太远，或这种出行方式不可达（步行、骑行单次距离有限制，公交一般限同城或相邻城市，跨城可考虑 transit 或 driving）。可换一种 mode 再试。")
        }
        val out = JSONObject().put("ok", true).put("mode", mode).put("mode_label", modeLabel(mode))
            .put("from", placeText(from)).put("to", placeText(to))
        if (waypointNames.isNotEmpty()) out.put("waypoints", JSONArray(waypointNames))
        if (truncatedWp > 0) out.put("waypoints_truncated", "途经点超过 30 个，只保留了前 30 个（腾讯接口上限）")
        val arr = JSONArray()
        val n = minOf(routes.length(), 3)
        for (i in 0 until n) {
            val r = routes.optJSONObject(i) ?: continue
            if (mode == "transit") arr.put(proTransitRoute(r)) else arr.put(proSimpleRoute(r))
        }
        out.put("routes", arr)
        val note = if (mode == "transit")
            "distance_m 米、duration_min 分钟、price_yuan 票价（元）；summary 是一条路线的一句话摘要，steps 是换乘明细（walk 步行 / bus 公交 / subway 地铁 / rail 火车）。routes 按推荐顺序最多 3 条，挑最合适的一条告诉用户怎么走；用户只问一句就答最推荐的，不要把所有方案全念一遍。"
        else
            "distance_m 米、duration_min 分钟（含路况估算）；驾车有 toll_yuan 过路费、traffic_lights 红绿灯数、（限行时）restricted、taxi_fare_yuan 打车估价；steps 是分步指令（带 distance_m）。routes 按推荐顺序最多 3 条，挑最合适的回答，步骤精简成几句，不要整段照搬。"
        return out.put("note", note).toString()
    }

    /** 驾车/步行/骑行/电动车路线的详细解读：在 simpleRoute 基础上加路段距离、动作、打车估价、限行。 */
    private fun proSimpleRoute(r: JSONObject): JSONObject {
        val out = JSONObject()
        out.put("distance_m", r.optInt("distance"))
        out.put("duration_min", r.optInt("duration"))
        val toll = r.optDouble("toll", 0.0)
        if (toll > 0) out.put("toll_yuan", toll)
        val tl = r.optInt("traffic_light_count", -1)
        if (tl >= 0) out.put("traffic_lights", tl)
        val tags = r.optJSONArray("tags")
        if (tags != null && tags.length() > 0) {
            val names = ArrayList<String>()
            for (i in 0 until tags.length()) {
                val t = tags.optString(i)
                if (t.isNotBlank()) names.add(tagLabel(t))
            }
            if (names.isNotEmpty()) out.put("tags", names.joinToString("、"))
        }
        r.optJSONObject("taxi_fare")?.let { tf ->
            if (tf.has("fare")) out.put("taxi_fare_yuan", tf.optDouble("fare"))
        }
        r.optJSONObject("restriction")?.let { rs ->
            if (rs.optInt("status", 0) == 1) {
                val arr = JSONArray()
                rs.optJSONArray("content")?.let { c ->
                    for (i in 0 until minOf(c.length(), 3)) c.optJSONObject(i)?.let { arr.put(safeStr(it, "title").ifBlank { safeStr(it, "desc") }) }
                }
                out.put("restricted", true)
                if (arr.length() > 0) out.put("restriction_info", arr)
            }
        }
        val steps = r.optJSONArray("steps")
        val arr = JSONArray()
        var omitted = 0
        if (steps != null) for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: continue
            val ins = safeStr(s, "instruction").ifBlank { safeStr(s, "road_name") }.trim()
            if (ins.isEmpty()) continue
            if (arr.length() >= 40) { omitted++; continue }
            val st = JSONObject().put("instruction", ins)
            val road = safeStr(s, "road_name")
            if (road.isNotBlank()) st.put("road", road)
            if (s.has("distance")) st.put("distance_m", s.optInt("distance"))
            val act = safeStr(s, "act_desc")
            if (act.isNotBlank() && act != "无") st.put("action", act)
            arr.put(st)
        }
        out.put("steps", arr)
        if (omitted > 0) out.put("steps_omitted", omitted)
        return out
    }

    /** 公交/地铁路线的详细解读：在 transitRoute 基础上加线路首末班时间、步行段距离。 */
    private fun proTransitRoute(r: JSONObject): JSONObject {
        val base = transitRoute(r)
        val steps = r.optJSONArray("steps") ?: return base
        val segs = JSONArray()
        val brief = ArrayList<String>()
        var walkTotal = 0
        for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: continue
            when (s.optString("mode").uppercase(Locale.ROOT)) {
                "WALKING" -> {
                    val d = s.optInt("distance")
                    walkTotal += d
                    val text = if (d >= 1) "步行约 ${d} 米" else "步行"
                    segs.put(JSONObject().put("type", "walk").put("text", text).put("distance_m", d))
                    brief.add(text)
                }
                "TRANSIT" -> {
                    val lines = s.optJSONArray("lines")
                    val ln = if (lines != null && lines.length() > 0) lines.optJSONObject(0) else null
                    if (ln != null) {
                        val vehicle = safeStr(ln, "vehicle").uppercase(Locale.ROOT)
                        val title = safeStr(ln, "title")
                        val geton = safeStr(ln.optJSONObject("geton"), "title")
                        val getoff = safeStr(ln.optJSONObject("getoff"), "title")
                        val toward = safeStr(ln.optJSONObject("destination"), "title")
                        val count = ln.optInt("station_count", 0)
                        val seg = JSONObject()
                            .put("type", when (vehicle) { "SUBWAY" -> "subway"; "RAIL" -> "rail"; else -> "bus" })
                            .put("line", title).put("from", geton).put("to", getoff).put("stations", count)
                        if (toward.isNotBlank()) seg.put("toward", toward)
                        val lp = ln.optInt("price", -1)
                        if (lp >= 0) seg.put("price_yuan", yuanNumber(lp))
                        safeStr(ln, "start_time").takeIf { it.isNotBlank() }?.let { seg.put("start_time", it) }
                        safeStr(ln, "end_time").takeIf { it.isNotBlank() }?.let { seg.put("end_time", it) }
                        val st = ln.optJSONArray("stations")
                        if (st != null && st.length() > 0) {
                            val sn = JSONArray()
                            for (j in 0 until minOf(st.length(), 30)) sn.put(safeStr(st.optJSONObject(j), "station_name"))
                            if (sn.length() > 0) seg.put("station_names", sn)
                        }
                        segs.put(seg)
                        brief.add("乘 $title（$geton 上车 → $getoff 下车，$count 站）")
                    }
                }
            }
        }
        base.put("summary", brief.joinToString(" → "))
        base.put("walk_total_m", walkTotal)
        base.put("steps", segs)
        return base
    }

    // ---------------- map_pro_distance ----------------

    private fun readSpecList(v: Any?): List<String> {
        val out = ArrayList<String>()
        when (v) {
            is JSONArray -> for (i in 0 until v.length()) {
                val s = v.optString(i).trim()
                if (s.isNotEmpty()) out.add(s)
            }
            is String -> v.replace("；", ";").split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.add(it) }
        }
        return out
    }

    private fun proDoDistance(args: JSONObject, ctx: Context, key: String): String {
        val allFrom = readSpecList(args.opt("from"))
        val allTo = readSpecList(args.opt("to"))
        if (allFrom.isEmpty()) return err("需要 from（起点，一个或多个，多个用英文分号隔开，如 \"here\" 或 \"福州站;东街口\"）")
        if (allTo.isEmpty()) return err("需要 to（终点，一个或多个，多个用英文分号隔开，如 \"福州站;东街口;福州大学旗山校区\"）")
        val fromSpecs = allFrom.take(10)
        val toSpecs = allTo.take(10)
        val modeRaw = args.optString("mode").trim().lowercase(Locale.ROOT)
        val mode = when (modeRaw) {
            "", "driving", "drive", "car", "驾车", "开车" -> "driving"
            "walking", "walk", "步行" -> "walking"
            "bicycling", "bike", "bicycle", "骑行", "自行车" -> "bicycling"
            "ebicycling", "ebike", "ebicycle", "电动车", "电瓶车" -> "ebicycling"
            "straight", "直线", "直线距离" -> "straight"
            else -> return err("mode 只能是 driving / walking / bicycling / ebicycling / straight，收到：$modeRaw")
        }
        val city = args.optString("city").trim()
        val fromPlaces = ArrayList<Place>()
        for (s in fromSpecs) {
            val (p, e) = resolvePlace(s, city, ctx, key)
            if (p == null) return err("起点「$s」解析失败：$e")
            fromPlaces.add(p)
        }
        val toPlaces = ArrayList<Place>()
        for (s in toSpecs) {
            val (p, e) = resolvePlace(s, city, ctx, key)
            if (p == null) return err("终点「$s」解析失败：$e")
            toPlaces.add(p)
        }
        val params = ArrayList<Pair<String, String>>()
        params.add("mode" to mode)
        params.add("from" to fromPlaces.joinToString(";") { it.pt.text() })
        params.add("to" to toPlaces.joinToString(";") { it.pt.text() })
        val pol = args.optString("policy").trim().uppercase(Locale.ROOT)
        if (pol == "PICKUP" || pol == "TRIP") params.add("policy" to pol)
        if (args.optBoolean("get_toll", false)) params.add("get_toll" to "1")
        val (json, e) = apiGet("/distance/v1/matrix", params, key)
        if (e != null) return err(e)
        val rows = json?.optJSONObject("result")?.optJSONArray("rows") ?: return err("距离计算没有返回结果")
        val arr = JSONArray()
        for (i in 0 until minOf(fromPlaces.size, rows.length())) {
            val row = rows.optJSONObject(i) ?: continue
            val els = row.optJSONArray("elements") ?: continue
            val targets = JSONArray()
            for (j in 0 until minOf(toPlaces.size, els.length())) {
                val el = els.optJSONObject(j) ?: continue
                val item = JSONObject().put("to", placeText(toPlaces[j]))
                val dist = el.optDouble("distance", -1.0)
                if (!dist.isNaN() && dist >= 0) {
                    item.put("distance_m", Math.round(dist).toInt())
                    if (dist >= 1000) item.put("distance_km", Math.round(dist / 100.0) / 10.0)
                }
                val dur = el.optInt("duration", -1)
                if (dur >= 0 && mode != "straight") item.put("duration_min", Math.max(1, Math.round(dur / 60.0).toInt()))
                if (el.has("toll")) item.put("toll_yuan", el.optDouble("toll"))
                if (el.optInt("status", 0) == 4) item.put("extra", "附近没有路，给的是直线距离")
                targets.put(item)
            }
            arr.put(JSONObject().put("from", placeText(fromPlaces[i])).put("targets", targets))
        }
        val out = JSONObject().put("ok", true).put("mode", mode).put("matrix", arr)
        if (allFrom.size > 10 || allTo.size > 10) out.put("truncated", "起点/终点最多各算 10 个（超出部分已截断）")
        return out.put("note", "matrix[i].targets[j] 是第 i 个起点 → 第 j 个终点的结果：distance_m 米、distance_km 公里、duration_min 分钟（接口秒换算）、toll_yuan 过路费（get_toll=true 时）。把用户关心的对应关系说清楚。").toString()
    }

    // ---------------- map_pro_district ----------------

    private fun proDoDistrict(args: JSONObject, key: String): String {
        val kw = args.optString("keyword").trim()
        val id = args.optString("id").trim()
        require(kw.isNotEmpty() || id.isNotEmpty()) { "需要 keyword（地名，如“福州”“台江区”）或 id（6 位 adcode，如 350000）" }
        val children = args.optBoolean("children", true)
        val out = JSONObject().put("ok", true)
        var bestId = id
        if (kw.isNotEmpty()) {
            val (json, e) = apiGet("/district/v1/search", listOf("keyword" to kw), key)
            if (e != null) return err(e)
            val matches = flattenDistricts(json?.optJSONArray("result"))
            if (matches.isEmpty()) return err("没查到行政区划「$kw」。换个说法试试（只写市/区县名，如“福州”“台江区”）。")
            val arr = JSONArray()
            for (i in 0 until minOf(matches.size, 10)) {
                val d = matches[i]
                val item = JSONObject()
                    .put("name", safeStr(d, "fullname").ifBlank { safeStr(d, "name") })
                    .put("adcode", safeStr(d, "id"))
                val lv = d.optInt("level", 0)
                if (lv > 0) item.put("level", lv)
                safeStr(d, "address").takeIf { it.isNotBlank() }?.let { item.put("address", it) }
                d.optJSONObject("location")?.let { item.put("lat", it.optDouble("lat")).put("lng", it.optDouble("lng")) }
                arr.put(item)
            }
            out.put("keyword", kw).put("matches", arr)
            bestId = safeStr(matches[0], "id")
            out.put("best_match", safeStr(matches[0], "fullname").ifBlank { safeStr(matches[0], "name") })
        }
        if (bestId.isNotEmpty()) {
            out.put("district_adcode", bestId)
            if (children) {
                val (cj, ce) = apiGet("/district/v1/getchildren", listOf("id" to bestId), key)
                if (ce != null) out.put("children_error", ce)
                else {
                    val kids = flattenDistricts(cj?.optJSONArray("result"))
                    val arr = JSONArray()
                    for (k in kids) {
                        if (arr.length() >= 100) break
                        val item = JSONObject()
                            .put("name", safeStr(k, "fullname").ifBlank { safeStr(k, "name") })
                            .put("adcode", safeStr(k, "id"))
                        val lv = k.optInt("level", 0)
                        if (lv > 0) item.put("level", lv)
                        k.optJSONObject("location")?.let { item.put("lat", it.optDouble("lat")).put("lng", it.optDouble("lng")) }
                        arr.put(item)
                    }
                    out.put("children_count", arr.length()).put("children", arr)
                }
            }
        }
        return out.put("note", "level：1 省 / 2 市 / 3 区县 / 4 街道乡镇；adcode 可用于搜索的 city 参数和 map_pro_weather；坐标是该区划的中心点。用大白话回答，不用念 adcode。").toString()
    }

    // ---------------- map_pro_weather ----------------

    private fun proDoWeather(args: JSONObject, ctx: Context, key: String): String {
        val typeRaw = args.optString("type").trim().lowercase(Locale.ROOT)
        val type = when (typeRaw) {
            "", "now", "realtime", "real", "实况", "实时", "当前", "现在" -> "now"
            "future", "forecast", "预报", "未来", "未来几天", "多天" -> "future"
            "hours", "hour", "hourly", "逐小时", "逐小时预报", "24小时", "24h" -> "hours"
            else -> return err("type 只能是 now（实况，默认）/ future（未来几天预报）/ hours（未来24小时逐小时），收到：$typeRaw")
        }
        val days = args.optInt("days", 4).coerceIn(1, 7)
        val locSpec = args.optString("location").trim()

        val params = ArrayList<Pair<String, String>>()
        var areaLabel = ""
        var hereSource = ""
        val fromHere = locSpec.isEmpty() || isHere(locSpec)
        if (fromHere) {
            val (h, e) = resolveHere(ctx, key)
            if (h == null) return err(e ?: "获取当前位置失败")
            hereSource = h.source
            areaLabel = listOf(h.province, h.city, h.district).filter { it.isNotBlank() }.joinToString("")
            params.add("location" to h.pt().text())
        } else if (locSpec.matches(Regex("^\\d{6}$"))) {
            params.add("adcode" to locSpec)
            areaLabel = locSpec
        } else {
            val pt = parsePt(locSpec)
            if (pt != null) {
                params.add("location" to pt.text())
                areaLabel = locSpec
            } else {
                val d = districtMatchOf(locSpec, key)
                if (d != null && safeStr(d, "id").isNotBlank()) {
                    params.add("adcode" to safeStr(d, "id"))
                    areaLabel = safeStr(d, "fullname").ifBlank { safeStr(d, "name") }
                }
                if (params.isEmpty()) {
                    val (geo, _, ge) = geocodeRaw(locSpec, "", key)
                    if (geo == null) return err("找不到地点「$locSpec」：$ge。location 可以填城市/区县名、adcode、\"here\" 或 \"lat,lng\"。")
                    params.add("location" to geo.pt.text())
                    areaLabel = locSpec
                }
            }
        }
        params.add("type" to type)
        if (type == "future" && days > 4) params.add("get_md" to "1")
        val afRaw = args.optString("added_fields").trim().lowercase(Locale.ROOT)
        val afWanted: List<String> = when {
            afRaw.isEmpty() -> when (type) { "now" -> listOf("alarm", "air"); "future" -> listOf("index", "air"); else -> listOf("air") }
            afRaw == "none" || afRaw == "无" -> emptyList()
            else -> afRaw.replace("，", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }
        val afAllowed = afWanted.filter {
            when (it) { "alarm" -> type == "now"; "index" -> type == "future"; "air" -> true; else -> false }
        }.distinct()
        if (afAllowed.isNotEmpty()) params.add("added_fields" to afAllowed.joinToString(","))

        val (json, e) = apiGet("/weather/v1/", params, key)
        if (e != null) return err(e)
        val result = json?.optJSONObject("result") ?: return err("天气接口没有返回数据")
        val out = JSONObject().put("ok", true).put("type", type)
        val whereText = if (fromHere) "当前位置" + (if (hereSource == "ip") "（网络 IP 定位，城市级）" else "") else areaLabel.ifBlank { locSpec }
        out.put("where", whereText)
        when (type) {
            "now" -> {
                val rt = result.optJSONArray("realtime")?.optJSONObject(0) ?: return err("天气接口没有返回实况数据")
                val infos = rt.optJSONObject("infos")
                val area = listOf(safeStr(rt, "province"), safeStr(rt, "city"), safeStr(rt, "district")).filter { it.isNotBlank() }.joinToString("")
                val m = JSONObject().put("area", area.ifBlank { areaLabel })
                if (infos != null) {
                    m.put("weather", safeStr(infos, "weather"))
                    if (infos.has("temperature")) m.put("temperature_c", infos.optDouble("temperature"))
                    val wd = safeStr(infos, "wind_direction")
                    val wp = safeStr(infos, "wind_power")
                    if (wd.isNotBlank() || wp.isNotBlank()) m.put("wind", (wd + " " + wp).trim())
                    if (infos.has("humidity")) m.put("humidity_percent", infos.optInt("humidity"))
                    if (infos.has("air_pressure")) m.put("air_pressure_hpa", infos.optInt("air_pressure"))
                }
                safeStr(rt, "update_time").takeIf { it.isNotBlank() }?.let { m.put("update_time", it) }
                rt.optJSONObject("air")?.let { air ->
                    val ao = JSONObject()
                    if (air.has("aqi")) ao.put("aqi", air.optInt("aqi"))
                    if (air.has("pm25")) ao.put("pm25", air.optInt("pm25"))
                    if (air.has("pm10")) ao.put("pm10", air.optInt("pm10"))
                    if (air.has("quality")) ao.put("quality", safeStr(air, "quality"))
                    if (ao.length() > 0) m.put("air", ao)
                }
                val alarms = rt.optJSONArray("alarms")
                if (alarms != null && alarms.length() > 0) {
                    val arr = JSONArray()
                    for (i in 0 until minOf(alarms.length(), 5)) {
                        val a = alarms.optJSONObject(i) ?: continue
                        val title = safeStr(a, "title").ifBlank { (safeStr(a, "type_name") + safeStr(a, "level_name") + "预警").trim() }
                        if (title.isNotBlank()) arr.put(JSONObject().put("title", title).put("level", safeStr(a, "level_name")).put("type", safeStr(a, "type_name")))
                    }
                    if (arr.length() > 0) m.put("alarms", arr)
                }
                out.put("realtime", m)
                out.put("note", "用大白话概括当前天气、温度、体感建议（要不要带伞/加衣）；有 alarms 预警一定要提醒；有 air 可顺便说空气质量。")
            }
            "future" -> {
                val fc = result.optJSONArray("forecast")?.optJSONObject(0) ?: return err("天气接口没有返回预报数据")
                val area = listOf(safeStr(fc, "province"), safeStr(fc, "city"), safeStr(fc, "district")).filter { it.isNotBlank() }.joinToString("")
                out.put("area", area.ifBlank { areaLabel })
                safeStr(fc, "update_time").takeIf { it.isNotBlank() }?.let { out.put("update_time", it) }
                val airMap = HashMap<String, JSONObject>()
                fc.optJSONArray("air")?.let { a ->
                    for (i in 0 until a.length()) {
                        val o = a.optJSONObject(i) ?: continue
                        val d = safeStr(o, "air_date")
                        if (d.isNotBlank()) {
                            val ao = JSONObject()
                            if (o.has("aqi")) ao.put("aqi", o.optInt("aqi"))
                            if (o.has("pm25")) ao.put("pm25", o.optInt("pm25"))
                            if (o.has("quality")) ao.put("quality", safeStr(o, "quality"))
                            if (ao.length() > 0) airMap[d] = ao
                        }
                    }
                }
                // 生活指数（indexes[]）：按日期分组，只保留前 8 条以免太长
                val indexMap = HashMap<String, JSONArray>()
                fc.optJSONArray("indexes")?.let { ix ->
                    for (i in 0 until ix.length()) {
                        val o = ix.optJSONObject(i) ?: continue
                        val d = safeStr(o, "date")
                        if (d.isBlank()) continue
                        val list = indexMap.getOrPut(d) { JSONArray() }
                        if (list.length() >= 8) continue
                        val name = safeStr(o, "name"); val level = safeStr(o, "level")
                        val desc = safeStr(o, "desc")
                        val item = JSONObject()
                        if (name.isNotBlank()) item.put("name", name)
                        if (level.isNotBlank()) item.put("level", level)
                        if (desc.isNotBlank()) item.put("advice", desc.take(60))
                        if (item.length() > 0) list.put(item)
                    }
                }
                val infos = fc.optJSONArray("infos")
                val arr = JSONArray()
                if (infos != null) for (i in 0 until minOf(infos.length(), days)) {
                    val d = infos.optJSONObject(i) ?: continue
                    val date = safeStr(d, "date")
                    val item = JSONObject().put("date", date).put("week", safeStr(d, "week"))
                    d.optJSONObject("day")?.let { day ->
                        val o = JSONObject().put("weather", safeStr(day, "weather"))
                        if (day.has("temperature")) o.put("temperature_c", day.optDouble("temperature"))
                        val wd = safeStr(day, "wind_direction"); val wp = safeStr(day, "wind_power")
                        if (wd.isNotBlank() || wp.isNotBlank()) o.put("wind", (wd + " " + wp).trim())
                        if (day.has("humidity")) o.put("humidity_percent", day.optInt("humidity"))
                        item.put("day", o)
                    }
                    d.optJSONObject("night")?.let { night ->
                        val o = JSONObject().put("weather", safeStr(night, "weather"))
                        if (night.has("temperature")) o.put("temperature_c", night.optDouble("temperature"))
                        val wd = safeStr(night, "wind_direction"); val wp = safeStr(night, "wind_power")
                        if (wd.isNotBlank() || wp.isNotBlank()) o.put("wind", (wd + " " + wp).trim())
                        item.put("night", o)
                    }
                    airMap[date]?.let { item.put("air", it) }
                    indexMap[date]?.let { if (it.length() > 0) item.put("indexes", it) }
                    arr.put(item)
                }
                out.put("forecast_days", arr)
                out.put("note", "按天用大白话概括天气和温度范围（白天/夜间）、会不会下雨、要不要带伞/加衣；indexes 是生活指数（穿衣/紫外线/洗车等），挑相关的说 1~2 条即可；air 是空气质量。不要逐字段念。")
            }
            "hours" -> {
                val fh = result.optJSONArray("forecast_hours")?.optJSONObject(0) ?: return err("天气接口没有返回逐小时数据")
                val area = listOf(safeStr(fh, "province"), safeStr(fh, "city"), safeStr(fh, "district")).filter { it.isNotBlank() }.joinToString("")
                out.put("area", area.ifBlank { areaLabel })
                safeStr(fh, "update_time").takeIf { it.isNotBlank() }?.let { out.put("update_time", it) }
                val infos = fh.optJSONArray("infos")
                val arr = JSONArray()
                if (infos != null) for (i in 0 until minOf(infos.length(), 24)) {
                    val h = infos.optJSONObject(i) ?: continue
                    val item = JSONObject().put("time", safeStr(h, "hour").take(16))
                    h.optJSONObject("info")?.let { info ->
                        item.put("weather", safeStr(info, "weather"))
                        if (info.has("temperature")) item.put("temperature_c", info.optDouble("temperature"))
                        val wd = safeStr(info, "wind_direction"); val wp = safeStr(info, "wind_power")
                        if (wd.isNotBlank() || wp.isNotBlank()) item.put("wind", (wd + " " + wp).trim())
                    }
                    arr.put(item)
                }
                out.put("hours", arr)
                out.put("note", "挑关键时段（什么时候下雨、降温、升温、风大）用大白话告诉用户，不用把 24 小时逐条念完。")
            }
        }
        if (fromHere && hereSource == "ip") {
            out.put("position_note", "当前位置来自网络 IP 定位，只精确到城市，回答时说明是大概城市。")
        }
        return out.toString()
    }

    // ---------------- map_pro_ip ----------------

    private fun proDoIp(args: JSONObject, key: String): String {
        val ip = args.optString("ip").trim()
        val params = ArrayList<Pair<String, String>>()
        if (ip.isNotEmpty()) params.add("ip" to ip)
        val (json, e) = apiGet("/location/v1/ip", params, key)
        if (e != null) return err(e)
        val r = json?.optJSONObject("result") ?: return err("IP 定位没有返回结果")
        val loc = r.optJSONObject("location")
        val ad = r.optJSONObject("ad_info")
        val out = JSONObject().put("ok", true)
        safeStr(r, "ip").takeIf { it.isNotBlank() }?.let { out.put("ip", it) }
        if (loc != null) out.put("lat", loc.optDouble("lat")).put("lng", loc.optDouble("lng"))
        safeStr(ad, "nation").takeIf { it.isNotBlank() }?.let { out.put("nation", it) }
        safeStr(ad, "province").takeIf { it.isNotBlank() }?.let { out.put("province", it) }
        safeStr(ad, "city").takeIf { it.isNotBlank() }?.let { out.put("city", it) }
        safeStr(ad, "district").takeIf { it.isNotBlank() }?.let { out.put("district", it) }
        safeStr(ad, "adcode").takeIf { it.isNotBlank() }?.let { out.put("adcode", it) }
        return out.put("note", "IP 定位只精确到城市级，坐标是当地行政中心位置，不代表设备真实位置；要精确位置请用 map_pro_regeocode（location=\"here\"）。").toString()
    }

    // ---------------- map_pro_translate ----------------

    private fun proDoTranslate(args: JSONObject, key: String): String {
        val locs = args.optString("locations").trim()
        require(locs.isNotEmpty()) { "需要 locations（坐标串，格式 \"lat1,lng1;lat2,lng2\"，最多 100 个，总长不超过 2048 字符）" }
        if (locs.length > 2048) return err("locations 太长（最多 2048 字符，最多 100 个坐标）")
        val fromRaw = args.optString("from").trim().lowercase(Locale.ROOT)
        val type = when (fromRaw) {
            "", "gps", "wgs84", "wgs-84", "type1", "1" -> "1"
            "sogou", "搜狗", "type2", "2" -> "2"
            "baidu", "bd09", "bd-09", "百度", "type3", "3" -> "3"
            "mapbar", "图吧", "type4", "4" -> "4"
            "sogou_mc", "搜狗墨卡托", "type6", "6" -> "6"
            else -> return err("from 只能是 gps（WGS-84，最常用）/ baidu（BD-09）/ sogou / mapbar / sogou_mc（也接受数字 1/2/3/4/6），收到：$fromRaw")
        }
        val cleaned = locs.replace("，", ",").replace("；", ";").replace(" ", "")
        val (json, e) = apiGet("/coord/v1/translate", listOf("locations" to cleaned, "type" to type), key)
        if (e != null) return err(e)
        val arr = json?.optJSONArray("locations") ?: return err("坐标转换没有返回结果")
        val outArr = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            outArr.put(JSONObject().put("lat", o.optDouble("lat")).put("lng", o.optDouble("lng")))
        }
        return JSONObject().put("ok", true).put("from", fromRaw.ifEmpty { "gps" }).put("to", "gcj02（腾讯）")
            .put("count", outArr.length()).put("locations", outArr)
            .put("note", "顺序与输入一一对应；这些坐标就是腾讯系工具通用的 GCJ-02 坐标，可直接给路线/逆地址/天气用。本接口只支持转入，不能反向转出。").toString()
    }

    // ---------------- 详细版扩展：可达圈 / 沿途搜 / 多边形检索 / AOI / 危险地点 / 未来ETA / 轨迹路况 / 静态图 ----------------

    /** 解腾讯路线规划返回的压缩坐标串（polyline）：前两个数是绝对 lat,lng，后面每个数是相对前前一个点的百万分之一差值。 */
    private fun decodeTencentPolyline(arr: JSONArray): List<Pt> {
        val coors = DoubleArray(arr.length())
        for (i in 0 until arr.length()) coors[i] = arr.optDouble(i, 0.0)
        for (i in 2 until coors.size) coors[i] = coors[i - 2] + coors[i] / 1_000_000.0
        val out = ArrayList<Pt>()
        var i = 0
        while (i + 1 < coors.size) {
            val lat = coors[i]; val lng = coors[i + 1]
            if (lat in -90.0..90.0 && lng in -180.0..180.0) out.add(Pt(lat, lng))
            i += 2
        }
        return out
    }

    /** 从 [lng,lat] 数组取一个点（GeoJSON 几何坐标是经度在前）。 */
    private fun geoPt(o: JSONArray?): Pt? {
        if (o == null || o.length() < 2) return null
        return Pt(o.optDouble(1), o.optDouble(0))
    }

    /** 均匀抽稀坐标点列（保留首尾），最多 maxPoints 个。 */
    private fun thinPts(pts: List<Pt>, maxPoints: Int): List<Pt> {
        if (pts.size <= maxPoints || maxPoints < 2) return pts
        val out = ArrayList<Pt>()
        val step = (pts.size - 1).toDouble() / (maxPoints - 1)
        for (i in 0 until maxPoints) out.add(pts[Math.round(i * step).toInt().coerceIn(0, pts.size - 1)])
        return out
    }

    /** 把一个轮廓点列做摘要：真实点数、bbox、简化后的 "lat,lng;..." 坐标串。 */
    private fun ringSummary(ring: List<Pt>, maxPoints: Int = 80): JSONObject {
        val o = JSONObject().put("points_total", ring.size)
        if (ring.isNotEmpty()) {
            val lats = ring.map { it.lat }; val lngs = ring.map { it.lng }
            o.put("bbox", JSONObject()
                .put("min_lat", lats.minOrNull() ?: 0.0).put("min_lng", lngs.minOrNull() ?: 0.0)
                .put("max_lat", lats.maxOrNull() ?: 0.0).put("max_lng", lngs.maxOrNull() ?: 0.0))
            val thin = thinPts(ring, maxPoints)
            o.put("points_used", thin.size)
            o.put("polygon", thin.joinToString(";") { it.text() })
        }
        return o
    }

    /** 解析 GeoJSON 风格几何（Polygon / MultiPolygon）：返回 (类型, 每个轮廓的摘要数组)。 */
    private fun polygonRings(geometry: JSONObject?, maxPointsPerRing: Int = 80): Pair<String, List<JSONObject>> {
        val type = geometry?.optString("type").orEmpty()
        val coords = geometry?.optJSONArray("coordinates") ?: return type to emptyList()
        val rings = ArrayList<List<Pt>>()
        fun collectRing(a: JSONArray?) {
            if (a == null) return
            val pts = ArrayList<Pt>()
            for (i in 0 until a.length()) geoPt(a.optJSONArray(i))?.let { pts.add(it) }
            if (pts.isNotEmpty()) rings.add(pts)
        }
        if (type.equals("Polygon", true)) {
            for (i in 0 until coords.length()) collectRing(coords.optJSONArray(i))
        } else if (type.equals("MultiPolygon", true)) {
            for (i in 0 until coords.length()) {
                val poly = coords.optJSONArray(i) ?: continue
                for (j in 0 until poly.length()) collectRing(poly.optJSONArray(j))
            }
        }
        return type to rings.map { ringSummary(it, maxPointsPerRing) }
    }

    /** 把用户给的路线/多边形点串解析成坐标列表：支持 "lat,lng;lat,lng"、单段 "lat,lng,lat,lng,…"、JSON 数组 ["lat,lng",…]。 */
    private fun parseRoutePoints(raw: String): List<Pt> {
        val s = raw.trim()
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<Pt>()
        if (s.startsWith("[")) {
            val arr = runCatching { JSONArray(s) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) parsePt(arr.optString(i))?.let { out.add(it) }
                return out
            }
        }
        val tokens = s.replace("；", ";").replace("\n", ";").replace("|", ";").split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.size == 1) {
            val parts = tokens[0].replace("，", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size >= 4 && parts.size % 2 == 0) {
                val pairs = ArrayList<Pt>()
                var ok = true
                var i = 0
                while (i < parts.size) {
                    val p = parsePt(parts[i] + "," + parts[i + 1])
                    if (p == null) { ok = false; break }
                    pairs.add(p); i += 2
                }
                if (ok) return pairs
            }
        }
        for (t in tokens) parsePt(t)?.let { out.add(it) }
        return out
    }

    /** 兼容 Unix 秒/毫秒、数字字符串、"yyyy-MM-dd HH:mm[:ss]"、"yyyy/M/d H:mm" 的时间解析；解析不了返回 0。 */
    private fun parseTimestampSpec(raw: Any?): Long {
        return when (raw) {
            null, JSONObject.NULL -> 0L
            is Number -> {
                val v = raw.toLong()
                (if (v > 1_000_000_000_000L) v / 1000 else v).coerceAtLeast(0L)
            }
            else -> {
                val s = raw.toString().trim()
                if (s.isEmpty()) return 0L
                s.toLongOrNull()?.let { v -> return (if (v > 1_000_000_000_000L) v / 1000 else v).coerceAtLeast(0L) }
                val patterns = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/M/d H:mm", "yyyy-MM-dd'T'HH:mm")
                for (p in patterns) {
                    val t = runCatching { java.text.SimpleDateFormat(p, Locale.CHINA).apply { isLenient = false }.parse(s)?.time }.getOrNull()
                    if (t != null) return t / 1000
                }
                0L
            }
        }
    }

    /** 解析一个轨迹点 "lat,lng" 或 "lat,lng,时间戳" 加入 out（经纬写反会自动纠正）。 */
    private fun parseTrackToken(t: String, out: MutableList<JSONArray>) {
        val parts = t.replace("，", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return
        val a = parts[0].toDoubleOrNull() ?: return
        val b = parts[1].toDoubleOrNull() ?: return
        if (a !in -90.0..90.0 || b !in -180.0..180.0) return
        val lat = if (a > 60 && b in 3.0..60.0) b else a
        val lng = if (a > 60 && b in 3.0..60.0) a else b
        val time = if (parts.size >= 3) parseTimestampSpec(parts[2]) else 0L
        out.add(JSONArray().put(lat).put(lng).put(time))
    }

    private fun trafficStatusLabel(st: Int): String = when (st) {
        0 -> "畅行"; 1 -> "缓行"; 2 -> "拥堵"; 3 -> "极度拥堵"; else -> "无路况"
    }

    // ---- map_pro_travel_range：等时/等距可达圈 ----

    private fun proDoTravelRange(args: JSONObject, ctx: Context, key: String): String {
        val locSpec = args.optString("location").trim()
        require(locSpec.isNotEmpty()) { "需要 location（出发点：\"here\"、\"lat,lng\" 或地点名）" }
        val city = args.optString("city").trim()
        val (from, e0) = resolvePlace(locSpec, city, ctx, key)
        if (from == null) return err("出发点「$locSpec」解析失败：$e0")
        val modeRaw = args.optString("mode").trim()
        val mode = normalizeMode(modeRaw.ifEmpty { "driving" })
            ?: return err("mode 只能是 driving 驾车 / walking 步行 / bicycling 骑行 / ebicycling 电动车 / transit 公交，收到：$modeRaw")
        val hasDist = args.has("distance") && !args.isNull("distance") && args.optString("distance").trim().isNotEmpty()
        val hasDur = args.has("duration") && !args.isNull("duration") && args.optString("duration").trim().isNotEmpty()
        if (!hasDist && !hasDur) return err("需要 distance（路面距离，米，50~30000）或 duration（耗时，分钟，10~60）其中一个。")
        val body = JSONObject().put("mode", mode)
            .put("location", JSONObject().put("lat", from.pt.lat).put("lng", from.pt.lng))
        var clampNote = ""
        if (hasDist) {
            val raw = args.optDouble("distance", 1000.0).let { if (it.isNaN()) 1000.0 else it }
            val d = raw.toInt().coerceIn(50, 30000)
            if (raw < 50 || raw > 30000) clampNote = "distance 超出范围 50~30000，已按 $d 处理。"
            body.put("distance", d)
        } else {
            val raw = args.optDouble("duration", 15.0).let { if (it.isNaN()) 15.0 else it }
            val d = raw.toInt().coerceIn(10, 60)
            if (raw < 10 || raw > 60) clampNote = "duration 超出范围 10~60，已按 $d 处理。"
            body.put("duration", d)
        }
        val dayType = args.optInt("day_type", 0).coerceIn(0, 1)
        if (dayType == 1 && (mode == "driving" || mode == "transit")) body.put("day_type", 1)
        val (json, e) = apiPostJson("/travel_range/v2/", body, key)
        if (e != null) return err("等时/等距可达圈查询失败：$e（这项属于高级付费服务，需要到 lbs.qq.com 控制台/商务合作开通）")
        val geo = json?.optJSONObject("result")?.optJSONObject("geometry")
            ?: return err("接口没有返回可达圈范围（result.geometry 为空）。")
        val (type, rings) = polygonRings(geo)
        if (rings.isEmpty()) return err("可达圈范围为空（这个出行方式在范围内可能算不出路网，或起点附近没有可通行道路）。")
        val out = JSONObject().put("ok", true).put("mode", mode).put("mode_label", modeLabel(mode))
            .put("from", placeText(from)).put("from_pt", from.pt.text())
        if (hasDist) out.put("distance_m", body.optInt("distance")) else out.put("duration_min", body.optInt("duration"))
        out.put("day_type", if (dayType == 1) "节假日" else "工作日")
        out.put("geometry_type", type.ifBlank { "Polygon" })
        out.put("ring_count", rings.size)
        out.put("rings", JSONArray(rings))
        if (clampNote.isNotEmpty()) out.put("range_note", clampNote)
        out.put("note", "这是从「${placeText(from)}」出发按${modeLabel(mode)}在指定${if (hasDist) "距离" else "时间"}内能到达的范围（多边形轮廓）。" +
            "rings[i].polygon 是 \"lat,lng;lat,lng;…\" 坐标串（已等间隔抽稀，points_total 是真实点数），可直接填给 map_pro_static 的 polygons 画图；" +
            "回答时用大白话描述范围大概覆盖到哪些方向/多大，不要把坐标念出来。若报权限/status 错误，说明 Key 未开通这项高级付费服务。")
        return out.toString()
    }

    // ---- map_pro_alongby：沿途搜索 ----

    private fun proDoAlongby(args: JSONObject, ctx: Context, key: String): String {
        val keyword = args.optString("keyword").trim()
        require(keyword.isNotEmpty()) { "需要 keyword（沿途搜什么，如“加油站”“服务区”“厕所”“充电站”）" }
        val city = args.optString("city").trim()
        val polyRaw = args.optString("polyline").trim()
        var pts: List<Pt>
        var routeNote: String
        if (polyRaw.isNotEmpty()) {
            pts = parseRoutePoints(polyRaw)
            if (pts.size < 2) return err("polyline 至少需要 2 个坐标点，格式 \"lat,lng;lat,lng;…\"（或 \"lat,lng,lat,lng,…\"）。")
            routeNote = "按传入的路线坐标串（${pts.size} 个点）"
        } else {
            val fromSpec = args.optString("from").trim()
            val toSpec = args.optString("to").trim()
            if (fromSpec.isEmpty() || toSpec.isEmpty()) return err("需要 polyline（路线坐标串），或者 from + to（工具会先规划驾车路线再沿途搜）。")
            val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
            if (from == null) return err("起点「$fromSpec」解析失败：$e1")
            val (to, e2) = resolvePlace(toSpec, city, ctx, key)
            if (to == null) return err("终点「$toSpec」解析失败：$e2")
            val params = ArrayList<Pair<String, String>>()
            params.add("from" to from.pt.text())
            params.add("to" to to.pt.text())
            val viaRaw = args.optString("waypoints").trim().ifEmpty { args.optString("via").trim() }
            if (viaRaw.isNotEmpty()) {
                val wps = ArrayList<Pt>()
                for (p in viaRaw.replace("；", ";").split(";").map { it.trim() }.filter { it.isNotEmpty() }) {
                    if (wps.size >= 30) break
                    val (mid, em) = resolvePlace(p, city, ctx, key)
                    if (mid == null) return err("途经点「$p」解析失败：$em")
                    wps.add(mid.pt)
                }
                if (wps.isNotEmpty()) params.add("waypoints" to wps.joinToString(";") { it.text() })
            }
            val (json, e) = apiGet("/direction/v1/driving/", params, key)
            if (e != null) return err("先规划驾车路线失败：$e")
            val route = json?.optJSONObject("result")?.optJSONArray("routes")?.optJSONObject(0)
                ?: return err("没有规划出驾车路线：起终点可能太近或不可达。")
            pts = decodeTencentPolyline(route.optJSONArray("polyline") ?: JSONArray())
            if (pts.size < 2) return err("驾车路线没有返回坐标点串。")
            routeNote = "先规划了「${placeText(from)}」→「${placeText(to)}」的驾车路线（${route.optInt("distance")} 米），取路线坐标"
        }
        // 接口限制：坐标约 350 个点、整条 URL 不超过 8KB → 按估算长度抽稀
        val fixedLen = BASE.length + "/place/v1/alongby?keyword=".length + enc(keyword).length + enc(key).length + 24
        var used = thinPts(pts, 320)
        var polyStr = used.joinToString(",") { it.text() }
        while (polyStr.length + fixedLen > 7900 && used.size > 2) {
            val next = (used.size * 0.8).toInt().coerceIn(2, used.size - 1)
            used = thinPts(pts, next)
            polyStr = used.joinToString(",") { it.text() }
        }
        val params2 = ArrayList<Pair<String, String>>()
        params2.add("keyword" to keyword)
        params2.add("polyline" to polyStr)
        val (json2, e2) = apiGet("/place/v1/alongby", params2, key)
        if (e2 != null) return err("沿途搜索失败：$e2（这项属于高级付费服务，需要到 lbs.qq.com 控制台/商务合作开通该接口）")
        val arr: JSONArray = when (val r = json2?.opt("result")) {
            is JSONArray -> r
            is JSONObject -> r.optJSONArray("data") ?: r.optJSONArray("list") ?: if (safeStr(r, "title").isNotBlank()) JSONArray().put(r) else JSONArray()
            else -> json2?.optJSONArray("data") ?: JSONArray()
        }
        val outArr = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            outArr.put(proPoiItem(o))
        }
        val count = json2?.optInt("count", outArr.length()) ?: outArr.length()
        val note = if (outArr.length() == 0)
            "这条路线两侧约 500 米内没搜到「$keyword」。可以换关键词（常用分类：加油站、充电站、服务区、厕所、停车场、便利店）或换一段路线再试。"
        else "共 $count 条。沿途搜的是整条路线两侧约 500 米范围，不按行驶先后排序；回答时挑顺路的重点说，可结合 distance_m 或地址判断离起点/终点远近。"
        return JSONObject().put("ok", true).put("keyword", keyword)
            .put("route", routeNote).put("route_points_total", pts.size).put("route_points_used", used.size)
            .put("count", count).put("results", outArr).put("note", note).toString()
    }

    // ---- map_pro_search_polygon：多边形检索 ----

    private fun proDoSearchPolygon(args: JSONObject, key: String): String {
        val keyword = args.optString("keyword").trim()
        require(keyword.isNotEmpty()) { "需要 keyword（在区域内搜什么，单个词，如“酒店”“便利店”）" }
        val polyRaw = args.optString("polygon").trim()
        require(polyRaw.isNotEmpty()) { "需要 polygon（多边形顶点坐标串 \"lat,lng;lat,lng;…\"，至少 3 个点）" }
        val pts = parseRoutePoints(polyRaw)
        if (pts.size < 3) return err("polygon 至少需要 3 个顶点，格式 \"lat,lng;lat,lng;lat,lng\"（纬经度用英文逗号，点之间用英文分号）。")
        if (pts.size > 100) return err("多边形顶点太多（${pts.size} 个），请精简到 100 个以内。")
        val filter = args.optString("filter").trim()
        val pageSize = args.optInt("page_size", 10).coerceIn(1, 20)
        val pageIndex = args.optInt("page_index", 1).coerceAtLeast(1)
        val params = ArrayList<Pair<String, String>>()
        params.add("polygon" to pts.joinToString(";") { it.text() })
        params.add("keyword" to keyword)
        if (filter.isNotEmpty()) params.add("filter" to filter)
        params.add("page_size" to pageSize.toString())
        params.add("page_index" to pageIndex.toString())
        val (json, e) = apiGet("/place/v1/search_by_polygon", params, key)
        if (e != null) return err(e)
        val data = json?.optJSONArray("data") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until data.length()) data.optJSONObject(i)?.let { out.put(proPoiItem(it)) }
        val total = json?.optInt("count", out.length()) ?: out.length()
        val note = if (out.length() == 0)
            "多边形范围内没搜到「$keyword」。换个关键词 / 去掉 filter / 检查多边形是否太小、是否跨城市或自相交再试。"
        else "共 $total 条匹配，当前第 $pageIndex 页（最多返回 200 条）。条目含 id（可给 map_pro_detail / map_pro_aoi）、name、address、lat/lng、distance_m、tel、category、ad_info。注意：多边形需面积 <30 平方公里、不能自相交、不跨城市。"
        return JSONObject().put("ok", true).put("keyword", keyword).put("polygon_points", pts.size)
            .put("count", total).put("page_index", pageIndex).put("page_size", pageSize)
            .put("results", out).put("note", note).toString()
    }

    // ---- map_pro_aoi：AOI 边界查询 ----

    private fun proDoAoi(args: JSONObject, key: String): String {
        val id = args.optString("id").trim()
        require(id.isNotEmpty()) { "需要 id（POI ID，从 map_pro_search / map_pro_suggest / map_pro_explore 的结果里原样复制）" }
        val (json, e) = apiGet("/place/v1/aoi", listOf("id" to id), key)
        if (e != null) return err("AOI 边界查询失败：$e（这项属于高级付费服务，需要到 lbs.qq.com 控制台/商务合作开通该接口）")
        val result = json?.optJSONObject("result")
        val data = result?.optJSONArray("data")
        if (data == null || data.length() == 0) return err("没查到 POI「$id」的 AOI 边界数据（可能 id 不对，或这个地点没有轮廓数据）。")
        val items = JSONArray()
        var noPolygon = 0
        for (i in 0 until data.length()) {
            val o = data.optJSONObject(i) ?: continue
            val item = proPoiItem(o)
            val polygon = o.optJSONObject("polygon")
            if (polygon != null) {
                val (type, rings) = polygonRings(polygon)
                item.put("geometry_type", type.ifBlank { "Polygon" })
                item.put("outline_count", rings.size)
                item.put("outlines", JSONArray(rings))
            } else {
                noPolygon++
                item.put("has_polygon", false)
            }
            items.put(item)
        }
        val note = if (items.length() > 0 && noPolygon == items.length())
            "查到了 POI 信息，但腾讯没有收录这个地方的 AOI 轮廓（has_polygon=false）。可以换一个更知名的地点 id 再试。"
        else "outlines[i].polygon 是轮廓点串 \"lat,lng;lat,lng;…\"（闭合轮廓，已等间隔抽稀，points_total 是真实点数，bbox 是外接矩形）。" +
            "可直接把 outlines[i].polygon 填给 map_pro_static 的 polygons 画出来，或给 map_pro_search_polygon 在轮廓内搜地点。回答时用大白话描述形状和大范围，不要念坐标。"
        return JSONObject().put("ok", true).put("count", items.length()).put("results", items).put("note", note).toString()
    }

    // ---- map_pro_danger：危险地点查询 ----

    private fun proDoDanger(args: JSONObject, ctx: Context, key: String): String {
        val locSpec = args.optString("location").trim()
        require(locSpec.isNotEmpty()) { "需要 location（搜索中心：\"here\"、\"lat,lng\" 或地点名）" }
        val city = args.optString("city").trim()
        val (center, e0) = resolvePlace(locSpec, city, ctx, key)
        if (center == null) return err("中心点「$locSpec」解析失败：$e0")
        val radius = args.optInt("radius", 1000).coerceIn(1, 3000)
        val (json, e) = apiGet("/dangerous_place/v1", listOf("location" to center.pt.text(), "radius" to radius.toString()), key)
        if (e != null) return err("危险地点查询失败：$e（这项属于付费功能，需要到 lbs.qq.com 申请开通）")
        val arr: JSONArray = when (val r = json?.opt("result")) {
            is JSONArray -> r
            is JSONObject -> r.optJSONArray("data") ?: r.optJSONArray("list") ?: JSONArray()
            else -> json?.optJSONArray("data") ?: JSONArray()
        }
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val item = proPoiItem(o)
            if (item.optString("name").isBlank()) {
                val nm = safeStr(o, "name").ifBlank { safeStr(o, "title") }
                if (nm.isNotBlank()) item.put("name", nm)
            }
            if (!item.has("distance_m") && o.has("distance")) item.put("distance_m", o.optInt("distance"))
            val typ = safeStr(o, "type").ifBlank { safeStr(o, "category") }
            if (typ.isNotBlank()) item.put("danger_type", typ)
            out.put(item)
        }
        val note = if (out.length() == 0)
            "「${placeText(center)}」周边 $radius 米内没查到危险地点。"
        else "共 ${out.length()} 条（最多约 10 条）。danger_type 是危险类型（如水系、加油站等），distance_m 是离中心点的距离（米）。回答时用大白话提醒用户附近有哪些危险地点/区域，不要念坐标。"
        return JSONObject().put("ok", true).put("center", placeText(center)).put("center_pt", center.pt.text())
            .put("radius_m", radius).put("count", out.length()).put("results", out).put("note", note).toString()
    }

    // ---- map_pro_future_eta：未来驾车 ETA ----

    private fun proDoFutureEta(args: JSONObject, ctx: Context, key: String): String {
        val fromSpec = args.optString("from").trim()
        val toSpec = args.optString("to").trim()
        require(fromSpec.isNotEmpty()) { "需要 from（起点：\"here\"、\"lat,lng\" 或地点名）" }
        require(toSpec.isNotEmpty()) { "需要 to（终点：\"here\"、\"lat,lng\" 或地点名）" }
        val city = args.optString("city").trim()
        val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
        if (from == null) return err("起点「$fromSpec」解析失败：$e1")
        val (to, e2) = resolvePlace(toSpec, city, ctx, key)
        if (to == null) return err("终点「$toSpec」解析失败：$e2")

        val times = ArrayList<Long>()
        val raw = args.opt("departure_times")
        when (raw) {
            null, JSONObject.NULL -> {}
            is JSONArray -> for (i in 0 until raw.length()) { val t = parseTimestampSpec(raw.opt(i)); if (t > 0) times.add(t) }
            is Number -> parseTimestampSpec(raw).takeIf { it > 0 }?.let { times.add(it) }
            else -> {
                val s = raw.toString().trim()
                if (s.isNotEmpty()) {
                    for (part in s.replace("；", ",").replace("，", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
                        val t = parseTimestampSpec(part)
                        if (t > 0) times.add(t)
                    }
                }
            }
        }
        if (times.isEmpty()) {
            // 默认：从现在起每 30 分钟一个，共 6 个（对齐到下一个整点/半点）
            val nowSec = System.currentTimeMillis() / 1000
            val base = ((nowSec / 1800) + 1) * 1800
            for (i in 0 until 6) times.add(base + i * 1800L)
        }
        val truncated = times.size > 12
        val useTimes = times.take(12).distinct()

        // 1) 先算驾车路线拿 route_id（is_cache=1 缓存算路结果）
        val params = ArrayList<Pair<String, String>>()
        params.add("from" to from.pt.text())
        params.add("to" to to.pt.text())
        params.add("added_fields" to "route_id")
        params.add("is_cache" to "1")
        params.add("get_mp" to "1")
        val (routeJson, e3) = apiGet("/direction/v1/driving/", params, key)
        if (e3 != null) return err("先规划驾车路线失败：$e3")
        val route = routeJson?.optJSONObject("result")?.optJSONArray("routes")?.optJSONObject(0)
            ?: return err("没有规划出驾车路线：起终点可能太近或不可达。")
        val routeId = safeStr(route, "route_id").ifBlank { safeStr(routeJson?.optJSONObject("result"), "route_id") }
        if (routeId.isBlank()) return err("驾车路线没有返回 route_id（请确认 Key 已开通「未来驾车 ETA」高级服务）。")

        // 2) 查未来 ETA
        val params2 = ArrayList<Pair<String, String>>()
        params2.add("route_id" to routeId)
        params2.add("departure_times" to useTimes.joinToString(","))
        val (etaJson, e4) = apiGet("/traffic_status/future_eta", params2, key)
        if (e4 != null) return err("未来驾车 ETA 查询失败：$e4（这项属于高级付费服务，需要到 lbs.qq.com 控制台/商务合作开通）")
        val arr = etaJson?.optJSONObject("result")?.optJSONArray("future_eta") ?: JSONArray()
        val outArr = JSONArray()
        val fmtTime: (Long) -> String = { ts ->
            java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(java.util.Date(ts * 1000))
        }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dep = o.optLong("departure_time", 0L)
            val dur = o.optInt("duration", 0)
            val item = JSONObject().put("departure_time", dep).put("depart_at", if (dep > 0) fmtTime(dep) else "")
                .put("duration_min", dur)
            if (dep > 0) item.put("eta_at", fmtTime(dep + dur * 60L))
            outArr.put(item)
        }
        val out = JSONObject().put("ok", true)
            .put("from", placeText(from)).put("to", placeText(to))
            .put("distance_m", route.optInt("distance")).put("now_duration_min", route.optInt("duration"))
            .put("route_id", routeId).put("results", outArr)
        if (truncated) out.put("times_truncated", "departure_times 最多 12 个，只取了前 12 个")
        out.put("note", "每个出发时刻 depart_at 对应的预估耗时 duration_min（分钟）和预计到达 eta_at；now_duration_min 是现在出发的耗时（不在 results 里）。回答时说清楚几点出发大概多久、比现在快还是慢；时间点间隔太近（<10 分钟）腾讯可能给出相同结果。")
        return out.toString()
    }

    // ---- map_pro_traffic_status：动态交通·轨迹路况（POST） ----

    private fun proDoTrafficStatus(args: JSONObject, ctx: Context, key: String): String {
        val modeRaw = args.optString("mode", "realtime").trim().lowercase(Locale.ROOT)
        val history = modeRaw == "history" || modeRaw == "0" || modeRaw == "历史" || modeRaw == "历史路况"
        val ts = if (history) parseTimestampSpec(args.opt("timestamp")) else 0L
        if (history && ts <= 0L) return err("mode=history 时需要 timestamp（查哪个时刻的路况：Unix 秒或 \"yyyy-MM-dd HH:mm\"，支持 3 个月内）。")
        val track = ArrayList<JSONArray>()
        val trackRaw = args.opt("track")
        if (trackRaw != null && trackRaw != JSONObject.NULL && trackRaw.toString().trim().isNotEmpty()) {
            if (trackRaw is JSONArray) {
                for (i in 0 until trackRaw.length()) {
                    when (val e = trackRaw.opt(i)) {
                        is JSONArray -> if (e.length() >= 2) track.add(JSONArray().put(e.optDouble(0)).put(e.optDouble(1)).put(if (e.length() > 2) parseTimestampSpec(e.opt(2)) else 0L))
                        is String -> parseTrackToken(e, track)
                    }
                }
            } else {
                val s = trackRaw.toString().replace("；", ";").replace("\n", ";")
                for (t in s.split(";").map { it.trim() }.filter { it.isNotEmpty() }) parseTrackToken(t, track)
            }
        }
        var routeDesc = ""
        if (track.isEmpty()) {
            val fromSpec = args.optString("from").trim()
            val toSpec = args.optString("to").trim()
            if (fromSpec.isEmpty() || toSpec.isEmpty()) return err("需要 track（轨迹点串 \"lat,lng\" 或 \"lat,lng,时间戳\"，多个用英文分号隔开），或者 from + to（会先规划驾车路线取路线点串）。")
            val city = args.optString("city").trim()
            val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
            if (from == null) return err("起点「$fromSpec」解析失败：$e1")
            val (to, e2) = resolvePlace(toSpec, city, ctx, key)
            if (to == null) return err("终点「$toSpec」解析失败：$e2")
            val (json, e) = apiGet("/direction/v1/driving/", listOf("from" to from.pt.text(), "to" to to.pt.text()), key)
            if (e != null) return err("先规划驾车路线失败：$e")
            val route = json?.optJSONObject("result")?.optJSONArray("routes")?.optJSONObject(0)
                ?: return err("没有规划出驾车路线：起终点可能太近或不可达。")
            val pts = decodeTencentPolyline(route.optJSONArray("polyline") ?: JSONArray())
            if (pts.isEmpty()) return err("驾车路线没有返回坐标点串。")
            for (p in thinPts(pts, 300)) track.add(JSONArray().put(p.lat).put(p.lng).put(0L))
            routeDesc = "先规划了「${placeText(from)}」→「${placeText(to)}」的驾车路线（${route.optInt("distance")} 米），取路线上的 ${track.size} 个点"
        }
        var usedTrack: List<JSONArray> = track
        if (track.size > 300) {
            val outList = ArrayList<JSONArray>()
            val step = (track.size - 1).toDouble() / 299.0
            for (i in 0 until 300) outList.add(track[Math.round(i * step).toInt().coerceIn(0, track.size - 1)])
            usedTrack = outList
        }
        val body = JSONObject().put("mode", if (history) 0 else 1)
        if (history) body.put("timestamp", ts)
        body.put("track", JSONArray(usedTrack))
        val (json, e) = apiPostJson("/traffic_status", body, key)
        if (e != null) return err("轨迹路况查询失败：$e（这项需要联系腾讯位置服务商务开通权限）")
        val data = json?.optJSONArray("data")
        if (data == null || data.length() == 0) return err("接口没有返回路况数据（data 为空，可能这条轨迹没匹配到道路）。")
        val segs = JSONArray()
        for (i in 0 until minOf(data.length(), 80)) {
            val e0 = data.opt(i)
            if (e0 is JSONArray) {
                // 文档示例为数组：[道路名, 道路类型, 速度, 拥堵评价, 经纬度点串]
                val speed = if (e0.length() > 2) e0.optDouble(2, -1.0) else -1.0
                val st = if (e0.length() > 3) e0.optInt(3, 4) else 4
                val seg = JSONObject().put("road", e0.optString(0)).put("road_type", e0.optString(1))
                    .put("status", st).put("status_label", trafficStatusLabel(st))
                if (speed >= 0) seg.put("speed_kmh", speed)
                seg.put("points_total", if (e0.length() > 4) e0.optString(4).split(";").count { it.isNotBlank() } else 0)
                segs.put(seg)
            } else if (e0 is JSONObject) {
                val speed = e0.optDouble("speed", -1.0)
                val st = e0.optInt("status", 4)
                val seg = JSONObject().put("road", safeStr(e0, "road_name")).put("road_type", safeStr(e0, "road_type"))
                    .put("status", st).put("status_label", trafficStatusLabel(st))
                if (speed >= 0) seg.put("speed_kmh", speed)
                val ps = safeStr(e0, "ponits_set").ifBlank { safeStr(e0, "points_set") }
                seg.put("points_total", ps.split(";").count { it.isNotBlank() })
                segs.put(seg)
            }
        }
        val out = JSONObject().put("ok", true).put("mode", if (history) "历史路况" else "实时路况")
        if (history) out.put("timestamp", ts)
        out.put("track_points", usedTrack.size)
        if (routeDesc.isNotEmpty()) out.put("route", routeDesc)
        out.put("segment_count", segs.length()).put("segments", segs)
        out.put("note", "segments 按轨迹经过的路段分段列出：road 道路名、road_type 道路类型、speed_kmh 路况速度（千米/小时）、status/status_label 拥堵评价（0 畅行 / 1 缓行 / 2 拥堵 / 3 极度拥堵 / 4 无路况）、points_total 该段经纬度点数。回答时说哪几段堵、大概多慢，不要念坐标。")
        return out.toString()
    }

    // ---- map_pro_static：静态图 ----

    /** 压缩坐标串（静态图 path 的 cmp:1 格式）：首点 "lat,lng" 绝对值，后面是相对前一点的百万分之一差值。 */
    private fun compressPath(pts: List<Pt>): String {
        if (pts.isEmpty()) return ""
        val n = pts.size
        val lat = LongArray(n) { Math.round(pts[it].lat * 1_000_000.0) }
        val lng = LongArray(n) { Math.round(pts[it].lng * 1_000_000.0) }
        val sb = StringBuilder()
        sb.append(fmt(pts[0].lat)).append(',').append(fmt(pts[0].lng))
        for (i in 1 until n) sb.append('|').append(lat[i] - lat[i - 1]).append(',').append(lng[i] - lng[i - 1])
        return sb.toString()
    }

    private fun proDoStatic(args: JSONObject, ctx: Context, key: String): String {
        val city = args.optString("city").trim()
        val maptypeRaw = args.optString("maptype", "roadmap").trim().lowercase(Locale.ROOT)
        val maptype = when (maptypeRaw) {
            "satellite", "卫星", "卫星图" -> "satellite"
            "hybrid", "卫星叠加路网", "混合" -> "hybrid"
            else -> "roadmap"
        }
        val zoomMax = if (maptype == "roadmap") 18 else 17
        val zoom = args.optInt("zoom", 13).coerceIn(4, zoomMax)
        val scale = if (args.optInt("scale", 2) == 1) 1 else 2
        var w = 600; var h = 400
        val sizeRaw = args.optString("size").trim().replace("×", "*").replace("x", "*").replace("X", "*")
        if (sizeRaw.isNotEmpty()) {
            val parts = sizeRaw.split("*").map { it.trim() }
            if (parts.size == 2) {
                parts[0].toIntOrNull()?.let { w = it }
                parts[1].toIntOrNull()?.let { h = it }
            }
        }
        val maxW = if (scale == 2) 900 else 1680
        val maxH = if (scale == 2) 900 else 1200
        w = w.coerceIn(50, maxW); h = h.coerceIn(50, maxH)
        var clipNote = ""

        // ---- markers ----
        val markerParams = ArrayList<String>()
        var markerTotal = 0
        var markersTruncated = false
        val sizeOk = setOf("large", "mid", "small", "tiny")
        val colorOk = setOf("black", "brown", "green", "purple", "yellow", "blue", "gray", "orange", "red", "white")
        fun styleOf(o: JSONObject?): String {
            val parts = ArrayList<String>()
            val size = o?.optString("size").orEmpty().trim().lowercase(Locale.ROOT)
            if (size in sizeOk) parts.add("size:$size")
            val color = o?.optString("color").orEmpty().trim().lowercase(Locale.ROOT)
            if (color in colorOk) parts.add("color:$color")
            val label = o?.optString("label").orEmpty().trim()
            if (label.isNotEmpty()) parts.add("label:" + label.take(1))
            return parts.joinToString("|")
        }
        fun addMarkers(style: String, pts: List<Pt>) {
            if (pts.isEmpty()) return
            val sb = StringBuilder()
            if (style.isNotEmpty()) sb.append(style).append('|')
            sb.append(pts.joinToString("|") { it.text() })
            markerParams.add(sb.toString())
        }
        val mk = args.opt("markers")
        if (mk != null && mk != JSONObject.NULL) {
            if (mk is JSONArray) {
                val grouped = LinkedHashMap<String, MutableList<Pt>>()
                for (i in 0 until mk.length()) {
                    val item = mk.opt(i)
                    if (item is JSONObject) {
                        var p: Pt? = null
                        if (item.has("lat") && item.has("lng")) {
                            val la = item.optDouble("lat", Double.NaN); val ln = item.optDouble("lng", Double.NaN)
                            if (!la.isNaN() && !ln.isNaN()) p = Pt(la, ln)
                        }
                        if (p == null) p = parsePt(item.optString("location").ifBlank { item.optString("point") })
                        if (p == null) continue
                        if (markerTotal >= 50) { markersTruncated = true; continue }
                        markerTotal++
                        val label = item.optString("label").trim()
                        if (label.isNotEmpty()) addMarkers(styleOf(item), listOf(p))
                        else grouped.getOrPut(styleOf(item)) { ArrayList() }.add(p)
                    } else if (item is String) {
                        parsePt(item)?.let { p ->
                            if (markerTotal >= 50) { markersTruncated = true } else {
                                markerTotal++
                                grouped.getOrPut("") { ArrayList() }.add(p)
                            }
                        }
                    }
                }
                for ((st, list) in grouped) if (list.isNotEmpty()) addMarkers(st, list)
            } else {
                val s = mk.toString().trim()
                if (s.contains(":")) {
                    markerParams.add(s)
                    markerTotal = 50
                } else {
                    val pts = parseRoutePoints(s)
                    if (pts.isNotEmpty()) { addMarkers("", thinPts(pts, 50)); markerTotal = minOf(pts.size, 50) }
                }
            }
        }

        // ---- polygons ----
        val polygonParams = ArrayList<String>()
        val pgRaw = args.optString("polygons").trim().ifEmpty { args.optString("polygon").trim() }
        if (pgRaw.isNotEmpty()) {
            if (pgRaw.contains(":")) {
                polygonParams.add(pgRaw)
            } else {
                val pts = parseRoutePoints(pgRaw)
                if (pts.size < 3) return err("polygons 至少需要 3 个顶点，格式 \"lat,lng|lat,lng|lat,lng\"（或带样式 \"border-color:0xff0000|border-width:2|fillcolor:0x0000ff33|lat,lng|…\"）。")
                val thin = thinPts(pts, 256)
                polygonParams.add(thin.joinToString("|") { it.text() })
            }
        }

        // ---- path（字符串样式 / 点串 / from+to 自动算驾车路线） ----
        val pathParams = ArrayList<String>()
        val pathRaw = args.optString("path").trim()
        if (pathRaw.isNotEmpty()) {
            if (pathRaw.contains(":") || pathRaw.startsWith("[")) {
                if (pathRaw.startsWith("[") && !pathRaw.contains(":")) {
                    val pts = parseRoutePoints(pathRaw)
                    if (pts.size >= 2) pathParams.add((if (pts.size > 60) "cmp:1|" else "") + (if (pts.size > 60) compressPath(thinPts(pts, 800)) else pts.joinToString("|") { it.text() }))
                } else {
                    pathParams.add(pathRaw)
                }
            } else {
                val pts = parseRoutePoints(pathRaw)
                if (pts.size < 2) return err("path 至少需要 2 个坐标点，格式 \"lat,lng|lat,lng|…\"（可加样式 \"color:0xff0000|weight:5|\"）。")
                val useCmp = pts.size > 60
                pathParams.add((if (useCmp) "cmp:1|" else "") + (if (useCmp) compressPath(thinPts(pts, 800)) else pts.joinToString("|") { it.text() }))
            }
        } else {
            val fromSpec = args.optString("from").trim()
            val toSpec = args.optString("to").trim()
            if (fromSpec.isNotEmpty() && toSpec.isNotEmpty()) {
                val (from, e1) = resolvePlace(fromSpec, city, ctx, key)
                if (from == null) return err("路线起点「$fromSpec」解析失败：$e1")
                val (to, e2) = resolvePlace(toSpec, city, ctx, key)
                if (to == null) return err("路线终点「$toSpec」解析失败：$e2")
                val (json, e) = apiGet("/direction/v1/driving/", listOf("from" to from.pt.text(), "to" to to.pt.text()), key)
                if (e != null) return err("画路线前先规划驾车路线失败：$e")
                val route = json?.optJSONObject("result")?.optJSONArray("routes")?.optJSONObject(0)
                    ?: return err("没有规划出驾车路线：起终点可能太近或不可达。")
                val pts = decodeTencentPolyline(route.optJSONArray("polyline") ?: JSONArray())
                if (pts.size < 2) return err("驾车路线没有返回坐标点串。")
                val thin = thinPts(pts, 800)
                pathParams.add("color:0x1583F4|weight:5|cmp:1|" + compressPath(thin))
            }
        }

        // ---- 中心点 ----
        val centerSpec = args.optString("center").trim()
        var centerStr = ""
        var centerName = ""
        if (centerSpec.isNotEmpty()) {
            val (p, e) = resolvePlace(centerSpec, city, ctx, key)
            if (p == null) return err("center「$centerSpec」解析失败：$e")
            centerStr = p.pt.text(); centerName = placeText(p)
        } else if (markerParams.isEmpty() && pathParams.isEmpty() && polygonParams.isEmpty() && args.optString("labels").trim().isEmpty()) {
            val (p, e) = resolvePlace("here", city, ctx, key)
            if (p == null) return err("没给 center，而且无法获取当前位置：$e")
            centerStr = p.pt.text(); centerName = placeText(p)
        }

        val params = ArrayList<Pair<String, String>>()
        if (centerStr.isNotEmpty()) {
            params.add("center" to centerStr)
            params.add("zoom" to zoom.toString())
        }
        params.add("size" to "$w*$h")
        if (scale == 2) params.add("scale" to "2")
        if (maptype != "roadmap") params.add("maptype" to maptype)
        for (m in markerParams) params.add("markers" to m)
        for (p in pathParams) params.add("path" to p)
        for (p in polygonParams) params.add("polygons" to p)
        args.optString("labels").trim().takeIf { it.isNotEmpty() }?.let { params.add("labels" to it) }

        val sb = StringBuilder("https://apis.map.qq.com/ws/staticmap/v2/?")
        for ((k, v) in params) sb.append(enc(k)).append('=').append(enc(v)).append('&')
        sb.append("key=").append(enc(key))
        val url = sb.toString()

        val client = ChatApi.buildClient(Store.config.proxy).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url(url).build()
        var bytes: ByteArray? = null
        var ct = ""
        var dlErr: String? = null
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.bytes() ?: ByteArray(0)
                ct = resp.header("Content-Type").orEmpty()
                val looksJson = ct.contains("json", true) || (body.isNotEmpty() && body[0] == '{'.code.toByte())
                when {
                    !resp.isSuccessful -> dlErr = "HTTP ${resp.code}：${String(body).take(160)}"
                    looksJson -> {
                        val text = String(body)
                        val j = runCatching { JSONObject(text) }.getOrNull()
                        dlErr = "腾讯位置服务返回错误：status=${j?.optInt("status", -1)} ${j?.optString("message").orEmpty()}" +
                            "（检查 Key 是否开通 WebServiceAPI / 静态图配额，或 center/zoom/markers/path/polygons 参数是否合法）"
                    }
                    body.isEmpty() -> dlErr = "返回了空内容"
                    else -> bytes = body
                }
            }
        } catch (e: Exception) {
            dlErr = "无法连接腾讯位置服务：" + (e.message ?: e.javaClass.simpleName)
        }
        val data = bytes
        if (data == null) return err(dlErr ?: "静态图下载失败")
        val isJpg = data.size > 2 && (data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0xD8
        val ext = if (isJpg || ct.contains("jpeg", true)) "jpg" else "png"
        val dir = File(ctx.filesDir, "generated").apply { mkdirs() }
        val file = File(dir, "map-${java.util.UUID.randomUUID()}.$ext")
        file.writeBytes(data)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val pxW = if (bounds.outWidth > 0) bounds.outWidth else w * scale
        val pxH = if (bounds.outHeight > 0) bounds.outHeight else h * scale
        val out = JSONObject().put("ok", true).put("shown_in_chat", true).put("media_id", file.name)
            .put("image_file", file.absolutePath)
            .put("size", "$w*$h").put("pixels", "${pxW}x${pxH}").put("zoom", zoom).put("maptype", maptype)
        if (centerStr.isNotEmpty()) out.put("center", if (centerName.isNotBlank()) "$centerName ($centerStr)" else centerStr)
        if (markerTotal > 0) out.put("markers", markerTotal)
        if (pathParams.isNotEmpty()) out.put("has_path", true)
        if (polygonParams.isNotEmpty()) out.put("has_polygons", true)
        if (markersTruncated) out.put("markers_truncated", "markers 最多 50 个，超出的已忽略")
        if (clipNote.isNotEmpty()) out.put("size_note", clipNote)
        out.put("note", "静态地图已生成，并在聊天里直接显示为图片（${pxW}×${pxH} 像素）。请直接告诉用户地图已画好、图上标了什么；不要重复调用，也不要编造图片 URL。")
        return out.toString()
    }

    // ---------------- 系统提示词用：当前位置（「高级功能 → 把当前位置发给模型」开关打开时才调用） ----------------

    private const val PROMPT_LOC_TTL_MS = 5 * 60_000L      // 拿到位置后 5 分钟内复用同一结果
    private const val PROMPT_LOC_FAIL_TTL_MS = 60_000L     // 没拿到时 1 分钟后再试，免得每条消息都白等
    @Volatile private var promptLocAt: Long = 0L
    @Volatile private var promptLocText: String? = null

    /** 设置保存后调用：清掉缓存，下条消息按新配置重新取位置。 */
    fun clearPromptLocationCache() {
        promptLocAt = 0L
        promptLocText = null
    }

    /**
     * 给系统提示词拼一段【当前位置】。会阻塞（定位最多等 3 秒 + 联网），只能在工作线程调用。
     * 顺序：有定位权限先用手机定位（有地图 Key 就逆地址解析出省市区/地址，没有就只给经纬度）；
     * 拿不到再按网络 IP 定位（需地图 Key，只到城市）；都没有返回 null（提示词里就不带位置）。
     */
    @Synchronized
    fun currentLocationPrompt(ctx: Context): String? {
        val now = System.currentTimeMillis()
        if (promptLocAt > 0L) {
            val ttl = if (promptLocText != null) PROMPT_LOC_TTL_MS else PROMPT_LOC_FAIL_TTL_MS
            if (now - promptLocAt < ttl) return promptLocText
        }
        val key = Store.config.mapApiKey.trim()
        var text: String? = null
        val g = gpsHere(ctx)
        if (g != null) {
            var province = ""
            var city = ""
            var district = ""
            var address = ""
            var recommend = ""
            if (key.isNotEmpty()) {
                val (json, _) = apiGet("/geocoder/v1/",
                    listOf("location" to Pt(g.latitude, g.longitude).text(), "get_poi" to "0"), key)
                val r = json?.optJSONObject("result")
                val comp = r?.optJSONObject("address_component")
                if (comp != null) {
                    province = safeStr(comp, "province")
                    city = safeStr(comp, "city")
                    district = safeStr(comp, "district")
                }
                if (r != null) {
                    address = safeStr(r, "address")
                    recommend = safeStr(r.optJSONObject("formatted_addresses"), "recommend")
                }
            }
            val region = listOf(province, city, district).filter { it.isNotBlank() }.joinToString("")
            val detail = recommend.ifBlank { address }
            text = buildString {
                append("【当前位置】用户当前所在位置：")
                if (region.isNotBlank()) append(region)
                if (detail.isNotBlank()) append("（").append(detail).append("）")
                if (region.isBlank()) append("（只有经纬度，具体地名未知）")
                append("，坐标 ").append(String.format(Locale.US, "%.6f,%.6f", g.latitude, g.longitude))
                append("（手机定位原始坐标 WGS-84，仅供大致参考）。")
                append("用户问本地天气、附近地点、出行路线等涉及位置的问题时以此为准；用户明确说自己在别处时，以用户说的为准。")
            }
        } else if (key.isNotEmpty()) {
            val (h, _) = ipHere(key)
            if (h != null) {
                val region = listOf(h.province, h.city, h.district).filter { it.isNotBlank() }.joinToString("")
                if (region.isNotBlank()) {
                    text = "【当前位置】根据网络 IP 推断，用户所在地区：$region（城市级，不是精确位置，可能只到城市）。" +
                        "用户问本地天气、附近地点、出行路线等涉及位置的问题时以此为准；用户明确说自己在别处时，以用户说的为准。"
                }
            }
        }
        promptLocText = text
        promptLocAt = now
        return text
    }

    // ---------------- 系统提示词用：地图技能使用指引（给模型看的选工具口诀，写短句 + 例子） ----------------

    /** 地图技能启用时追加到系统提示词：告诉模型什么时候用哪个 map_* 工具、参数怎么写。 */
    fun systemPromptSection(): String =
        "【地图】查地点、路线、天气、距离、导航时，必须调用 map_* 工具查真实数据，不要凭记忆编。地点直接填中文名（如“福州站”），当前位置填 \"here\"，不用先查坐标。如果工具列表里同时有 map_pro_*（详细版），优先用 map_pro_*，同一件事不要两套都调。\n" +
            "· 找地方（“附近哪有XX”“福州有哪些XX”）→ map_search：keyword=搜什么；附近填 location=\"here\"，某城市填 city=\"福州\"；只说“附近有什么好吃的/好玩的”→ keyword 不填 + location=\"here\"。\n" +
            "· 地址 ↔ 坐标：给地址问在哪 → map_geocode；“我在哪 / 这是什么地方” → map_regeocode（location=\"here\"）。\n" +
            "· 怎么走 / 多远 / 多久 / 坐什么车 → map_route：mode=driving 驾车 / walking 步行 / ebicycling 电动车 / bicycling 骑行 / transit 公交地铁，from、to 填地点名或 \"here\"。\n" +
            "· “导航去XX / 带我去XX”（真的跳到地图 App 开始导航）→ map_navigate。\n" +
            "· 天气（“今天 / 明天 / 这周天气怎么样”）→ map_weather：type=now 实况 / future 未来几天 / hours 未来24小时；location 填城市名或 \"here\"。\n" +
            "· 一个起点到多个终点分别多远 → map_distance：from=起点，to=多个终点用英文分号隔开。\n" +
            "· 查行政区划 / 下属区县街道 → map_district。\n" +
            "每次只调真正需要的工具；按工具返回的 note 回答，工具报错或没结果就照实说，不要编造。\n\n"

    /**
     * 「地图（详细版）」启用时追加到系统提示词：面向大模型的完整指引——
     * 工具清单 + 常用组合流程 + 坐标/位置约定 + 参数速查，让大模型能自己判断该用哪个、怎么传参、怎么转述。
     */
    fun proSystemPromptSection(): String =
        "【腾讯地图·详细版 map_pro_*】你有一套腾讯位置服务（WebService API）完整工具，覆盖地点搜索、输入提示、POI 详情、周边推荐、地址↔坐标、路线规划、距离矩阵、行政区划、天气、IP 定位、坐标转换、调起导航，以及可达圈、沿途搜索、多边形检索、AOI 边界、危险地点、未来驾车 ETA、轨迹路况、静态图。如果工具列表里同时有精简版 map_*，一律优先用本详细版 map_pro_*，不要同一件事两套都调。\n" +
            "通用原则：\n" +
            "1. 凡是和真实世界地点、路线、距离、天气、行政区划相关的问题，先调用对应工具拿真实数据再回答，禁止凭印象编地址/距离/时间/天气。\n" +
            "2. 坐标一律 \"纬度,经度\"（GCJ-02，腾讯坐标系）；手机 GPS 原始坐标是 WGS-84，可用 map_pro_translate（from=\"gps\"）转换。\n" +
            "3. 所有工具的 location/from/to/waypoints 都可以直接写中文地点名或地址（工具会自动解析成坐标），也可以写 \"lat,lng\"；写 \"here\" 表示用户当前位置（有定位权限用手机定位，否则退到 IP 定位——返回里 position_source/position_note 会注明，回答时如实说明是“大概城市”）。\n" +
            "4. 参数不确定时看每个工具的 description 和 properties（已写明取值范围、默认值和适用场景）；工具返回的 note 是在教你如何向用户转述，照它来。\n" +
            "5. 报错就按 error 提示修正参数重试一次（一次即可）；仍失败就如实告诉用户原因，不要硬编结果。不要重复调用同样参数的工具。\n" +
            "6. 【谨慎调用·高级/付费】以下 6 个工具属于腾讯“高级/付费服务”，是否免费、Key 是否已开通都不确定：map_pro_travel_range、map_pro_alongby、map_pro_aoi、map_pro_danger、map_pro_future_eta、map_pro_traffic_status。只有用户明确、强制要求时才调用（用户话里明确提到“可达圈/等时圈/沿途找/轮廓边界/危险地点/未来某时刻出发用时/查路况”这类需求，或明确同意调用）；禁止为了补充回答、主动推荐、顺手附带、展示地图而调用，也不要连环调用它们。用户没明确要求时，用普通工具（map_pro_search / map_pro_route / map_pro_distance / map_pro_static 等）替代或直接如实说明做不了。\n" +
            "工具选择速查：\n" +
            "· 按关键词找地方（某城市/某位置附近/矩形区域内）→ map_pro_search：keyword=单个关键词；范围三选一：city（城市名/adcode，可加 auto_extend）｜location（\"here\"/坐标/地点名）+ radius(10~1000米)｜rectangle（左下+右上坐标）；filter 可按分类筛选（如 category=美食、category=大学,中学），orderby=\"_distance\" 按距离排，page_size≤20、page_index 翻页。返回 id 可给 map_pro_detail 查详情，name 可直接当路线起点/终点。\n" +
            "· 地名模糊/只打了半个词，需要补全确认 → map_pro_suggest：keyword=输入内容，region=城市，region_fix=true 限定城市，location=\"here\" 让附近候选靠前，policy=1 收寄地址/3 网约车。\n" +
            "· 已有 POI id，想知道电话/详细地址/坐标 → map_pro_detail：id 最多 10 个逗号分隔。\n" +
            "· 不带关键词看附近有什么（“这附近有什么好吃的/好玩的/逛的/住的”）→ map_pro_explore：api=\"explore\"（默认，热门推荐）或 api=\"here\"（地标+道路+近处 POI，适合“我现在在哪、周围是什么”），location 必填，radius 200~1000 米，可加 filter（如 category=美食）。\n" +
            "· 文字地址 → 坐标/省市区街道 → map_pro_geocode：address 写全并加 region 城市最准；返回 level（1 城市/2 区县/3 乡镇/7 道路/9 门址/10 小区大厦/11 POI）、reliability、deviation_m（偏差大就用 map_pro_search 搜地名）。\n" +
            "· 坐标 → 地址/附近 POI → map_pro_regeocode：location=\"here\" 或 \"lat,lng\"；get_poi 默认 true；radius 1~5000 米；policy 1 默认/2 到家场景（精到楼栋）/3 出行/4 签到/5 位置共享；short_address=true 短地址。\n" +
            "· 怎么走/多远/多久/坐什么车 → map_pro_route：mode=driving（默认）/walking/ebicycling/bicycling/transit，from、to 填地点名或 \"here\"。驾车可加 waypoints（分号隔开的途经点）、policy（LEAST_TIME/REAL_TRAFFIC/LEAST_FEE/HIGHWAY_FIRST/AVOID_HIGHWAY/HIGHROAD_FIRST 等）、plate_number、departure_time、waypoint_order；公交可加 policy（LEAST_TIME/LEAST_TRANSFER/LEAST_WALKING/RECOMMEND + NO_SUBWAY/ONLY_SUBWAY/SUBWAY_FIRST）、departure_time、route_types。返回最多 3 条方案。\n" +
            "· 一个/多个起点到多个终点的距离时长（比路线更轻量）→ map_pro_distance：from、to 多个用英文分号隔开，mode=driving/walking/bicycling/ebicycling/straight，get_toll 可算过路费。只要两三个点之间的详细走法就用 map_pro_route。\n" +
            "· 查行政区划、某市下属区县、某区下属街道、地名的 adcode → map_pro_district：keyword=地名，或 id=6 位 adcode 直接列下级。\n" +
            "· 天气（实况/未来几天/24 小时逐小时）→ map_pro_weather：location=城市/区县名、adcode、\"here\" 或坐标（不填=当前位置）；type=now/future/hours；future 可加 days(1~7) 和 added_fields（index 生活指数、air 空气质量）；now 默认带 alarm 预警。\n" +
            "· 查某个 IP 的归属地 → map_pro_ip（不填 ip=本机出口 IP，只到城市级）。\n" +
            "· 坐标系转换（WGS-84/BD-09/搜狗/图吧 → 腾讯 GCJ-02）→ map_pro_translate。\n" +
            "· 用户明确要“导航去XX/带我去XX/打开地图导航”（真的跳转地图 App）→ map_pro_navigate：to 必填，app=amap（默认）/qq/baidu，mode 同上；成功后告诉用户已在哪家地图打开，不要重复调用。只是问怎么走用 map_pro_route。\n" +
            "· ⚠仅用户明确要求时：【等时/等距可达圈】（“从XX出发开车 15 分钟能到哪 / 步行 1 公里范围 / 30 分钟生活圈”）→ map_pro_travel_range：location 必填，mode 选出行方式，distance（米，50~30000）或 duration（分钟，10~60）二选一，day_type 0 工作日/1 节假日。返回 rings[i].polygon 多边形坐标串。\n" +
            "· ⚠仅用户明确要求时：【沿路找设施】（“从A开车去B路上哪有加油站/服务区/厕所”）→ map_pro_alongby：keyword=搜什么（加油站/充电站/服务区/厕所/停车场/便利店…），给 from+to（可加 waypoints）或直接给 polyline 坐标串；工具会先规划驾车路线再沿途搜（路线两侧约 500 米）。\n" +
            "· 在一个多边形范围内找地点（“这块区域里有哪些酒店/便利店”）→ map_pro_search_polygon：polygon=\"lat,lng;lat,lng;lat,lng\"（≥3 点、不自相交、面积 <30 平方公里、不跨城市），keyword 必填，可加 filter/page_size/page_index。\n" +
            "· ⚠仅用户明确要求时：【查某个地点（公园/大厦/小区/学校）的轮廓边界】→ map_pro_aoi：id=POI ID（来自 map_pro_search/suggest/explore）。返回 outlines[i].polygon 轮廓点串；没轮廓时 has_polygon=false。\n" +
            "· ⚠仅用户明确要求时：【查某位置周边潜在危险地点/区域（水系、加油站等）】→ map_pro_danger：location 必填，radius 1~3000 米（默认 1000），最多约 10 条。\n" +
            "· ⚠仅用户明确要求时：【未来开车用时】（“18:00 从A出发去B要多久 / 晚点走会不会快点”）→ map_pro_future_eta：from、to 必填，departure_times 最多 12 个未来时间（Unix 秒或 \"yyyy-MM-dd HH:mm\"，逗号隔开或数组；不填=现在起每 30 分钟一个共 6 个）；返回每个出发时刻的 duration_min。\n" +
            "· ⚠仅用户明确要求时：【查一条轨迹/道路的实时或历史路况】（堵不堵、哪段慢）→ map_pro_traffic_status：track=\"lat,lng;lat,lng\"（或给 from+to 自动取驾车路线），mode=realtime 实时（默认）/ history 历史（要 timestamp）；返回分段 road、speed_kmh、status_label。\n" +
            "· 要一张地图图片（“画张地图 / 把位置标在地图上 / 把路线或范围画出来发图”）→ map_pro_static：给 center+zoom（或 markers / path / polygons 之一，工具会自动取景），size 默认 \"600*400\"，maptype=roadmap/satellite/hybrid。markers 用对象数组 [{lat,lng,label:\"A\",color:\"red\",size:\"mid\"}] 或字符串；path 可直接给 from+to 自动画驾车路线；polygons 可直接填 map_pro_travel_range / map_pro_aoi 返回的 polygon。生成后图片会直接显示在聊天里，告诉用户地图已画好、标了什么即可，不要重复调用。\n" +
            "常用组合：\n" +
            "· 不知道坐标 → 先 map_pro_geocode（地址）或 map_pro_search（地名）拿 lat,lng/名称，再传给天气、路线等。\n" +
            "· “从 A 去 B，顺便去 C” → map_pro_route(driving, waypoints=\"C\") 一条搞定。\n" +
            "· 用户只给了模糊地名 → map_pro_suggest 确认全名 → 再 route/search。\n" +
            "· 以下组合只在用户明确要求时才走：先 map_pro_search 拿 id → map_pro_aoi 拿轮廓 polygon → map_pro_static(polygons=…) 画出区域；或 → map_pro_search_polygon 在轮廓内搜地点。\n" +
            "· 以下组合只在用户明确要求时才走：可达圈 → map_pro_travel_range 拿 rings[i].polygon → map_pro_static(polygons=…) 画出来；沿途搜 → map_pro_alongby(from,to,keyword=…) 或先 map_pro_route 拿路线再搜。\n" +
            "· 可达圈、沿途搜、AOI、危险地点、未来 ETA 属于高级/付费服务，轨迹路况需商务开通（是否免费不确定，所以仅用户明确要求才调）；报权限或 status 错误时如实告诉用户“这项需要去腾讯位置服务控制台/商务合作开通”，不要反复重试。\n" +
            "· 单个工具能解决的问题不要连环调一堆；但需要叠加信息时可以连续调用（例如先逆地址解析确认在哪，再查当地天气）。\n\n"
}
package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.utils.JsonInstant
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Deflater

data class BoardPreviewSample(
    val snapshot: BoardSnapshot,
    val blobs: Map<String, String>,
    val assets: Map<String, ByteArray> = emptyMap(),
    val supportedModes: List<String> = listOf("focus"),
    val defaultMode: String = "focus",
    val synthesizedParams: Map<String, JsonElement> = emptyMap(),
    val scriptPreviews: List<PackScriptPreview> = emptyList(),
    val error: String? = null,
) {
    val containsCustomScript: Boolean get() = scriptPreviews.isNotEmpty()
}

sealed interface BoardApplyTarget {
    data class Skin(val spec: BoardSkinSpec) : BoardApplyTarget
    data class Preset(val spec: BoardPresetSpec, val params: JsonObject = JsonObject(emptyMap())) : BoardApplyTarget
    data class Blueprint(val spec: BoardBlueprintSpec) : BoardApplyTarget
}

data class SafeApplyPlan(
    val ops: List<BoardOp>,
    val assets: Map<String, ByteArray> = emptyMap(),
    val requiresNewBoard: Boolean = false,
    val conflictReasons: List<String> = emptyList(),
    val allocatedPanelId: String? = null,
)

/**
 * Pure-Kotlin preview sample synthesizer and non-destructive apply planner for the Preset Preview
 * & Skin Lab (E2). Produces deterministic, genre-neutral sample state, in-memory placeholder PNGs,
 * and conflict-checked [BoardOp] batches without touching any persistent board files.
 */
object BoardPreviewSamples {
    const val PREVIEW_BOARD_ID = "__preview__"
    private const val SAMPLE_BANNER_NAME = "sample-banner.png"
    private const val SAMPLE_PORTRAIT_NAME = "sample-portrait.png"

    private val ASSET_NAME_REGEX = Regex("[\\w-][\\w.-]{0,79}")
    private val SAFE_DATA_IMAGE_URI =
        Regex("^data:image/(png|jpeg|webp|gif);base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)

    private val defaultSampleAssets: Map<String, ByteArray> by lazy {
        mapOf(
            SAMPLE_BANNER_NAME to buildGradientPng(64, 36, 46, 78, 126, 28, 42, 68),
            SAMPLE_PORTRAIT_NAME to buildGradientPng(48, 64, 96, 72, 134, 42, 54, 88),
        )
    }

    /** Neutral, genre-agnostic sample state covering every built-in preset binding. */
    fun buildSampleState(locale: Locale = Locale.getDefault()): JsonObject {
        val zh = locale.language.equals("zh", ignoreCase = true)
        fun t(cn: String, en: String) = if (zh) cn else en

        return buildJsonObject {
            put("title", t("观测站行动总览", "Outpost Overview"))
            putJsonArray("statusTags") {
                add(JsonPrimitive(t("信号稳定", "Signal Stable")))
                add(JsonPrimitive(t("阶段二", "Phase 2")))
            }
            putJsonArray("meters") {
                add(buildJsonObject {
                    put("label", t("体力", "Stamina"))
                    put("value", 78)
                    put("max", 100)
                    put("color", "#22C55E")
                })
                add(buildJsonObject {
                    put("label", t("专注", "Focus"))
                    put("value", 64)
                    put("max", 100)
                    put("color", "#3B82F6")
                })
                add(buildJsonObject {
                    put("label", t("压力", "Stress"))
                    put("value", 32)
                    put("max", 100)
                    put("color", "#F59E0B")
                })
            }
            putJsonObject("context") {
                put("title", t("旧港灯塔 · 二层观察室", "Old Harbor Lighthouse · Deck 2"))
                put("subtitle", t("细雨 · 潮位上升中", "Light Rain · Rising Tide"))
                put("time", t("第 2 日 21:15", "Day 2 · 21:15"))
                put("detail", t("无线电偶发杂音", "Radio intermittent"))
                put("color", "#3B82F6")
                put("banner", "asset:$SAMPLE_BANNER_NAME")
                putJsonArray("presentIds") {
                    add(JsonPrimitive("hero"))
                    add(JsonPrimitive("ally"))
                }
                putJsonArray("poi") {
                    add(buildJsonObject {
                        put("label", t("信号控制台", "Signal Console"))
                        put("summary", t("指示灯持续闪烁", "Indicator blinking"))
                        put("icon", "core-map-v1/place_pin")
                    })
                    add(buildJsonObject {
                        put("label", t("档案铁柜", "Archive Locker"))
                        put("summary", t("附有编号封条", "Sealed with serial tag"))
                        put("icon", "core-map-v1/key")
                    })
                }
                putJsonArray("exits") {
                    add(buildJsonObject {
                        put("label", t("前往螺旋梯", "Take Spiral Stairs"))
                        put("action", buildJsonObject { put("fill", t("沿着螺旋梯下到一楼大厅。", "Head down the spiral stairs.")) })
                    })
                    add(buildJsonObject {
                        put("label", t("查看露台", "Check Balcony"))
                        put("action", buildJsonObject { put("fill", t("推开露台门观察海面动静。", "Step onto the balcony.")) })
                    })
                }
            }
            putJsonObject("watch") {
                put("title", t("潮位倒计时", "High Tide Watch"))
                put("detail", t("距离封路还剩 2 格", "2 segments remaining"))
                put("value", 4)
                put("max", 6)
                put("status", t("警戒", "Alert"))
            }
            putJsonObject("goal") {
                put("title", t("校准海港信标", "Calibrate Harbor Beacon"))
                put("nextStep", t("获取备用频率晶体", "Locate spare frequency crystal"))
                put("done", 3)
                put("total", 5)
            }
            putJsonArray("goals") {
                add(buildJsonObject {
                    put("id", "g1")
                    put("title", t("校准海港信标", "Calibrate Harbor Beacon"))
                    put("group", t("进行中", "Active"))
                    put("progress", 60)
                    put("summary", t("已完成电路排查，待装入频率晶体。", "Circuit verified; crystal pending."))
                    putJsonArray("steps") {
                        add(buildJsonObject { put("text", t("恢复备用电源", "Restore backup power")); put("done", true) })
                        add(buildJsonObject { put("text", t("核对频段记录", "Verify frequency log")); put("done", true) })
                        add(buildJsonObject { put("text", t("安装备用晶体", "Install spare crystal")); put("done", false) })
                    }
                })
                add(buildJsonObject {
                    put("id", "g2")
                    put("title", t("联络岸上支援", "Contact Shore Support"))
                    put("group", t("已完成", "Done"))
                    put("progress", 100)
                    put("summary", t("已确认今晚 23:00 窗口期。", "Confirmed 23:00 relay window."))
                })
            }
            putJsonObject("flow") {
                put("step", 2)
                put("active", t("调查阶段", "Investigation"))
                put("points", 3)
                put("maxPoints", 4)
                putJsonArray("actions") {
                    add(buildJsonObject {
                        put("label", t("检视终端", "Inspect Console"))
                        put("fill", t("仔细检视信号控制台日志。", "Inspect the console logs."))
                        put("style", "primary")
                    })
                    add(buildJsonObject {
                        put("label", t("询问同伴", "Ask Partner"))
                        put("fill", t("向同伴核对刚才收到的频段。", "Check the frequency with partner."))
                    })
                }
            }
            putJsonObject("document") {
                put("title", t("值班交接摘录 #14", "Watch Handover #14"))
                put("subtitle", t("港务档案室 · 抄件", "Harbor Archive · Copy"))
                put("source", t("灯塔值班日志", "Lighthouse Log"))
                put("date", "10-14 19:40")
                put("body", t("夜间东南向偶有重复短脉冲，请勿直接关闭主继电器。", "Repeated short pulses from SE after dusk. Keep main relay online."))
                putJsonArray("actions") {
                    add(buildJsonObject {
                        put("label", t("引用记录", "Cite Entry"))
                        put("fill", t("对照值班交接摘录 #14 的时间点。", "Cross-check handover note #14."))
                    })
                }
            }
            putJsonArray("timeline") {
                add(buildJsonObject {
                    put("id", "ev1")
                    put("time", "20:10")
                    put("title", t("抵达旧港灯塔", "Arrived at Lighthouse"))
                    put("tag", t("行程", "Travel"))
                    put("text", t("在防波堤入口与向导汇合。", "Met the guide by the breakwater."))
                    put("color", "#3B82F6")
                })
                add(buildJsonObject {
                    put("id", "ev2")
                    put("time", "20:45")
                    put("title", t("截获异常脉冲", "Captured Pulse"))
                    put("tag", t("线索", "Clue"))
                    put("text", t("每隔三分钟重复一次相同呼号。", "Same callsign repeating every 3 min."))
                    put("color", "#F59E0B")
                })
            }
            putJsonObject("metrics") {
                putJsonArray("stats") {
                    add(buildJsonObject { put("label", t("电台讯噪", "SNR")); put("value", "18 dB") })
                    add(buildJsonObject { put("label", t("电力储备", "Power")); put("value", "84%") })
                    add(buildJsonObject { put("label", t("成员人数", "Crew")); put("value", "2") })
                }
                putJsonArray("gauges") {
                    add(buildJsonObject { put("label", t("信标校准", "Calibration")); put("value", 65); put("max", 100); put("color", "#3B82F6") })
                    add(buildJsonObject { put("label", t("电池余量", "Battery")); put("value", 84); put("max", 100); put("color", "#22C55E") })
                    add(buildJsonObject { put("label", t("潮位风险", "Tide Risk")); put("value", 48); put("max", 100); put("color", "#F59E0B") })
                }
                putJsonArray("logs") {
                    add(JsonPrimitive(t("21:05 · 备用发电机切换成功", "21:05 · Backup generator online")))
                    add(JsonPrimitive(t("21:12 · 二层观察窗风速上升", "21:12 · Wind gusting at deck 2")))
                }
            }
            putJsonObject("resources") {
                put("used", 6)
                put("capacity", 12)
                put("summary", t("携带基础检修工具与加密频谱卡。", "Carrying field tools and cipher card."))
            }
            putJsonArray("inventory") {
                add(buildJsonObject {
                    put("name", t("便携信号仪", "Field Analyzer"))
                    put("category", t("关键", "Key"))
                    put("count", 1)
                    put("icon", "core-map-v1/compass")
                    put("desc", t("可追踪 100 米内短波发射源。", "Tracks shortwave beacons within 100m."))
                })
                add(buildJsonObject {
                    put("name", t("维修钥匙串", "Service Keys"))
                    put("category", t("常用", "Common"))
                    put("count", 2)
                    put("icon", "core-map-v1/key")
                    put("desc", t("可开启配电箱与档案柜。", "Opens utility box and archive locker."))
                })
            }
            putJsonObject("_entities") {
                putJsonObject("hero") {
                    put("id", "hero")
                    put("name", t("林澈", "Lin Che"))
                    put("subtitle", t("外勤记录员", "Field Archivist"))
                    put("kind", "actor")
                    put("group", t("同行者", "Party"))
                    put("icon", "core-map-v1/hero")
                    put("color", "#3B82F6")
                    put("avatar", "asset:$SAMPLE_PORTRAIT_NAME")
                    put("summary", t("擅长整理现场细节与高频讯号分析。", "Specializes in site logs and signal analysis."))
                    putJsonArray("meters") {
                        add(buildJsonObject { put("label", t("体力", "Stamina")); put("value", 78); put("max", 100); put("color", "#22C55E") })
                        add(buildJsonObject { put("label", t("专注", "Focus")); put("value", 86); put("max", 100); put("color", "#3B82F6") })
                    }
                    putJsonArray("fields") {
                        add(buildJsonObject { put("label", t("当前位置", "Location")); put("value", t("二层观察室", "Deck 2")) })
                        add(buildJsonObject { put("label", t("携带器材", "Gear")); put("value", t("便携信号仪", "Analyzer")) })
                    }
                    putJsonArray("actions") {
                        add(buildJsonObject { put("label", t("核对笔记", "Review Notes")); put("fill", t("翻看随身记录本里的频段表。", "Check the frequency table.")) })
                    }
                }
                putJsonObject("ally") {
                    put("id", "ally")
                    put("name", t("沈岚", "Shen Lan"))
                    put("subtitle", t("港务机械师", "Harbor Engineer"))
                    put("kind", "actor")
                    put("group", t("同行者", "Party"))
                    put("icon", "core-map-v1/npc")
                    put("color", "#10B981")
                    put("summary", t("熟悉老旧灯塔线路与潮汐闸门维护。", "Knows the old lighthouse wiring and sluice gates."))
                    putJsonArray("meters") {
                        add(buildJsonObject { put("label", t("信任", "Trust")); put("value", 74); put("max", 100); put("color", "#10B981") })
                    }
                }
                putJsonObject("key_item") {
                    put("id", "key_item")
                    put("name", t("铜制频率卡", "Brass Cipher Card"))
                    put("subtitle", t("关键道具", "Key Item"))
                    put("kind", "item")
                    put("category", t("关键", "Key"))
                    put("count", 1)
                    put("icon", "core-map-v1/key")
                    put("summary", t("背面刻有 409.5 MHz 备用频点。", "Engraved with 409.5 MHz backup channel."))
                }
                putJsonObject("beacon") {
                    put("id", "beacon")
                    put("name", t("东堤中继塔", "East Pier Relay"))
                    put("subtitle", t("地标节点", "Landmark"))
                    put("kind", "place")
                    put("icon", "core-map-v1/place_pin")
                    put("color", "#F59E0B")
                    put("summary", t("位于防波堤尽头的老式金属中继站。", "Old metal relay tower at the end of the pier."))
                }
            }
            putJsonArray("_relations") {
                add(buildJsonObject {
                    put("from", "hero")
                    put("to", "ally")
                    put("label", t("协作搭档", "Partner"))
                    put("value", 78)
                    put("color", "#10B981")
                    put("summary", t("已共享值班日志与频段线索。", "Sharing handover logs and signal leads."))
                })
                add(buildJsonObject {
                    put("from", "hero")
                    put("to", "beacon")
                    put("label", t("目标地点", "Target"))
                    put("value", 60)
                    put("color", "#F59E0B")
                    put("summary", t("需要在涨潮前抵达检修。", "Needs calibration before high tide."))
                })
            }
            putJsonArray("artifacts") {
                add(buildJsonObject {
                    put("id", "art_1")
                    put("variant", "dossier")
                    put("title", t("港务维护卷宗 #07", "Harbor Dossier #07"))
                    put("subtitle", t("东堤中继检修记录", "East Pier Maintenance"))
                    put("serial", "RK-0409")
                    put("stamp", t("已核验", "VERIFIED"))
                    put("date", "2026-10-14")
                    put("body", t("三号配电箱曾在暴雨夜出现压降，建议优先检查绝缘接头。", "Junction box #3 lost voltage during the squall; inspect seals first."))
                    put("backNote", t("背面铅笔注记：备用晶体在二楼铁柜下层。", "Pencil note: spare crystal is in Deck 2 lower drawer."))
                    putJsonArray("tags") {
                        add(JsonPrimitive(t("电路", "Circuit")))
                        add(JsonPrimitive(t("东堤", "East Pier")))
                    }
                })
                add(buildJsonObject {
                    put("id", "art_2")
                    put("variant", "ticket")
                    put("title", t("旧港渡轮通行证", "Old Harbor Ferry Pass"))
                    put("subtitle", t("夜班接驳 · 单程", "Night Shuttle · Single"))
                    put("serial", "FP-2115")
                    put("stamp", t("有效", "VALID"))
                    put("date", "21:30")
                    put("body", t("凭此证可于南码头登船前往东堤。", "Valid for boarding at South Dock."))
                })
            }
            putJsonArray("clocks") {
                add(buildJsonObject {
                    put("id", "clk_tide")
                    put("label", t("潮位逼近", "Rising Tide"))
                    put("value", 4)
                    put("segments", 6)
                    put("detail", t("满格后堤道将暂时封闭", "Causeway floods when full"))
                })
                add(buildJsonObject {
                    put("id", "clk_relay")
                    put("label", t("信标校准", "Beacon Sync"))
                    put("value", 2)
                    put("segments", 4)
                    put("detail", t("每完成一项检修推进 1 格", "Advance 1 per completed check"))
                })
            }
            putJsonArray("channels") {
                add(buildJsonObject {
                    put("id", "ch_ops")
                    put("name", t("岸台联络", "Shore Ops"))
                    put("freq", "409.5 MHz")
                    put("status", t("在线", "Online"))
                    put("signal", 4)
                    put("unread", 1)
                    putJsonArray("messages") {
                        add(buildJsonObject {
                            put("from", t("岸台值守", "Shore Desk"))
                            put("side", "left")
                            put("text", t("收到你们的定位，23:00 前保持该频段畅通。", "Copy your position. Keep this channel clear until 23:00."))
                            put("time", "21:08")
                        })
                        add(buildJsonObject {
                            put("from", t("林澈", "Lin Che"))
                            put("side", "right")
                            put("text", t("明白，正在二层核对中继日志。", "Roger, checking the relay logs on deck 2."))
                            put("time", "21:11")
                        })
                    }
                    putJsonArray("quickReplies") {
                        add(JsonPrimitive(t("确认收到", "Copy that")))
                        add(JsonPrimitive(t("请求复核频点", "Confirm frequency")))
                    }
                })
            }
            putJsonObject("clues") {
                put("summary", t("两处异常脉冲均指向东堤中继塔的备用频点。", "Both pulse logs point to the East Pier backup channel."))
                putJsonArray("notes") {
                    add(buildJsonObject {
                        put("id", "n1")
                        put("title", t("异常短脉冲", "Short Pulse"))
                        put("text", t("每 3 分钟在 409.5 MHz 重复一次。", "Repeats every 3 min on 409.5 MHz."))
                        put("kind", "signal")
                        put("x", 16)
                        put("y", 20)
                    })
                    add(buildJsonObject {
                        put("id", "n2")
                        put("title", t("铜制频率卡", "Cipher Card"))
                        put("text", t("背面刻痕与记录频点完全一致。", "Engraved channel matches pulse log."))
                        put("kind", "item")
                        put("entityId", "key_item")
                        put("x", 58)
                        put("y", 42)
                    })
                }
                putJsonArray("links") {
                    add(buildJsonObject {
                        put("from", "n1")
                        put("to", "n2")
                        put("tone", "red")
                        put("label", t("频点吻合", "Match"))
                    })
                }
            }
            putJsonArray("links") {
                add(buildJsonObject { put("from", "n1"); put("to", "n2"); put("label", t("频点吻合", "Match")) })
            }
            val radarObj = buildJsonObject {
                put("title", t("综合评估", "Profile Radar"))
                put("subtitle", t("外勤状态", "Field Readiness"))
                putJsonArray("axes") {
                    add(buildJsonObject { put("label", t("观察", "Observe")); put("value", 84); put("max", 100) })
                    add(buildJsonObject { put("label", t("工程", "Tech")); put("value", 72); put("max", 100) })
                    add(buildJsonObject { put("label", t("沟通", "Social")); put("value", 68); put("max", 100) })
                    add(buildJsonObject { put("label", t("机动", "Agility")); put("value", 62); put("max", 100) })
                    add(buildJsonObject { put("label", t("意志", "Resolve")); put("value", 79); put("max", 100) })
                }
                putJsonArray("tags") {
                    add(JsonPrimitive(t("冷静记录", "Methodical")))
                    add(JsonPrimitive(t("夜视适应", "Night Adapted")))
                }
                putJsonArray("details") {
                    add(buildJsonObject { put("label", t("优势领域", "Strength")); put("value", t("讯号与档案检索", "Signals & Archives")) })
                }
            }
            put("stats", radarObj)
            put("radar", radarObj)

            val turnObj = buildJsonObject {
                put("round", 2)
                put("active", "t1")
                putJsonArray("entries") {
                    add(buildJsonObject {
                        put("id", "t1")
                        put("name", t("林澈", "Lin Che"))
                        put("score", 18)
                        put("entityId", "hero")
                        put("hp", 24)
                        put("maxHp", 30)
                    })
                    add(buildJsonObject {
                        put("id", "t2")
                        put("name", t("沈岚", "Shen Lan"))
                        put("score", 14)
                        put("entityId", "ally")
                        put("hp", 20)
                        put("maxHp", 22)
                    })
                }
                putJsonArray("resources") {
                    add(buildJsonObject { put("label", t("行动点", "AP")); put("value", 2); put("max", 3) })
                    add(buildJsonObject { put("label", t("灵感", "Edge")); put("value", 1); put("max", 2) })
                }
                putJsonArray("dice") {
                    add(buildJsonObject { put("expr", "1d20+4"); put("total", 17); put("label", t("信号解析", "Signal Check")) })
                }
                put("note", t("下一顺位将执行线路接通检定。", "Next turn performs relay sync check."))
            }
            put("turn", turnObj)
            put("initiative", turnObj)

            putJsonObject("outline") {
                put("title", t("第二幕 · 潮汐信标", "Act II · Tidal Beacon"))
                put("stage", t("调查推进", "Investigation"))
                put("goal", t("在 23:00 涨潮封路前恢复东堤中继站。", "Restore East Pier relay before 23:00 high tide."))
                putJsonArray("threads") {
                    add(buildJsonObject { put("title", t("备用频率晶体去向", "Spare Crystal Lead")); put("tag", t("主线", "Main")); put("color", "#3B82F6") })
                    add(buildJsonObject { put("title", t("夜班渡轮时刻", "Night Ferry Window")); put("tag", t("时限", "Timed")); put("color", "#F59E0B") })
                }
                putJsonArray("notes") {
                    add(buildJsonObject { put("text", t("铁柜下层贴有黄色检修封条。", "Lower drawer carries a yellow seal.")); put("tag", t("现场", "Site")) })
                }
                putJsonArray("reminders") {
                    add(buildJsonObject { put("text", t("23:00 与岸台二次报时", "23:00 radio check-in")); put("tag", t("提醒", "Due")) })
                }
            }
            putJsonObject("tray") {
                put("selectedEntityId", "hero")
            }
            putJsonArray("quickNotes") {
                add(buildJsonObject { put("text", t("备用频点：409.5 MHz", "Backup freq: 409.5 MHz")); put("tag", t("频段", "Freq")) })
            }
            putJsonArray("quickActions") {
                add(buildJsonObject {
                    put("label", t("扫描频段", "Scan Band"))
                    put("fill", t("使用便携信号仪扫描 409.5 MHz 附近。", "Scan around 409.5 MHz."))
                    put("icon", "core-map-v1/compass")
                    put("color", "#3B82F6")
                })
                add(buildJsonObject {
                    put("label", t("翻查铁柜", "Check Locker"))
                    put("fill", t("用维修钥匙打开二层档案铁柜。", "Unlock the deck 2 archive locker."))
                    put("icon", "core-map-v1/key")
                    put("color", "#10B981")
                })
            }
            putJsonArray("quickItems") {
                add(buildJsonObject {
                    put("name", t("便携信号仪", "Analyzer"))
                    put("count", 1)
                    put("icon", "core-map-v1/compass")
                    put("fill", t("开启便携信号仪确认方位。", "Activate field analyzer."))
                })
                add(buildJsonObject {
                    put("name", t("铜制频率卡", "Cipher Card"))
                    put("count", 1)
                    put("icon", "core-map-v1/key")
                    put("fill", t("拿出铜制频率卡比对刻度。", "Compare the brass cipher card."))
                })
            }
            putJsonObject("mediaSlots") {
                putJsonObject("scene_banner") {
                    put("src", "asset:$SAMPLE_BANNER_NAME")
                    put("caption", t("雨夜中的旧港灯塔与东堤海岸线", "Old harbor lighthouse in night rain"))
                    put("prompt", t("细雨中的海港灯塔外景，柔焦暖光", "Harbor lighthouse in light rain, warm lantern glow"))
                    put("status", "ready")
                }
            }
            putJsonArray("gallery") {
                add(buildJsonObject {
                    put("src", "asset:$SAMPLE_BANNER_NAME")
                    put("caption", t("旧港外景", "Harbor View"))
                    put("tag", t("场景", "Scene"))
                })
                add(buildJsonObject {
                    put("src", "asset:$SAMPLE_PORTRAIT_NAME")
                    put("caption", t("林澈 · 档案照", "Lin Che · Portrait"))
                    put("tag", t("人物", "Actor"))
                    put("entityId", "hero")
                })
            }
            putJsonObject("map") {
                put("layer", "1F")
                put("currentId", "m1")
                putJsonArray("markers") {
                    add(buildJsonObject { put("id", "m1"); put("label", t("观察室", "Deck 2")); put("x", 30); put("y", 44); put("icon", "core-map-v1/place_pin") })
                    add(buildJsonObject { put("id", "m2"); put("label", t("东堤中继", "East Relay")); put("x", 72); put("y", 58); put("icon", "core-map-v1/npc"); put("entityId", "ally") })
                }
                putJsonArray("paths") {
                    add(buildJsonObject { put("from", "m1"); put("to", "m2") })
                }
                putJsonArray("nearbyEntityIds") {
                    add(JsonPrimitive("hero"))
                    add(JsonPrimitive("ally"))
                }
                putJsonArray("exits") {
                    add(buildJsonObject { put("label", t("前往东堤", "To East Pier")); put("fill", t("沿防波堤前往东堤中继塔。", "Walk to East Pier relay.")) })
                }
            }
            putJsonArray("_map_units") {
                add(buildJsonObject {
                    put("id", "u_grid")
                    put("layerId", "1F")
                    put("entityId", "hero")
                    put("label", t("林澈", "Lin"))
                    put("x", 2)
                    put("y", 2)
                    put("icon", "core-map-v1/hero")
                })
                add(buildJsonObject {
                    put("id", "u_free")
                    put("layerId", "main")
                    put("entityId", "hero")
                    put("label", t("林澈", "Lin"))
                    put("x", 32)
                    put("y", 46)
                    put("icon", "core-map-v1/hero")
                })
                add(buildJsonObject {
                    put("id", "u_hex")
                    put("layerId", "region")
                    put("entityId", "hero")
                    put("label", t("林澈", "Lin"))
                    put("q", 2)
                    put("r", 2)
                    put("icon", "core-map-v1/hero")
                })
            }
        }
    }

    /**
     * Synthesizes valid sample values for every required parameter without a default (P1-3),
     * plus rich visual defaults for image presets whose `src`/`entityId` are optional.
     */
    fun synthesizeSampleParams(preset: BoardPresetSpec, locale: Locale = Locale.getDefault()): JsonObject {
        val out = linkedMapOf<String, JsonElement>()
        val localized = BoardPresetCompiler.localize(preset, locale)
        for ((key, spec) in localized.params) {
            val hasDefault = spec.default != null && spec.default !is JsonNull
            if (!hasDefault && spec.required) {
                out[key] = synthesizeValueForParam(key, spec)
            }
        }
        // Enrich optional image presets so preview renders a real in-memory sample asset.
        if (preset.category.equals("image", ignoreCase = true)) {
            if ("entityId" in localized.params && "entityId" !in out &&
                localized.params["entityId"]?.default == null &&
                (preset.id.contains("portrait", ignoreCase = true) || preset.id.contains("photo", ignoreCase = true))
            ) {
                out["entityId"] = JsonPrimitive("hero")
            } else if ("src" in localized.params && "src" !in out && localized.params["src"]?.default == null) {
                out["src"] = JsonPrimitive("asset:$SAMPLE_BANNER_NAME")
            }
        }
        return JsonObject(out)
    }

    private fun synthesizeValueForParam(key: String, spec: BoardPresetParamSpec): JsonElement {
        if (spec.enum.isNotEmpty()) return spec.enum.first()
        val kLow = key.lowercase()
        return when (spec.type.lowercase()) {
            "entityid" -> JsonPrimitive("hero")
            "asset" -> JsonPrimitive("asset:$SAMPLE_BANNER_NAME")
            "color" -> JsonPrimitive("#3B82F6")
            "boolean" -> JsonPrimitive(true)
            "integer" -> {
                var n = (spec.min?.toLong() ?: 1L).coerceAtLeast(1L)
                spec.max?.toLong()?.let { if (n > it) n = it }
                JsonPrimitive(n)
            }
            "number" -> {
                var n = spec.min ?: 1.0
                spec.max?.let { if (n > it) n = it }
                JsonPrimitive(n)
            }
            "array" -> {
                if (key == "focalPoint") {
                    JsonArray(listOf(JsonPrimitive(0.5), JsonPrimitive(0.28)))
                } else {
                    JsonArray(listOf(JsonPrimitive("sample")))
                }
            }
            else -> {
                val base = when {
                    "entity" in kLow -> "hero"
                    "slot" in kLow -> "scene_banner"
                    "src" in kLow || "image" in kLow || "avatar" in kLow -> "asset:$SAMPLE_BANNER_NAME"
                    "bind" in kLow -> "context"
                    else -> "sample"
                }
                val clipped = spec.maxLength?.let { base.take(it.coerceAtLeast(1)) } ?: base
                JsonPrimitive(clipped)
            }
        }
    }

    fun forPreset(
        preset: BoardPresetSpec,
        registeredModuleIds: Set<String> = BoardModules.BUILTIN.mapTo(linkedSetOf()) { it.id },
        locale: Locale = Locale.getDefault(),
    ): BoardPreviewSample {
        val scriptPreviews = BoardPresetCompiler.scanScripts(
            BoardPackEnvelope(id = "preview.${preset.id}", name = preset.name, presets = listOf(preset))
        )
        val sampleParams = synthesizeSampleParams(preset, locale)
        val compiled = try {
            BoardPresetCompiler.compile(
                source = preset,
                rawParams = sampleParams,
                registeredModuleIds = registeredModuleIds,
                locale = locale,
            )
        } catch (e: Exception) {
            return BoardPreviewSample(
                snapshot = BoardSnapshot(),
                blobs = emptyMap(),
                assets = defaultSampleAssets,
                scriptPreviews = scriptPreviews,
                error = e.message ?: "Failed to compile preset",
            )
        }
        val loc = BoardPresetCatalog.localize(preset.name, preset.description, preset.tags, preset.i18n, locale)
        val contentHash = boardContentHash(compiled.content)
        val dockHash = compiled.dock?.takeIf { it.isNotBlank() }?.let(::boardContentHash)
        val blobs = buildMap {
            put(contentHash, compiled.content)
            if (dockHash != null && compiled.dock != null) put(dockHash, compiled.dock)
        }
        val isDock = compiled.panelDefaults.dockOnly || preset.category.equals("dock", ignoreCase = true)
        val isTray = compiled.panelDefaults.tray || preset.category.equals("tray", ignoreCase = true)
        val panel = BoardPanel(
            id = "preview_panel",
            title = loc.name,
            type = compiled.panelType,
            contentHash = contentHash,
            dockHash = dockHash,
            pinned = compiled.panelDefaults.pinned || isDock || dockHash != null,
            collapsed = false,
            background = false,
            bare = compiled.panelDefaults.bare,
            dockOnly = isDock,
            tray = isTray,
            presetId = preset.id,
        )
        val supportedModes = buildList {
            when {
                isDock -> {
                    add("dock")
                    add("focus")
                }
                isTray -> {
                    add("tray")
                    add("focus")
                }
                else -> {
                    add("focus")
                    if (dockHash != null) add("dock")
                }
            }
        }
        return BoardPreviewSample(
            snapshot = BoardSnapshot(
                panels = listOf(panel),
                theme = compiled.themeDefaults,
                state = buildSampleState(locale),
            ),
            blobs = blobs,
            assets = defaultSampleAssets,
            supportedModes = supportedModes,
            defaultMode = supportedModes.first(),
            synthesizedParams = compiled.resolvedParams,
            scriptPreviews = scriptPreviews,
        )
    }

    fun forSkin(skin: BoardSkinSpec, locale: Locale = Locale.getDefault()): BoardPreviewSample {
        val zh = locale.language.equals("zh", ignoreCase = true)
        fun t(cn: String, en: String) = if (zh) cn else en
        val loc = BoardPresetCatalog.localize(skin.name, skin.description, skin.tags, skin.i18n, locale)

        val dockBody = buildJsonObject {
            put("type", "row")
            put("gap", 8)
            put("align", "center")
            put("wrap", false)
            put("compact", true)
            putJsonArray("children") {
                add(buildJsonObject { put("type", "chip"); put("text", loc.name); put("dot", true) })
                add(buildJsonObject { put("type", "chip"); put("text", t("体力 78%", "HP 78%")) })
                add(buildJsonObject { put("type", "chip"); put("text", t("专注 64%", "Focus 64%")) })
            }
        }.toString()

        val showcaseBody = buildJsonObject {
            put("type", "column")
            put("gap", 10)
            putJsonArray("children") {
                add(buildJsonObject {
                    put("type", "row")
                    put("justify", "between")
                    put("align", "baseline")
                    putJsonArray("children") {
                        add(buildJsonObject { put("type", "text"); put("text", loc.name); put("style", "title") })
                        add(buildJsonObject { put("type", "text"); put("text", t("示例", "Example")); put("style", "mono small muted") })
                    }
                })
                add(buildJsonObject {
                    put("type", "grid")
                    put("columns", 3)
                    put("gap", 8)
                    putJsonArray("children") {
                        add(buildJsonObject { put("type", "stat"); put("label", t("体力", "Stamina")); put("value", "78 / 100") })
                        add(buildJsonObject { put("type", "stat"); put("label", t("专注", "Focus")); put("value", "64 / 100") })
                        add(buildJsonObject { put("type", "stat"); put("label", t("信标", "Beacon")); put("value", "65%") })
                    }
                })
                add(buildJsonObject {
                    put("type", "bar")
                    put("label", t("主线进度", "Objective Progress"))
                    put("bind", "goal.done")
                    put("maxBind", "goal.total")
                })
                add(buildJsonObject {
                    put("type", "clock")
                    put("label", t("潮位倒计时", "Tide Clock"))
                    put("bind", "watch.value")
                    put("segments", 6)
                })
                add(buildJsonObject {
                    put("type", "tags")
                    put("bind", "statusTags")
                })
                add(buildJsonObject {
                    put("type", "row")
                    put("gap", 8)
                    putJsonArray("children") {
                        add(buildJsonObject { put("type", "button"); put("label", t("主要操作", "Primary")); put("style", "primary"); put("fill", "") })
                        add(buildJsonObject { put("type", "button"); put("label", t("次要操作", "Secondary")); put("style", "ghost"); put("fill", "") })
                    }
                })
            }
        }.toString()

        val dockHash = boardContentHash(dockBody)
        val mainHash = boardContentHash(showcaseBody)
        val dockPanel = BoardPanel(
            id = "skin_dock",
            title = t("状态条预览", "Dock Preview"),
            type = BoardPanelType.COMPONENT,
            contentHash = dockHash,
            pinned = true,
            dockOnly = true,
        )
        val mainPanel = BoardPanel(
            id = "skin_showcase",
            title = t("皮肤视觉展示板", "Skin Showcase"),
            type = BoardPanelType.COMPONENT,
            contentHash = mainHash,
            dockHash = dockHash,
            pinned = true,
        )
        return BoardPreviewSample(
            snapshot = BoardSnapshot(
                panels = listOf(dockPanel, mainPanel),
                theme = buildJsonObject {
                    put("skinId", skin.id)
                    put("dockStyle", skin.recommendedDockStyle)
                },
                state = buildSampleState(locale),
            ),
            blobs = mapOf(dockHash to dockBody, mainHash to showcaseBody),
            assets = defaultSampleAssets,
            supportedModes = listOf("focus", "dock"),
            defaultMode = "focus",
        )
    }

    fun forBlueprint(blueprint: BoardBlueprintSpec, locale: Locale = Locale.getDefault()): BoardPreviewSample {
        val scriptPreviews = BoardPresetCompiler.scanScripts(
            BoardPackEnvelope(id = "preview.${blueprint.id}", name = blueprint.name, blueprints = listOf(blueprint))
        )
        val ops = try {
            BoardOp.parseList(blueprint.ops)
        } catch (e: Exception) {
            return BoardPreviewSample(
                snapshot = BoardSnapshot(),
                blobs = emptyMap(),
                scriptPreviews = scriptPreviews,
                error = e.message ?: "Invalid blueprint ops",
            )
        }
        val edit = try {
            BoardSnapshot().apply(ops) { hash -> error("missing blob $hash") }
        } catch (e: Exception) {
            return BoardPreviewSample(
                snapshot = BoardSnapshot(),
                blobs = emptyMap(),
                scriptPreviews = scriptPreviews,
                error = e.message ?: "Failed to apply blueprint",
            )
        }
        val decodedAssets = decodeEmbeddedAssetsSafe(blueprint.assets)
        val finalSnapshot = edit.snapshot
        val supportedModes = buildList {
            add("focus")
            if (finalSnapshot.panels.any { it.dockOnly || it.pinned || it.dockHash != null }) add("dock")
            if (finalSnapshot.panels.any { it.tray }) add("tray")
        }
        return BoardPreviewSample(
            snapshot = finalSnapshot,
            blobs = edit.newBlobs,
            assets = decodedAssets,
            supportedModes = supportedModes,
            defaultMode = "focus",
            scriptPreviews = scriptPreviews,
        )
    }

    fun forIconPack(pack: BoardIconPackSpec, locale: Locale = Locale.getDefault()): BoardPreviewSample {
        val zh = locale.language.equals("zh", ignoreCase = true)
        val loc = BoardPresetCatalog.localize(pack.name, pack.description, emptyList(), pack.i18n, locale)
        val gridBody = buildJsonObject {
            put("type", "column")
            put("gap", 8)
            putJsonArray("children") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", "${loc.name} (${pack.icons.size})")
                    put("style", "muted small")
                })
                add(buildJsonObject {
                    put("type", "grid")
                    put("columns", 4)
                    put("gap", 8)
                    putJsonArray("children") {
                        pack.icons.entries.forEach { (iconId, iconSpec) ->
                            val label = if (zh) {
                                iconSpec.labelZh.ifBlank { iconSpec.labelEn.ifBlank { iconId } }
                            } else {
                                iconSpec.labelEn.ifBlank { iconSpec.labelZh.ifBlank { iconId } }
                            }
                            add(buildJsonObject {
                                put("type", "card")
                                put("compact", true)
                                putJsonArray("children") {
                                    add(buildJsonObject {
                                        put("type", "column")
                                        put("gap", 4)
                                        put("align", "center")
                                        putJsonArray("children") {
                                            add(buildJsonObject {
                                                put("type", "icon")
                                                put("iconRef", "${pack.id}/$iconId")
                                                put("size", 28)
                                                put("frame", "rounded")
                                                if (iconSpec.color.isNotBlank()) put("color", iconSpec.color)
                                            })
                                            add(buildJsonObject {
                                                put("type", "text")
                                                put("text", label)
                                                put("style", "small")
                                                put("ellipsis", true)
                                            })
                                            add(buildJsonObject {
                                                put("type", "text")
                                                put("text", iconId)
                                                put("style", "mono small muted")
                                                put("ellipsis", true)
                                            })
                                        }
                                    })
                                }
                            })
                        }
                    }
                })
            }
        }.toString()
        val hash = boardContentHash(gridBody)
        val panel = BoardPanel(
            id = "icon_wall",
            title = loc.name,
            type = BoardPanelType.COMPONENT,
            contentHash = hash,
            bare = true,
        )
        return BoardPreviewSample(
            snapshot = BoardSnapshot(panels = listOf(panel)),
            blobs = mapOf(hash to gridBody),
            supportedModes = listOf("focus"),
            defaultMode = "focus",
        )
    }

    data class IconViewBox(
        val minX: Float = 0f,
        val minY: Float = 0f,
        val width: Float = 24f,
        val height: Float = 24f,
    )

    fun parseIconViewBox(raw: String): IconViewBox {
        val parts = raw.trim().split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
        if (parts.size == 4 && parts[2] > 0f && parts[3] > 0f) {
            return IconViewBox(parts[0], parts[1], parts[2], parts[3])
        }
        return IconViewBox()
    }

    /** Returns ordered distinct icon categories in [pack], placing the standard 4 categories first. */
    fun iconPackCategories(pack: BoardIconPackSpec): List<String> {
        val present = pack.icons.values
            .map { it.category.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
        val standard = listOf("unit", "place", "object", "signal")
        val ordered = standard.filter { it in present }.toMutableList()
        present.filterTo(ordered) { it !in ordered }
        return ordered
    }

    /** Resolves `var(--rk-*)` references against [vars]; leaves hex/literal tokens intact. */
    fun resolveIconColorToken(raw: String?, vars: Map<String, String>): String? {
        val token = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (token.startsWith("var(", ignoreCase = true) && token.endsWith(")")) {
            val varName = token.substring(4, token.length - 1).substringBefore(',').trim()
            return vars[varName]?.trim()?.takeIf { it.isNotEmpty() }
        }
        return token
    }

    /** Builds the WebView render payload for preview mode (`boardId = "__preview__"`). */
    fun buildPreviewPayload(
        sample: BoardPreviewSample,
        mode: String,
        vars: Map<String, String>,
        labels: Map<String, String>,
        overrideSkinId: String? = null,
    ): JsonObject {
        val hidden = BoardStateFilter.filterForViewer(sample.snapshot.state, false).omittedEntityIds
        val fogged = BoardMap.collectFogOnlyHiddenEntityIds(
            sample.snapshot, sample.blobs, sample.snapshot.state, false, hidden,
        )
        val filtered = BoardStateFilter.filterForViewer(
            sample.snapshot.state, false, emitRedactedFlags = true, excludedEntityIds = fogged,
        )
        val visibleState = BoardMap.fogFilterState(
            sample.snapshot, sample.blobs, filtered.state, false, filtered.omittedEntityIds,
        )
        fun visibleBody(panel: BoardPanel, hash: String): String {
            val body = sample.blobs[hash].orEmpty()
            return if (panel.type == BoardPanelType.COMPONENT) BoardMap.projectMapForViewer(body, false) else body
        }
        val effectiveTheme = if (!overrideSkinId.isNullOrBlank()) {
            sample.snapshot.theme.mergePatch(buildJsonObject { put("skinId", overrideSkinId) })
        } else {
            sample.snapshot.theme
        }
        return JsonObject(
            mapOf(
                "mode" to JsonPrimitive(mode),
                "boardId" to JsonPrimitive(PREVIEW_BOARD_ID),
                "panelId" to JsonNull,
                "revisionId" to JsonNull,
                "parentRevisionId" to JsonNull,
                "revisionSource" to JsonNull,
                "trayView" to JsonPrimitive("auto"),
                "revealHidden" to JsonPrimitive(false),
                "ambientEnabled" to JsonPrimitive(true),
                "dice" to JsonArray(emptyList()),
                "panels" to JsonArray(sample.snapshot.panels.map { p ->
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(p.id),
                            "title" to JsonPrimitive(p.title),
                            "type" to JsonPrimitive(p.type.name),
                            "content" to JsonPrimitive(visibleBody(p, p.contentHash)),
                            "dock" to (p.dockHash?.let { JsonPrimitive(visibleBody(p, it)) } ?: JsonNull),
                            "pinned" to JsonPrimitive(p.pinned),
                            "collapsed" to JsonPrimitive(p.collapsed),
                            "background" to JsonPrimitive(p.background),
                            "bare" to JsonPrimitive(p.bare),
                            "dockOnly" to JsonPrimitive(p.dockOnly),
                            "tray" to JsonPrimitive(p.tray),
                            "presetId" to (p.presetId?.let(::JsonPrimitive) ?: JsonNull),
                            "userLocked" to JsonPrimitive(p.userLocked),
                        )
                    )
                }),
                "state" to visibleState,
                "theme" to effectiveTheme,
                "vars" to JsonObject(vars.mapValues { JsonPrimitive(it.value) }),
                "labels" to JsonObject(labels.mapValues { JsonPrimitive(it.value) }),
                "local" to JsonObject(emptyMap()),
            )
        )
    }

    /**
     * P0-2 safe apply planner: computes non-destructive [BoardOp]s against a live target board
     * snapshot and flags `requiresNewBoard = true` whenever applying a blueprint would overwrite
     * existing state/theme or collide with locked/existing panels.
     */
    fun buildSafeApplyPlan(
        targetSnapshot: BoardSnapshot,
        targetBlobs: Map<String, String>,
        target: BoardApplyTarget,
        registeredModuleIds: Set<String> = BoardModules.BUILTIN.mapTo(linkedSetOf()) { it.id },
        locale: Locale = Locale.getDefault(),
    ): SafeApplyPlan = when (target) {
        is BoardApplyTarget.Skin -> SafeApplyPlan(
            ops = listOf(BoardOp.ThemeMerge(buildJsonObject { put("skinId", target.spec.id) })),
        )

        is BoardApplyTarget.Preset -> {
            if (targetSnapshot.panels.size >= BoardLimits.MAX_PANELS) {
                SafeApplyPlan(
                    ops = emptyList(),
                    requiresNewBoard = true,
                    conflictReasons = listOf("Target board already has ${BoardLimits.MAX_PANELS} panels."),
                )
            } else {
                val compiled = BoardPresetCompiler.compile(
                    source = target.spec,
                    rawParams = target.params,
                    registeredModuleIds = registeredModuleIds,
                    locale = locale,
                )
                val loc = BoardPresetCatalog.localize(
                    target.spec.name,
                    target.spec.description,
                    target.spec.tags,
                    target.spec.i18n,
                    locale,
                )
                val existingIds = targetSnapshot.panels.mapTo(HashSet()) { it.id }
                val baseId = target.spec.id
                    .substringAfterLast('.')
                    .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                    .trim('_')
                    .ifBlank { "panel" }
                    .let { if (it in BoardIdentifiers.RESERVED_JS_KEYS) "panel_$it" else it }
                val panelId = if (baseId !in existingIds) {
                    baseId
                } else {
                    generateSequence(2) { it + 1 }.map { "$baseId-$it" }.first { it !in existingIds }
                }
                val op = BoardOp.PanelAdd(
                    id = panelId,
                    title = loc.name,
                    type = compiled.panelType,
                    content = compiled.content,
                    dock = compiled.dock,
                    index = null,
                    pinned = compiled.panelDefaults.pinned,
                    collapsed = compiled.panelDefaults.collapsed,
                    background = false,
                    bare = compiled.panelDefaults.bare,
                    dockOnly = compiled.panelDefaults.dockOnly,
                    tray = compiled.panelDefaults.tray,
                    presetId = target.spec.id,
                )
                val dryRun = runCatching {
                    targetSnapshot.apply(listOf(op)) { hash -> targetBlobs[hash] ?: error("missing blob $hash") }
                }
                if (dryRun.isFailure) {
                    SafeApplyPlan(
                        ops = emptyList(),
                        requiresNewBoard = true,
                        conflictReasons = listOf(dryRun.exceptionOrNull()?.message ?: "Board limit exceeded"),
                    )
                } else {
                    SafeApplyPlan(
                        ops = listOf(op),
                        allocatedPanelId = panelId,
                    )
                }
            }
        }

        is BoardApplyTarget.Blueprint -> {
            val rawOps = try {
                BoardOp.parseList(target.spec.ops)
            } catch (e: Exception) {
                return SafeApplyPlan(
                    ops = emptyList(),
                    requiresNewBoard = true,
                    conflictReasons = listOf(e.message ?: "Invalid blueprint ops"),
                )
            }
            val conflicts = mutableListOf<String>()
            val existingPanelsById = targetSnapshot.panels.associateBy { it.id }
            val terrainLockedIds = existingPanelsById.values.filter { panel ->
                val body = targetBlobs[panel.contentHash].orEmpty()
                panel.type == BoardPanelType.COMPONENT && hasTerrainLockedMap(body)
            }.mapTo(HashSet()) { it.id }

            for (op in rawOps) {
                when (op) {
                    is BoardOp.StateSet -> if (targetSnapshot.state.isNotEmpty()) {
                        conflicts += "Blueprint overwrites existing board state (state.set)."
                    }
                    is BoardOp.ThemeSet -> if (targetSnapshot.theme.isNotEmpty()) {
                        conflicts += "Blueprint overwrites existing board theme (theme.set)."
                    }
                    is BoardOp.StateMerge -> if (replacesData(targetSnapshot.state, op.patch)) {
                        conflicts += "Blueprint overwrites existing board state (state.merge)."
                    }
                    is BoardOp.ThemeMerge -> if (replacesData(targetSnapshot.theme, op.patch)) {
                        conflicts += "Blueprint overwrites existing board theme (theme.merge)."
                    }
                    is BoardOp.PanelAdd -> {
                        val existing = existingPanelsById[op.id]
                        if (op.background && targetSnapshot.panels.any { it.background }) {
                            conflicts += "Blueprint replaces the existing board background."
                        }
                        if (existing != null) {
                            val lockTag = when {
                                existing.userLocked -> " (userLocked)"
                                existing.id in terrainLockedIds -> " (terrainLocked)"
                                else -> ""
                            }
                            conflicts += "Panel \"${op.id}\" already exists on target board$lockTag."
                        }
                    }
                    is BoardOp.PanelRemove,
                    is BoardOp.PanelSet,
                    is BoardOp.PanelReplace,
                    is BoardOp.PanelMove,
                    -> {
                        val pid = when (op) {
                            is BoardOp.PanelRemove -> op.id
                            is BoardOp.PanelSet -> op.id
                            is BoardOp.PanelReplace -> op.id
                            is BoardOp.PanelMove -> op.id
                            else -> ""
                        }
                        val existing = existingPanelsById[pid]
                        if (existing != null && (existing.userLocked || pid in terrainLockedIds)) {
                            conflicts += "Blueprint modifies protected panel \"$pid\"."
                        } else if (existing != null) {
                            conflicts += "Blueprint mutates existing panel \"$pid\"."
                        }
                    }
                    else -> Unit
                }
            }

            if (conflicts.isNotEmpty()) {
                return SafeApplyPlan(
                    ops = emptyList(),
                    requiresNewBoard = true,
                    conflictReasons = conflicts.distinct(),
                )
            }

            val dryRun = runCatching {
                targetSnapshot.apply(rawOps) { hash -> targetBlobs[hash] ?: error("missing blob $hash") }
            }
            if (dryRun.isFailure) {
                SafeApplyPlan(
                    ops = emptyList(),
                    requiresNewBoard = true,
                    conflictReasons = listOf(dryRun.exceptionOrNull()?.message ?: "Cannot apply blueprint cleanly"),
                )
            } else {
                SafeApplyPlan(
                    ops = rawOps,
                    assets = decodeEmbeddedAssetsSafe(target.spec.assets),
                )
            }
        }
    }

    /** Builds ops and decoded assets for creating a brand-new persistent board from [target]. */
    fun buildNewBoardPlan(
        target: BoardApplyTarget,
        registeredModuleIds: Set<String> = BoardModules.BUILTIN.mapTo(linkedSetOf()) { it.id },
        locale: Locale = Locale.getDefault(),
    ): SafeApplyPlan {
        val plan = buildSafeApplyPlan(BoardSnapshot(), emptyMap(), target, registeredModuleIds, locale)
        if (target !is BoardApplyTarget.Preset || plan.requiresNewBoard) return plan
        val defaults = target.spec.themeDefaults
        return if (defaults.isEmpty()) plan else plan.copy(ops = listOf(BoardOp.ThemeSet(defaults)) + plan.ops)
    }

    internal fun decodeEmbeddedAssetsSafe(assets: Map<String, String>): Map<String, ByteArray> {
        if (assets.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, ByteArray>()
        var total = 0L
        for ((name, uri) in assets) {
            if (!ASSET_NAME_REGEX.matches(name)) continue
            val match = SAFE_DATA_IMAGE_URI.matchEntire(uri.trim()) ?: continue
            val b64 = match.groupValues[2].replace(Regex("\\s+"), "")
            val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
            if (decoded.size > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) continue
            total += decoded.size
            if (total > BoardPackCodec.MAX_TOTAL_ASSETS_BYTES) break
            out[name] = decoded
        }
        return out
    }

    private fun replacesData(existing: JsonObject, patch: JsonObject): Boolean = patch.any { (key, value) ->
        val old = existing[key] ?: return@any false
        if (old is JsonObject && value is JsonObject) replacesData(old, value) else value is JsonNull || value != old
    }

    private fun hasTerrainLockedMap(body: String): Boolean {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return false
        val el = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull() ?: return false
        return BoardMap.walkV2Maps(el).any { BoardMap.isTerrainLocked(it.node) }
    }

    /** Generates a minimal valid RGBA PNG gradient in pure Kotlin (zero Android Bitmap dependency). */
    private fun buildGradientPng(
        width: Int,
        height: Int,
        r0: Int,
        g0: Int,
        b0: Int,
        r1: Int,
        g1: Int,
        b1: Int,
    ): ByteArray {
        val raw = ByteArray(height * (1 + width * 3))
        var pos = 0
        for (y in 0 until height) {
            raw[pos++] = 0 // filter None
            val ty = if (height > 1) y.toFloat() / (height - 1) else 0f
            for (x in 0 until width) {
                val tx = if (width > 1) x.toFloat() / (width - 1) else 0f
                val t = (tx * 0.45f + ty * 0.55f).coerceIn(0f, 1f)
                raw[pos++] = (r0 + ((r1 - r0) * t)).toInt().coerceIn(0, 255).toByte()
                raw[pos++] = (g0 + ((g1 - g0) * t)).toInt().coerceIn(0, 255).toByte()
                raw[pos++] = (b0 + ((b1 - b0) * t)).toInt().coerceIn(0, 255).toByte()
            }
        }
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val idatBuf = ByteArrayOutputStream()
        val tmp = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(tmp)
            if (n > 0) idatBuf.write(tmp, 0, n)
        }
        deflater.end()

        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        fun writeChunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            dos.writeInt(data.size)
            dos.write(typeBytes)
            dos.write(data)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(data)
            dos.writeInt(crc.value.toInt())
        }

        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(8) // bit depth
                writeByte(2) // RGB
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
        }.toByteArray()
        writeChunk("IHDR", ihdr)
        writeChunk("IDAT", idatBuf.toByteArray())
        writeChunk("IEND", ByteArray(0))
        dos.flush()
        return out.toByteArray()
    }
}

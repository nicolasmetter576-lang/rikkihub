package me.rerere.rikkihub.data.ai.tools.local

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class LocalToolOption {
    @Serializable
    @SerialName("javascript_engine")
    data object JavascriptEngine : LocalToolOption()

    /** 整理发送给模型的上下文。只由普通 API 主聊提供，[LocalTools.getTools] 不认它。 */
    @Serializable
    @SerialName("manage_context")
    data object ManageContext : LocalToolOption()

    @Serializable
    @SerialName("time_info")
    data object TimeInfo : LocalToolOption()

    @Serializable
    @SerialName("clipboard")
    data object Clipboard : LocalToolOption()

    @Serializable
    @SerialName("tts")
    data object Tts : LocalToolOption()

    @Serializable
    @SerialName("ask_user")
    data object AskUser : LocalToolOption()

    @Serializable
    @SerialName("screen_time")
    data object ScreenTime : LocalToolOption()

    @Serializable
    @SerialName("calendar")
    data object Calendar : LocalToolOption()

    @Serializable
    @SerialName("chart_display")
    data object ChartDisplay : LocalToolOption()

    /** 伪工具读写：模型用 write 回复、用 read 取用户输入（见 [PseudoIo]）。 */
    @Serializable
    @SerialName("pseudo_io")
    data object PseudoIo : LocalToolOption()
}

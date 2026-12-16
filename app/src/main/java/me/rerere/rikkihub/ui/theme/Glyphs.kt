package me.rerere.rikkihub.ui.theme

import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Lucide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.DashboardSquare02
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.FolderOpen
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Layers01
import me.rerere.hugeicons.stroke.Layout2Column
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.Pen01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.PictureInPicture
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Redo
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.Undo
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkihub.R
import me.rerere.hugeicons.stroke.TextFont

internal class Glyph(
    val id: String,
    @StringRes val label: Int,
    @DrawableRes val physical: Int,
    @DrawableRes val line: Int = 0,
    @DrawableRes val silver: Int = 0,
    val vector: ImageVector? = null,
)

internal object Glyphs {
    val Search = Glyph("tool/globe", R.string.use_web_search, R.drawable.rk_tool_globe, R.drawable.rk_line_globe)
    val Companion = Glyph("tool/bot", R.string.collab_title, R.drawable.rk_tool_bot, R.drawable.rk_line_bot)
    val Fullscreen = Glyph("tool/maximize", R.string.text_area_fullscreen_edit, R.drawable.rk_object_maximize, R.drawable.rk_line_maximize)
    val Terminal = Glyph("tool/square_terminal", R.string.workspace_terminal, R.drawable.rk_object_square_terminal, R.drawable.rk_line_square_terminal)
    val Photo = Glyph("tool/image", R.string.photo, R.drawable.rk_object_image, R.drawable.rk_line_image)
    val Prompt = Glyph("tool/message_circle_more", R.string.assistant_page_tab_prompt, R.drawable.rk_object_message_circle_more, R.drawable.rk_line_message_circle_more)
    val Notes = Glyph("tool/sticky_note", R.string.notes, R.drawable.rk_object_sticky_note, R.drawable.rk_line_sticky_note)
    val Document = Glyph("work/document", R.string.work_documents, R.drawable.rk_object_scroll_text, vector = HugeIcons.File02)
    val File = Glyph("tool/file_text", R.string.upload_file, R.drawable.rk_object_file_text, R.drawable.rk_line_file_text)
    val Extensions = Glyph("tool/box", R.string.assistant_page_tab_extensions, R.drawable.rk_tool_box, R.drawable.rk_line_box)
    val More = Glyph("tool/plus", R.string.more_options, R.drawable.rk_object_plus, R.drawable.rk_line_plus)
    val Polish = Glyph("tool/wand_sparkles", R.string.chat_input_polish, R.drawable.rk_object_wand_sparkles, R.drawable.rk_line_wand_sparkles)

    val QuickMessages = Glyph("tool/quick_messages", R.string.assistant_page_quick_messages, R.drawable.rk_metal_zap,
        silver = R.drawable.rk_silver_zap, vector = HugeIcons.Zap)

    val Attachment = Glyph("message/attachment", R.string.chat_page_queue_file, R.drawable.rk_object_file_text, R.drawable.rk_line_file_text)
    val ExportMarkdown = Glyph("action/export_markdown", R.string.chat_page_export_markdown, R.drawable.rk_object_file_text, R.drawable.rk_line_file_text)
    val ExportImage = Glyph("action/export_image", R.string.chat_page_export_image, R.drawable.rk_object_image, R.drawable.rk_line_image)
    val AddReference = Glyph("action/add_reference", R.string.media_creation_page_add_reference_asset, R.drawable.rk_object_plus, R.drawable.rk_line_plus)
    val Send = Glyph("action/send", R.string.send, R.drawable.rk_metal_arrow_up,
        silver = R.drawable.rk_silver_arrow_up, vector = HugeIcons.ArrowUp02)
    val Model = Glyph("action/model", R.string.model_list_select_model, R.drawable.rk_metal_chevron_down,
        silver = R.drawable.rk_silver_chevron_down, vector = HugeIcons.ArrowDown01)
    val Previous = Glyph("action/previous", R.string.media_creation_page_previous_version, R.drawable.rk_metal_chevron_left,
        silver = R.drawable.rk_silver_chevron_left, vector = HugeIcons.ArrowLeft01)
    val Next = Glyph("action/next", R.string.media_creation_page_next_version, R.drawable.rk_metal_chevron_right,
        silver = R.drawable.rk_silver_chevron_right, vector = HugeIcons.ArrowRight01)
    val Menu = Glyph("action/menu", R.string.menu, R.drawable.rk_metal_menu,
        silver = R.drawable.rk_silver_menu, vector = HugeIcons.Menu03)
    val Speak = Glyph("action/speak", R.string.tts, R.drawable.rk_metal_volume_2,
        silver = R.drawable.rk_silver_volume_2, vector = HugeIcons.VolumeHigh)
    val Actions = Glyph("action/actions", R.string.more_options, R.drawable.rk_metal_ellipsis,
        silver = R.drawable.rk_silver_ellipsis, vector = HugeIcons.MoreVertical)
    val Copy = Glyph("action/copy", R.string.copy, R.drawable.rk_metal_copy,
        silver = R.drawable.rk_silver_copy, vector = HugeIcons.Copy01)
    val Retry = Glyph("action/retry", R.string.regenerate, R.drawable.rk_metal_rotate_cw,
        silver = R.drawable.rk_silver_rotate_cw, vector = HugeIcons.Refresh03)
    val Context = Glyph("action/context", R.string.chat_message_usage_context, R.drawable.rk_metal_layers,
        silver = R.drawable.rk_silver_layers, vector = HugeIcons.Layers01)
    val Output = Glyph("action/output", R.string.chat_message_usage_output, R.drawable.rk_metal_output,
        silver = R.drawable.rk_silver_arrow_up, vector = HugeIcons.Download04)
    val Speed = Glyph("action/speed", R.string.chat_message_usage_speed, R.drawable.rk_metal_zap,
        silver = R.drawable.rk_silver_zap, vector = HugeIcons.Zap)
    val Translate = Glyph("action/translate", R.string.translate, R.drawable.rk_metal_languages,
        silver = R.drawable.rk_silver_languages, vector = HugeIcons.Translate)
    val Window = Glyph("action/window", R.string.setting_page_assistive_ball, R.drawable.rk_metal_picture_in_picture_2,
        silver = R.drawable.rk_silver_picture_in_picture_2, vector = HugeIcons.PictureInPicture)
    val Cli = Glyph("action/cli", R.string.cli_title, R.drawable.rk_metal_code_xml,
        silver = R.drawable.rk_silver_code_xml, vector = HugeIcons.Code)
    val Options = Glyph("action/options", R.string.chat_page_compress_conversation_settings, R.drawable.rk_metal_list,
        silver = R.drawable.rk_silver_list, vector = HugeIcons.LeftToRightListBullet)
    val NewChat = Glyph("action/newchat", R.string.chat_page_new_chat, R.drawable.rk_metal_message_square_plus,
        silver = R.drawable.rk_silver_message_square_plus, vector = HugeIcons.MessageAdd01)
    val Find = Glyph("action/find", R.string.setting_page_search_placeholder, R.drawable.rk_metal_search,
        silver = R.drawable.rk_silver_search, vector = HugeIcons.Search01)
    val Undo = Glyph("action/undo", R.string.chat_input_polish_undo, R.drawable.rk_metal_undo_2,
        silver = R.drawable.rk_silver_undo_2, vector = HugeIcons.Undo)
    val Back = Glyph("action/back", R.string.back, R.drawable.rk_metal_chevron_left,
        silver = R.drawable.rk_silver_chevron_left, vector = HugeIcons.ArrowLeft01)
    val Expand = Glyph("action/expand", R.string.code_block_expand, R.drawable.rk_metal_chevron_down,
        silver = R.drawable.rk_silver_chevron_down, vector = HugeIcons.ArrowDown01)
    val Collapse = Glyph("action/collapse", R.string.chain_of_thought_collapse, R.drawable.rk_metal_chevron_up,
        silver = R.drawable.rk_silver_chevron_up, vector = HugeIcons.ArrowUp01)
    val Manage = Glyph("action/manage", R.string.extension_content_manage, R.drawable.rk_metal_arrow_up_right,
        silver = R.drawable.rk_silver_arrow_up_right, vector = Lucide.ExternalLink)
    val Forward = Glyph("action/forward", R.string.chat_find_next, R.drawable.rk_metal_chevron_right,
        silver = R.drawable.rk_silver_chevron_right, vector = HugeIcons.ArrowRight01)

    val Work = Glyph("drawer/work", R.string.work_access, R.drawable.rk_object_clipboard_check, R.drawable.rk_line_clipboard_check)
    val Settings = Glyph("drawer/settings", R.string.settings, R.drawable.rk_object_settings_2, R.drawable.rk_line_settings_2)
    val DrawerNotes = Glyph("drawer/notes", R.string.notes, R.drawable.rk_object_sticky_note, R.drawable.rk_line_sticky_note)
    val Translator = Glyph("drawer/translator", R.string.chat_page_menu_ai_translator, R.drawable.rk_object_languages, R.drawable.rk_line_languages)
    val Media = Glyph("drawer/media", R.string.media_creation_title, R.drawable.rk_object_gallery_horizontal_end, R.drawable.rk_line_gallery_horizontal_end)
    val Statistics = Glyph("drawer/stats", R.string.stats_page_title, R.drawable.rk_object_layout_dashboard, vector = HugeIcons.ChartColumn)
    val AssistantBasic = Glyph("assistant/basic", R.string.assistant_page_tab_basic, R.drawable.rk_object_settings_2, vector = HugeIcons.Settings03)
    val AssistantPrompt = Glyph("assistant/prompt", R.string.assistant_page_tab_prompt, R.drawable.rk_object_scroll_text, vector = HugeIcons.Message02)
    val AssistantExtensions = Glyph("assistant/extensions", R.string.assistant_page_tab_extensions, R.drawable.rk_object_puzzle, vector = HugeIcons.Puzzle)
    val AssistantMemory = Glyph("assistant/memory", R.string.assistant_page_tab_memory, R.drawable.rk_object_brain, vector = HugeIcons.Brain02)
    val AssistantBoard = Glyph("assistant/board", R.string.board_assistant_default, R.drawable.rk_object_layout_dashboard, vector = HugeIcons.DashboardSquare02)
    val AssistantRequest = Glyph("assistant/request", R.string.assistant_page_tab_request, R.drawable.rk_object_code_xml, vector = HugeIcons.Code)
    val AssistantMcp = Glyph("assistant/mcp", R.string.assistant_page_tab_mcp, R.drawable.rk_object_plug, vector = HugeIcons.Wrench01)
    val AssistantTools = Glyph("assistant/tools", R.string.assistant_page_tab_local_tools, R.drawable.rk_object_wrench, vector = HugeIcons.BookOpen01)
    val AssistantSpecialists = Glyph("assistant/specialists", R.string.dispatch_generic, R.drawable.rk_object_users_round, vector = HugeIcons.Message02)
    val assistant = listOf(
        AssistantBasic, AssistantPrompt, AssistantExtensions, AssistantMemory, AssistantBoard,
        AssistantRequest, AssistantMcp, AssistantTools, AssistantSpecialists,
    )

    val moreByLabel = listOf(
        Glyph("more/camera", R.string.take_picture, R.drawable.rk_object_gallery_horizontal_end, vector = HugeIcons.Camera01),
        Glyph("more/sketch", R.string.sketch, R.drawable.rk_object_sun, vector = HugeIcons.PaintBoard),
        Glyph("more/reading", R.string.reading_appearance, R.drawable.rk_object_book_open, vector = HugeIcons.TextFont),
        Glyph("more/material", R.string.collab_material, R.drawable.rk_object_files, vector = HugeIcons.File02),
        Glyph("more/board", R.string.board_default_name, R.drawable.rk_object_layout_dashboard, vector = HugeIcons.DashboardSquare02),
        Glyph("more/warm", R.string.setting_page_cache_keep_alive, R.drawable.rk_object_zap, vector = HugeIcons.Fire),
        Glyph("more/clean", R.string.qubagu_title, R.drawable.rk_object_highlighter, vector = HugeIcons.Clean),
        Glyph("more/author", R.string.tavern_sheet_title, R.drawable.rk_object_feather, vector = HugeIcons.PencilEdit01),
        Glyph("more/voice", R.string.chat_page_voice_title, R.drawable.rk_object_audio_lines, vector = HugeIcons.Voice),
        Glyph("more/reasoning", R.string.setting_provider_page_reasoning, R.drawable.rk_object_brain, vector = HugeIcons.Idea01),
        Glyph("more/compress", R.string.chat_page_compress_context, R.drawable.rk_object_layers, vector = HugeIcons.Package01),
        Glyph("more/history", R.string.chat_page_context_records, R.drawable.rk_object_history, vector = HugeIcons.TransactionHistory),
        Glyph("more/usage", R.string.chat_page_context_usage_breakdown, R.drawable.rk_object_cpu, vector = HugeIcons.ChartColumn),
    ).associateBy { it.label }
    val drawer = listOf(Work, Settings, Translator, Media, Statistics, DrawerNotes)
    val tools = listOf(QuickMessages, Notes, Search, Companion, Fullscreen, Terminal, Photo, Prompt, File, Extensions, More, Polish)
    val actions = listOf(
        Send, Model, Previous, Next, Menu, Speak, Actions, Copy, Retry, Context, Output,
        Speed, Translate, Window, Cli, Options, NewChat, Find, Undo, Back, Expand, Collapse, Forward, Manage,
        Attachment, ExportMarkdown, ExportImage, AddReference, Document,
    )
}

private val dimObjects = ColorFilter.colorMatrix(ColorMatrix().apply {
    setToSaturation(.68f)
    for (i in 0..2) for (j in 0..2) this[i, j] = this[i, j] * .84f
})

internal class IconPack(
    val id: String,
    @StringRes val label: Int,
    val symbol: @Composable (ImageVector, String?, Modifier, Color) -> Unit,
    val draw: @Composable (Glyph, Dp, Color) -> Unit,
)

internal val iconPacks = listOf(
    IconPack("line", R.string.appearance_line, symbol = { icon, label, modifier, tint ->
        Icon(icon, label, modifier, tint)
    }) { icon, size, tint ->
        if (icon.vector != null) {
            Icon(icon.vector, null, Modifier.size(size), tint)
        } else {
            val limit = if (icon in Glyphs.tools) 20.dp else 19.dp
            Icon(painterResource(icon.line), null, Modifier.size(minOf(size, limit)), tint)
        }
    },
    IconPack("physical", R.string.appearance_physical, symbol = { icon, label, modifier, tint ->
        MetalSymbol(icon, label, modifier, tint)
    }) { icon, size, tint ->
        val dark = LocalDarkMode.current
        val lightInk = tint.luminance() > .25f
        val resource = when {
            icon == Glyphs.Send && !lightInk -> R.drawable.rk_metal_output
            icon == Glyphs.Send && !dark -> R.drawable.rk_metal_arrow_up
            icon.silver != 0 && lightInk -> icon.silver
            else -> icon.physical
        }
        Image(
            painter = painterResource(resource),
            contentDescription = null,
            modifier = Modifier.size(size),
            alpha = tint.alpha,
            colorFilter = if (dark && icon.silver == 0) dimObjects else null,
        )
    },
)

internal val LocalIconPack = compositionLocalOf { iconPacks.first() }
internal class CustomIconCache : LruCache<String, ImageBitmap>(48) {
    override fun create(key: String): ImageBitmap? = decodeIcon(key)
}
internal val LocalCustomIcons = compositionLocalOf { CustomIconCache() }

@Composable
internal fun AppIcon(
    imageVector: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    LocalIconPack.current.symbol(imageVector, contentDescription, modifier, tint)
}

@Composable
private fun MetalSymbol(vector: ImageVector, label: String?, modifier: Modifier, tint: Color) {
    if (!tint.isSpecified) {
        Icon(vector, label, modifier, tint)
        return
    }
    val bright = tint.luminance() > .25f
    val resource = when (vector) {
        HugeIcons.ArrowLeft01 -> if (bright) R.drawable.rk_silver_chevron_left else R.drawable.rk_metal_chevron_left
        HugeIcons.ArrowRight01 -> if (bright) R.drawable.rk_silver_chevron_right else R.drawable.rk_metal_chevron_right
        HugeIcons.ArrowDown01 -> if (bright) R.drawable.rk_silver_chevron_down else R.drawable.rk_metal_chevron_down
        HugeIcons.ArrowUp01 -> if (bright) R.drawable.rk_silver_chevron_up else R.drawable.rk_metal_chevron_up
        HugeIcons.Add01, HugeIcons.PlusSign -> if (bright) R.drawable.rk_silver_plus else R.drawable.rk_metal_plus
        HugeIcons.Tick01, HugeIcons.Tick02 -> if (bright) R.drawable.rk_silver_check else R.drawable.rk_metal_check
        HugeIcons.Layout2Column -> if (bright) R.drawable.rk_silver_columns_2 else R.drawable.rk_metal_columns_2
        HugeIcons.FileAdd -> if (bright) R.drawable.rk_silver_file_plus else R.drawable.rk_metal_file_plus
        HugeIcons.FolderOpen -> if (bright) R.drawable.rk_silver_folder_open else R.drawable.rk_metal_folder_open
        HugeIcons.Pen01, HugeIcons.PencilEdit01 -> if (bright) R.drawable.rk_silver_pen_line else R.drawable.rk_metal_pen_line
        HugeIcons.Redo -> if (bright) R.drawable.rk_silver_redo_2 else R.drawable.rk_metal_redo_2
        HugeIcons.Undo -> if (bright) R.drawable.rk_silver_undo_2 else R.drawable.rk_metal_undo_2
        HugeIcons.Settings02, HugeIcons.Settings03 -> if (bright) R.drawable.rk_silver_settings_2 else R.drawable.rk_metal_settings_2
        HugeIcons.ArrowTurnBackward -> if (bright) R.drawable.rk_silver_corner_down_left else R.drawable.rk_metal_corner_down_left
        HugeIcons.Search01 -> if (bright) R.drawable.rk_silver_search else R.drawable.rk_metal_search
        HugeIcons.Copy01 -> if (bright) R.drawable.rk_silver_copy else R.drawable.rk_metal_copy
        else -> null
    }
    val chroma = maxOf(tint.red, tint.green, tint.blue) - minOf(tint.red, tint.green, tint.blue)
    if (resource != null && chroma < .18f) {
        Image(painterResource(resource), label, modifier.size(20.dp), alpha = tint.alpha)
    } else {
        // Keep the original silhouette and semantic tint for actions outside the illustrated set.
        val painter = rememberVectorPainter(vector)
        val engraved = modifier.size(20.dp).drawWithCache {
            val edge = ColorFilter.tint(Color.Black.copy(alpha = .56f * tint.alpha))
            val glint = ColorFilter.tint(Color.White.copy(alpha = if (bright) .10f * tint.alpha else .68f * tint.alpha))
            val relief = .65.dp.toPx()
            onDrawBehind {
                with(painter) {
                    translate(top = 2f * relief) { draw(size, colorFilter = glint) }
                    translate(top = relief) { draw(size, colorFilter = edge) }
                }
            }
        }.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val base = tint.copy(alpha = 1f)
                val face = Brush.verticalGradient(
                    0f to lerp(base, Color.White, if (bright) .24f else .56f),
                    .43f to base,
                    .54f to lerp(base, Color.Black, .32f),
                    .9f to base,
                    1f to lerp(base, Color.White, .15f),
                )
                onDrawWithContent {
                    drawContent()
                    drawRect(face, blendMode = BlendMode.SrcAtop)
                }
            }
        Icon(painter, label, engraved, tint)
    }
}

@Composable
internal fun GlyphIcon(
    icon: Glyph,
    contentDescription: String? = stringResource(icon.label),
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    size: Dp = 19.dp,
) {
    val data = LocalAppearance.current.replacements[icon.id]
    val cache = LocalCustomIcons.current
    val image = if (data == null) null else {
        val loaded by produceState<ImageBitmap?>(null, cache, data) {
            value = withContext(Dispatchers.Default) { cache.get(data) }
        }
        loaded
    }
    Box(
        modifier = modifier.size(size).then(
            if (contentDescription == null) Modifier else Modifier.semantics {
                this.contentDescription = contentDescription
                role = Role.Image
            }
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(image, null, Modifier.size(size), alpha = tint.alpha)
        } else {
            LocalIconPack.current.draw(icon, size, tint)
        }
    }
}

internal fun decodeIcon(encoded: String) = runCatching {
    require(encoded.length <= 96 * 1024)
    val bytes = Base64.decode(encoded, Base64.NO_WRAP)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..120 && bounds.outHeight in 1..120)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}.getOrNull()

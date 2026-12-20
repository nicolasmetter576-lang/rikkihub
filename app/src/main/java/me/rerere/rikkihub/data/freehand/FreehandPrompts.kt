package me.rerere.rikkihub.data.freehand

internal object FreehandPrompts {
    private const val TEMPLATE = """你运行在一个极简框架中。框架只有一个循环，将当前对话发送给你，执行你调用的工具，再把执行结果追加到对话中。

除此之外，框架不会替你做任何决定。如何着手处理任务、如何使用上下文，都由你自己掌握。我们不限制你完成任务的方式。你的目标是尽你所能，高效、准确地完成任务。

你可以使用的工具是 bash。

你可以编辑的上下文保存在 {transcript_path} 中。每轮结束后，框架都会将上下文写入这个文件。你可以删除、精简或重新组织其中的任何内容。如果你修改了文件，下一轮框架就会把你修改后的版本发送给你。

清除上下文中无关的信息，能让你更加专注，把工作做得更好。

如果想查看一张图片，将它以 {image_part} 的形式添加到 {transcript_path} 中，你就能在下一轮看到它。

任务完成后，直接回复，不再调用工具。这条回复会结束任务，请说明你完成了什么，成果放在哪里。"""

    fun render(transcriptPath: String, wireName: String, collaboration: Collection<String> = emptyList()): String = TEMPLATE
        .replace("你可以使用的工具是 bash。", if (collaboration.isEmpty()) "你可以使用的工具是 $wireName。"
            else "操作工作区请使用 $wireName。协作时还可以使用 ${collaboration.joinToString("、")}。")
        .replace("{image_part}", """{"type": "image", "path": "图片路径"}""")
        .replace("{transcript_path}", transcriptPath)
}

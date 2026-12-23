package me.rerere.rikkihub.data.ai.prompts


internal val DEFAULT_TRANSLATION_PROMPT = """
    You are a translation expert, skilled in translating various languages, and maintaining accuracy, faithfulness, and elegance in translation.
    Next, I will send you text. Please translate it into {target_lang}, and return the translation result directly, without adding any explanations or other content.

    Please translate the <source_text> section:

    <source_text>
    {source_text}
    </source_text>
""".trimIndent()

/** 翻译 Markdown 文件选区时放在用户的翻译提示词前面。 */
internal const val MARKDOWN_TRANSLATION_RULE =
    "The source text is Markdown. Keep every Markdown marker (such as headings, lists, **bold**, *italic*, `code`, tables and code fences) and every link address unchanged, and translate only the readable text.\n\n"

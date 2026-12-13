package me.rerere.tavern.token

import com.knuddels.jtokkit.countCl100kOrdinary

/**
 * 统一用 cl100k_base 计数：ST 对未知来源回退到 gpt-3.5-turbo 分词器（ST:public/scripts/tokenizers.js:789），
 * 即 cl100k_base。这是有意的近似，不按模型区分。
 */
object TokenCounter {
    fun warmUp() {
        count("warm up")
    }

    fun count(text: String): Int = if (text.isEmpty()) 0 else countCl100kOrdinary(text)
}

package me.rerere.rikkihub.utils

import android.content.Context
import android.os.Build
import me.rerere.common.http.AcceptLanguageBuilder
import java.util.Locale

fun AcceptLanguageBuilder.Companion.fromAndroid(
    context: Context,
    options: AcceptLanguageBuilder.Options = AcceptLanguageBuilder.Options(),
): AcceptLanguageBuilder {
    val cfg = context.resources.configuration
    val locales: List<Locale> = if (Build.VERSION.SDK_INT >= 24) {
        val list = cfg.locales
        (0 until list.size()).map { idx -> list[idx] }
    } else {
        @Suppress("DEPRECATION")
        listOf(cfg.locale)
    }
    return withLocales(locales, options)
}

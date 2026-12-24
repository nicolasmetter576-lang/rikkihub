package me.rerere.rikkihub.utils

import android.content.Context
import java.io.File

val Context.appTempFolder: File
    get() = File(cacheDir, "temp").apply { mkdirs() }

package com.photophonograph.app.utils

import android.content.Context
import android.text.format.Formatter
import java.util.Locale

internal fun Context.formatFileBytes(bytes: Long) = Formatter.formatFileSize(this, bytes).uppercase()

internal fun audioTime(milliseconds: Long): String {
    val total = milliseconds / 1000
    return if (total >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    else String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60)
}

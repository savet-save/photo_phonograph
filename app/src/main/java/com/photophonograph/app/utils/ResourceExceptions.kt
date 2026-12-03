package com.photophonograph.app.utils

import androidx.annotation.StringRes
import java.io.IOException

internal class ResourceIOException(@param:StringRes val messageRes: Int, cause: Throwable? = null) :
    IOException("Resource error $messageRes", cause)

internal class ResourceArgumentException(@param:StringRes val messageRes: Int) :
    IllegalArgumentException("Resource error $messageRes")

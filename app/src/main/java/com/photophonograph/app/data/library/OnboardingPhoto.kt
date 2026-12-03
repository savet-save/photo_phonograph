package com.photophonograph.app.data.library

import android.content.Context
import com.photophonograph.app.R

internal object OnboardingPhoto {
    const val ID = "onboarding-guide"
    const val IMAGE_ASSET = "onboarding/guide.png"

    fun captions(context: Context) = listOf(
        PhotoCaption(
            text = context.getString(R.string.onboarding_caption_move_text),
            title = context.getString(R.string.onboarding_caption_move_title),
        ),
        PhotoCaption(
            text = context.getString(R.string.onboarding_caption_selection_text),
            title = context.getString(R.string.select_visible_captions),
        ),
    )

    fun audioAsset(number: Int) = "onboarding/track-$number.m4a"
}

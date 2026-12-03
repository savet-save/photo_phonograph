package com.photophonograph.app.data.library

internal object OnboardingPhoto {
    const val ID = "onboarding-guide"
    const val NAME = "新手引导.png"
    const val IMAGE_ASSET = "onboarding/guide.png"

    val captions = listOf(
        PhotoCaption(
            text = "长按照片上的字幕一秒。拖动字幕框可以移动，拖动边缘可以调整大小。",
            title = "移动和调整字幕",
        ),
        PhotoCaption(
            text = "长按功能区的「字幕」按钮，勾选要显示的字幕。点「完成」保存。",
            title = "选择显示的字幕",
        ),
    )

    fun audioAsset(number: Int) = "onboarding/track-$number.m4a"
}

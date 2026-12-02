package com.photophonograph.app.ui.common

import androidx.recyclerview.widget.DiffUtil
import com.photophonograph.app.data.library.LibraryPhoto

internal object PhotoDiff : DiffUtil.ItemCallback<LibraryPhoto>() {
    override fun areItemsTheSame(oldItem: LibraryPhoto, newItem: LibraryPhoto) = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: LibraryPhoto, newItem: LibraryPhoto) = oldItem == newItem
}

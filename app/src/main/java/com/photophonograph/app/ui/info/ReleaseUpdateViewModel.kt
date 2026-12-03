package com.photophonograph.app.ui.info

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.photophonograph.app.R
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

private const val REPOSITORY = "savet-save/photo_phonograph"
internal const val PROJECT_GITHUB_URL = "https://github.com/" + REPOSITORY
private const val LATEST_RELEASE = "https://api.github.com/repos/" + REPOSITORY + "/releases/latest"

internal class ReleaseUpdateViewModel(
    private val latestTag: suspend () -> String? = ::fetchLatestReleaseTag,
) : ViewModel() {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data class Available(val tag: String) : State {
            val page: Uri get() = Uri.parse(PROJECT_GITHUB_URL + "/releases/tag/")
                .buildUpon().appendPath(tag).build()
        }
    }

    private val update = MutableStateFlow<State>(State.Idle)
    val state = update.asStateFlow()

    fun check(resources: android.content.res.Resources, installedVersion: String, message: (String) -> Unit) {
        if (update.value != State.Idle) return
        update.value = State.Checking
        viewModelScope.launch {
            try {
                val tag = latestTag()
                if (tag == null) {
                    message(resources.getString(R.string.no_public_release))
                    return@launch
                }
                val comparison = compareReleaseVersions(tag, installedVersion)
                when {
                    comparison == null -> message(resources.getString(R.string.invalid_release_version))
                    comparison > 0 -> {
                        update.value = State.Available(tag)
                        message(resources.getString(R.string.new_version_found, tag))
                    }
                    else -> message(resources.getString(R.string.already_latest_version))
                }
            } catch (error: IOException) {
                Log.w("PhotoPhonograph", "Release check failed", error)
                message(resources.getString(R.string.check_updates_failed))
            } catch (error: JSONException) {
                Log.w("PhotoPhonograph", "Invalid release response", error)
                message(resources.getString(R.string.read_release_failed))
            } finally {
                if (update.value == State.Checking) update.value = State.Idle
            }
        }
    }
}

private suspend fun fetchLatestReleaseTag(): String? = withContext(Dispatchers.IO) {
    val connection = URI(LATEST_RELEASE).toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("X-GitHub-Api-Version", "2026-03-10")
        connection.setRequestProperty("User-Agent", "PhotoPhonograph")
        when (val status = connection.responseCode) {
            HttpURLConnection.HTTP_OK -> connection.inputStream.bufferedReader().use {
                JSONObject(it.readText()).getString("tag_name").trim()
            }
            HttpURLConnection.HTTP_NOT_FOUND -> null
            else -> throw IOException("GitHub release check returned HTTP " + status)
        }
    } finally {
        connection.disconnect()
    }
}

private val versionPattern = Regex(
    """[vV]?([0-9]+)\.([0-9]+)(?:\.([0-9]+))?(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""",
)

internal fun compareReleaseVersions(left: String, right: String): Int? {
    val a = versionPattern.matchEntire(left.trim())?.groupValues ?: return null
    val b = versionPattern.matchEntire(right.trim())?.groupValues ?: return null
    for (index in 1..3) {
        val result = a[index].ifEmpty { "0" }.toBigInteger().compareTo(b[index].ifEmpty { "0" }.toBigInteger())
        if (result != 0) return result
    }
    if (a[4].isEmpty() || b[4].isEmpty()) return a[4].isEmpty().compareTo(b[4].isEmpty())
    val aPre = a[4].split('.')
    val bPre = b[4].split('.')
    for (index in 0 until minOf(aPre.size, bPre.size)) {
        val aPart = aPre[index]
        val bPart = bPre[index]
        val aNumeric = aPart.all(Char::isDigit)
        val bNumeric = bPart.all(Char::isDigit)
        val result = when {
            aNumeric && bNumeric -> aPart.toBigInteger().compareTo(bPart.toBigInteger())
            aNumeric != bNumeric -> bNumeric.compareTo(aNumeric)
            else -> aPart.compareTo(bPart)
        }
        if (result != 0) return result
    }
    return aPre.size.compareTo(bPre.size)
}

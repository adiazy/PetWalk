package com.karaoketv.media

import android.content.Context

/** Where "My music" looks on the network, plus optional login (blank = guest access). */
data class NetworkFolder(
    val path: String = DEFAULT_PATH,
    val username: String = "",
    val password: String = "",
    val includeDeviceMusic: Boolean = true,
    /** Where downloaded lyrics are saved and looked up; must be on the same share as [path]. */
    val lyricsFolder: String = DEFAULT_LYRICS_PATH,
    /** Where the app keeps its library index on the NAS; must be on the same share as [path]. */
    val appDataFolder: String = DEFAULT_APP_DATA_PATH,
    /** Download lyrics and pictures for the whole library in the background. */
    val backgroundDownloads: Boolean = true,
) {
    companion object {
        const val NAS_HOST = "192.168.12.127"
        const val DEFAULT_PATH = """\\192.168.12.127\Public\Shared Music"""
        const val DEFAULT_LYRICS_PATH = """\\192.168.12.127\Public\Shared Music\.lrc"""
        const val DEFAULT_APP_DATA_PATH = """\\192.168.12.127\Public\Shared Music\.karaoke-tv"""

        /** The NAS's address before the network changed; saved folders on it are moved to [NAS_HOST]. */
        private const val OLD_NAS_PREFIX = """\\192.168.1.99\"""

        /** Points a folder saved under the NAS's old address at its new one; anything else is kept. */
        fun moveFromOldNas(path: String): String =
            if (path.startsWith(OLD_NAS_PREFIX)) """\\$NAS_HOST\""" + path.removePrefix(OLD_NAS_PREFIX) else path
    }
}

class NetworkFolderStore(context: Context) {
    private val prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE)

    fun load() = NetworkFolder(
        path = prefs.getString(KEY_PATH, null)?.let(NetworkFolder::moveFromOldNas) ?: NetworkFolder.DEFAULT_PATH,
        username = prefs.getString(KEY_USER, null).orEmpty(),
        password = prefs.getString(KEY_PASSWORD, null).orEmpty(),
        includeDeviceMusic = prefs.getBoolean(KEY_DEVICE, true),
        lyricsFolder = prefs.getString(KEY_LYRICS_FOLDER, null)?.let(NetworkFolder::moveFromOldNas)
            ?: NetworkFolder.DEFAULT_LYRICS_PATH,
        appDataFolder = prefs.getString(KEY_APP_DATA_FOLDER, null)?.let(NetworkFolder::moveFromOldNas)
            ?: NetworkFolder.DEFAULT_APP_DATA_PATH,
        backgroundDownloads = prefs.getBoolean(KEY_BACKGROUND, true),
    )

    fun save(folder: NetworkFolder) {
        prefs.edit()
            .putString(KEY_PATH, folder.path)
            .putString(KEY_USER, folder.username)
            .putString(KEY_PASSWORD, folder.password)
            .putBoolean(KEY_DEVICE, folder.includeDeviceMusic)
            .putString(KEY_LYRICS_FOLDER, folder.lyricsFolder)
            .putString(KEY_APP_DATA_FOLDER, folder.appDataFolder)
            .putBoolean(KEY_BACKGROUND, folder.backgroundDownloads)
            .apply()
    }

    private companion object {
        const val KEY_PATH = "smb_path"
        const val KEY_USER = "smb_user"
        const val KEY_PASSWORD = "smb_password"
        const val KEY_DEVICE = "include_device_music"
        const val KEY_LYRICS_FOLDER = "lyrics_folder"
        const val KEY_APP_DATA_FOLDER = "app_data_folder"
        const val KEY_BACKGROUND = "background_downloads"
    }
}

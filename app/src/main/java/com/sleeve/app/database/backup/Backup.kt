package com.sleeve.app.database.backup

import com.sleeve.app.database.objects.CommandTemplate
import com.sleeve.app.database.objects.DownloadedVideoInfo
import com.sleeve.app.database.objects.OptionShortcut
import kotlinx.serialization.Serializable

@Serializable
data class Backup(
    val templates: List<CommandTemplate>? = null,
    val shortcuts: List<OptionShortcut>? = null,
    val downloadHistory: List<DownloadedVideoInfo>? = null,
)

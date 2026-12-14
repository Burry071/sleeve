package com.sleeve.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.kyant.monet.TonalPalettes.Companion.toTonalPalettes
import com.sleeve.app.ui.common.LocalDarkTheme

/**
 * The three status colors every screen shares: teal for done and running, red for failed,
 * amber for skipped or needs a look. Teal stays teal under dynamic color so "done" reads the
 * same on every wallpaper.
 */
enum class StatusTone {
    Done,
    Failed,
    Skipped,
}

private val TealPalettes = Color(DEFAULT_SEED_COLOR).toTonalPalettes()
private val AmberPalettes = Color(0xFFFFA000).toTonalPalettes()

@Composable
private fun tone(tone: StatusTone, light: Double, dark: Double): Color {
    val palettes = if (tone == StatusTone.Done) TealPalettes else AmberPalettes
    return palettes.accent1(if (LocalDarkTheme.current.isDarkTheme()) dark else light)
}

/** Background for a status pill or badge. */
@Composable
fun StatusTone.container(): Color =
    if (this == StatusTone.Failed) MaterialTheme.colorScheme.errorContainer else tone(this, 90.0, 30.0)

/** Text and icons on top of [container]. */
@Composable
fun StatusTone.onContainer(): Color =
    if (this == StatusTone.Failed) MaterialTheme.colorScheme.onErrorContainer else tone(this, 30.0, 90.0)

/** A bare icon or progress tint on the surface. */
@Composable
fun StatusTone.accent(): Color =
    if (this == StatusTone.Failed) MaterialTheme.colorScheme.error else tone(this, 40.0, 80.0)

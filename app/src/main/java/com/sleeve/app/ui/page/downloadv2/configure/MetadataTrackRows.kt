package com.sleeve.app.ui.page.downloadv2.configure

import com.sleeve.app.ghostengine.GhostEngine.SpotifyTrack

/**
 * A row the catalogue returned with no name to search by and no length: nothing can be matched
 * to it, so it must neither be listed nor counted as selected. An unknown duration alone is
 * fine when the row still names the song.
 */
internal fun SpotifyTrack.isUnresolvable(): Boolean =
    durationMs <= 0L && (title.isBlank() || (artist.isBlank() && authors.isBlank()))

/** Splits [tracks] into the rows the picker lists and how many were left out. */
internal fun partitionSelectableTracks(tracks: List<SpotifyTrack>): Pair<List<SpotifyTrack>, Int> {
    val usable = tracks.filterNot { it.isUnresolvable() }
    return usable to (tracks.size - usable.size)
}

private val ARTIST_SEPARATORS = Regex("""\s*[,&]\s*""")

/**
 * Display text for a joined artist list. A catalogue that repeats the group and its members
 * ("A & B, A, B") collapses to each name once; a list with no repeats ("Simon & Garfunkel") is
 * left exactly as the catalogue wrote it, since an `&` can belong to a single act's name.
 */
internal fun displayArtists(artist: String): String {
    val names = artist.split(ARTIST_SEPARATORS).map { it.trim() }.filter { it.isNotEmpty() }
    val unique = names.distinctBy { it.lowercase() }
    return if (unique.size == names.size) artist.trim() else unique.joinToString(", ")
}

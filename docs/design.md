# Design

How Sleeve screens should look and read. The rules here match what the code does
today. If you change one, change the code and this page in the same PR.

## Tokens and components

- Use Material 3 Expressive tokens from `MaterialTheme`: `colorScheme`,
  `typography`, `shapes`. Don't hard-code a hex color in a screen.
- Color carries meaning, and it's the same everywhere:

  | State | Roles |
  | --- | --- |
  | Active or downloading | `primary`, `primaryContainer` |
  | Completed | `tertiary` and its container |
  | Needs attention, unmatched | the amber warning tonal pair |
  | Error | `error`, `errorContainer` |
  | Quiet, canceled | `surfaceContainer`, `onSurfaceVariant` |

- One floating action button per screen. Secondary entry points, like the
  browser, go in the top bar or the drawer.
- One filled button per card. Everything else is a `TextButton` or sits in the
  action sheet. A failed card shows exactly one filled control: **Retry**, or
  **Retry with cookies** when the site wants a signed-in session
  (`errorCardActions`).
- Touch targets are 48.dp, and two buttons never overlap.
- Don't say the same thing twice on one card. A badge that says `Unmatched` sits
  next to a `Review` button, not a second "unmatched" label.

## Section headers and contrast

`PreferenceSubtitle` draws section headers in the accent color pulled 35% toward
`onSurface`. The raw accent was too pale for a cream surface. Don't pass a
lighter `color` into it. If a theme still looks faint, change the mix in one
place.

## Edges, insets, and scrolling

- A scrolling list must clear the gesture bar. Use `clearingNavigationBar()`
  (`ui/common/ListInsets.kt`) on the Scaffold padding: it takes the larger of
  the Scaffold's bottom padding and the navigation-bar inset, then adds 24.dp.
  General and Settings use it.
- A pinned bar over a scrolling list draws a 1.dp line while the list can scroll
  back (`LazyListState.canScrollBackward`). The Downloads tab row does. The slot
  is always 1.dp tall, so the line appearing never moves the list.
- An empty view waits `EMPTY_STATE_SETTLE_MS` (220 ms) before it draws, so it
  never paints over a card that's still fading out. It hides at once when
  content returns, and it draws immediately under reduced motion.
- Artwork that's still loading sits on a `surfaceContainerHighest` surface, so a
  card never opens as a hole (`CardImage`, `ListItemImage`).

## Motion

Spring motion is for moments that matter: the "N streams found" pill, the live
Ghost segments, a completion badge, and list reordering. Gate every animation on
`rememberReducedMotion()`. It returns true when the system animator scale is 0 or
the device is low-RAM, and the screen then falls back to a plain transition.

## Errors

- **Top:** one human summary line and one primary action.
- **Below, collapsed:** the raw output behind a `Details` toggle, next to
  `Copy report`. A traceback, a `yt-dlp` `ERROR:` line, or a URL doesn't belong
  above the fold.
- A known failure gets its own sentence, from `DownloadErrorMessages.messageRes`.
  The fetch sheet (`summarizeFetchError`) and the card both read that table.
- A bot check and a rate limit are different states with different fixes. The
  first needs cookies. The second needs waiting.

## Copy

Short sentences. Active voice. Say what happened and what to do. Skip the
internals.

| Say | Don't say |
| --- | --- |
| `MP4` | `MP4 container` |
| `The site wants a signed-in session. Retry with cookies.` (bot check) | `Site temporarily rate-limited` for a bot check |
| `Site temporarily rate-limited. Try again shortly.` (HTTP 429) | A cookies prompt for a 429 |
| `Downloads/Sleeve` | `/storage/emulated/0/Download/Sleeve` |
| `Sleeve reads track names from Spotify and downloads the audio from YouTube.` | `spotDL pattern`, `public no-login endpoints` |
| `Sort files into folders by field` | `Save files in folders named as respective fields` |
| A blank where the duration is unknown | `0:00` |
| The installed `yt-dlp` version on the Troubleshooting row | `In General settings` |
| `Details` (collapsed) for raw output | A stack trace in the sheet |

`displayStoragePath` makes the folder text. It only shortens shared storage
(`/storage/emulated/N/`, `/sdcard/`). An SD card or app-private path keeps its
full text, so two different places never read the same.

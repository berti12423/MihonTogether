# Share a title with friends (spec, 2026-12-25)

Berti's ask: a share action on the manga page that sends the title to one or more friends without leaving the page, including the source (extension) it was read from, shown to the recipient as "Berti sent you One Piece · via MangaDex".

## What exists

"Recommend a title" (`docs/SOCIAL_API.md`, 2026-10-03): `socialMessage` `send` accepts an optional `content` with an optional `source {id, name, lang, pkg, url?}`, and the chat shows a title card with the source. The 📖 button in a chat picks one title for that one chat. This feature reuses that message; no new collection or callable.

## Android

- Manga details screen: a "Share with friends" action (next to the existing system Share, which stays). Shown only when signed in to the social backend.
- Tapping it opens a bottom sheet over the page: my accepted friends (name, handle, avatar accent; search box when there are more than 8), multi-select, an optional one-line note (≤ 500 chars, same rule as chat text), and Send. Nothing navigates away.
- Send calls `socialMessage {action: "send", otherUid, text: note or null, content}` once per picked friend (sequentially; each with its own `operationId`). `content` is built exactly like the 📖 picker builds it (same projection, `coverUrl` only when "Share covers" is on, `source` from the manga's source: id, name, lang, extension package, title URL when the source has one).
- Result: a snackbar "Sent to 3 friends", or "Sent to 2 of 3 friends" plus the names that failed (e.g. a limit or an unfriend). The sheet closes on full success and stays with the failed friends still picked otherwise.
- Titles from a source in incognito still share (it's an explicit action), but the sheet says "Your friends will see the source" under the title.

## Recipient

- Push: the `message` push for a message with `content` gains an optional `source` (the source name) next to the existing fields (no field removed or renamed). The phone's notification reads "{name} sent you {title} · via {source}" (without " · via …" when absent); older apps ignore the field.
- Chat card (Android and web): the source line reads "via {source name}".
- The chat list preview stays "📖 {title}" (server-built, unchanged).

## Tests

- Android unit tests for the content builder used by the sheet (source fields, cover rule) and the result summary (all sent / partial / none).
- Backend unit test: the push data carries `source` only when the content has one.
- Web test for the card's "via" line.

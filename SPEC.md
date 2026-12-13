# Couchdog source protocol, version 1 (draft)

A **source** brings titles (shows, films) to a household running Couchdog. Couchdog calls the source to read what it
keeps and to ask it for things; the source sends Couchdog events when something changes. Couchdog never asks which
program a source is: it goes by what the source says it can do.

Words: **Couchdog** is the household's server. A **connector** is one program at one address, holding one or more
**sources** (a connector can be a show source and a film source). Every message is JSON (UTF-8); its shape is in
`schemas/`, and `examples/` has one of each.

## 1. Reading and writing JSON

- **Unknown fields are ignored**, never refused. Both sides parse leniently.
- **Every enum is open to new values.** A value a reader doesn't recognise reads as unknown, never as an error;
  senders send only values this spec defines, which is what the schemas check. New values are additive (§3).
- **Optional fields may be absent or `null`**, which mean the same. Lists default to empty.
- Times are ISO 8601 in UTC (`2026-12-13T20:15:00Z`). Sizes are bytes.

## 2. The handshake

`GET /couchdog/source` on the connector, never versioned and needing no token: the first thing Couchdog asks, and how a
connector is recognised on the network. Answer: `schemas/handshake.json`.

```json
{
  "protocol": [1],
  "instance": "9f3c1e0a-4b7d-4c1e-9a55-0d2f6e8b1c34",
  "name": "Example connector",
  "sources": [
    { "key": "shows", "kind": "show", "name": "Shows", "speed": "later", "gives": "library_file",
      "pieces": ["downloads", "searches_again"], "setup": [] }
  ]
}
```

- `instance`: made once when the connector is installed and kept for good. Installed again, it's a new one.
- Each source's `key` is unique within the connector and never changes.
- `pieces` are what the source can do beyond the core (§6). Couchdog uses a piece only when it's listed.
- `setup` lists what the source needs from the household, each field `{key, label, secret, optional}`. A secret is
  never shown again once entered.

## 3. Versions

- `protocol` lists every major version the connector speaks. Couchdog uses the highest one both speak, under
  `/couchdog/v<n>/`.
- **A new major** is for a change that breaks a reader: a field changing meaning, or something required going.
- **Everything else is additive and needs no version**: a new optional field, a new piece, a new enum value, a new
  catalogue in `ids` (§4).
- **Both sides keep speaking the previous major for six months** after the next one is published.
- With no major in common, Couchdog says so in the source's health ("needs updating"). It never fails silently.

## 4. Ids

- **A source's own ids** for titles, episodes and files are positive integers that never change. A source whose ids
  aren't numbers keeps a numbering of its own.
- **A title is named across sources by `ids`**: a map from a catalogue's name to the title's id there, always a
  string: `{"tmdb": "1399", "tvdb": "121361", "imdb": "tt0944947"}`. Names defined now: `tmdb`, `tvdb`, `imdb`.
  Another catalogue is added to this spec by name (lowercase letters and digits), which is additive.
  - A sender includes every id it knows, at least one. **TMDB's is never required.**
  - A reader finds a title by whichever id it has, and keeps and passes on ids it doesn't know. It never drops or
    refuses them.
  - A source's own ids never go in `ids`.
- **Couchdog's id for each source** (a `SourceId`, like `sonarr` or `shows-2`) is given at pairing (§5) and used in
  every path below.

## 5. Pairing

A connector is paired with one Couchdog at a time per pairing; a connector may be paired with several (a test server and the
household's), each pairing apart.

1. The connector shows a **6-digit code** (its log, its own page), valid for 10 minutes.
2. Someone enters it in Couchdog with the connector's address. Couchdog calls `POST /couchdog/pair` on the connector
   (`schemas/pairing.json`): the code, Couchdog's address, the token the connector is to send events with, the `SourceId`
   it gives each source (and whether a source **adopts** an id Couchdog already had), and its **path space**.
3. The connector answers with the token Couchdog is to call it with, a **stream id** for the events of this pairing, and
   its root folders in Couchdog's path space.

Rules:
- **Tokens** are sent as `Authorization: Bearer <token>`. One pair per pairing. The connector refuses any call for a
  `SourceId` its token wasn't paired for, and Couchdog refuses events for one.
- **Adopting** an id: the connector accepts only when its source keeps the same ids the old one did (it's pointed at the
  same program and library), else refuses with `cannot_adopt`.
- **Path space**: Couchdog names the space every path is in (`library`: its own folders; `media_server`: the paths
  its media server lists) and its root folders there. The connector maps its own paths into that space. Each root folder
  the connector answers with must be inside one Couchdog named, else Couchdog ends the pairing and says which folder
  didn't match.
- **Transport**: on the same machine or the containers' own network, plain HTTP is allowed. Across a LAN, HTTPS:
  Couchdog keeps the connector's certificate from pairing and refuses any other (the connector's certificate is usually
  self-signed). Over a tailnet, either. Nothing in this protocol is meant to be reachable from the internet.
- `DELETE /couchdog/pair` (with the pairing's token) unpairs: the connector forgets the tokens and that stream.

## 6. Calls from Couchdog to a source

Under `/couchdog/v1/sources/{sourceId}/`. Types are in `schemas/types.json`.

### Core (every source)

| Call | Answer |
|---|---|
| `GET titles` | every title the source keeps or wants: `{titles: [Title]}` |
| `GET titles/{id}` | `Title`, or 404 |
| `GET titles?ids=<url-encoded ids object>` | `{titles: [Title]}`: those matching any of the ids, usually one |
| `GET titles/{id}/episodes?pictures=true\|false` | `{episodes: [Episode]}` (shows) |
| `GET episodes/{id}/show` | `{title: <id>}` |
| `POST get` `{ids, seasons?, episode?, shown?}` | `GetAnswer`: what it did (below) |
| `POST stop` `{ids, season?}` | `Said` |
| `GET disk` | `{freeBytes, totalBytes}`, or 404 when it can't say |
| `GET imports?since=<time>` | `{imports: [Import]}`: what came into the library since then |
| `GET health` | `Health` |
| `GET upcoming?from=<time>&to=<time>` | `{episodes: [Upcoming]}`: what it expects to air or release then |
| `GET titles/{id}/files` | `{files: [File]}`: its files, with sizes |
| `GET events?stream=<id>&after=<n>` | `{events: [Event]}`: its kept events after `n` (§7) |

- `get` names the title by `ids`. `seasons` are the ones asked for (Couchdog has already decided how many to ask
  for). `episode` with one season asks for that episode alone. `shown` is how Couchdog showed the episode, for a
  source that wants it. The answer: the source's `title` id, the `episodes` it now wants, and `claim`, what of it was
  already there or wanted before this request.
- A source never learns who asked: no person's name or id is ever sent.

### Pieces (only when listed)

| Piece | Calls |
|---|---|
| `downloads` | `POST downloads/status {refs}` → `{statuses}`; `POST downloads/progress {statuses}` → `{statuses}` (cheap, often); `POST downloads/describe {ref}` → `DownloadRef`; `GET titles/{id}/card` → `{name, poster?}` |
| `replaces_copies` | `POST titles/{id}/replace {episodeFiles?}` |
| `searches_again` | `POST titles/{id}/search {season?, episodes?}` |
| `deletes` | `GET recycle-bin` → `{keeps, days?}`; `DELETE titles/{id}`; `DELETE titles/{id}/seasons/{n}`; `POST titles/{id}/delete-files {episodeFiles, searchForReplacements}` |
| `changes_quality` | `GET qualities` → `{qualities: [{id, name}]}`; `POST titles/{id}/quality {quality, search}` |
| `chooses_episodes` | `POST episodes/choose {episodes, wanted, search}`; `POST titles/{id}/seasons/{n}/choose {wanted, search}` |
| `finds_titles` | `GET lookup?q=&kind=` → `{titles: [Found]}` |
| `fixes_stuck` | `POST queue/{item}/fix {action: "import" \| "remove"}` |
| `renames` | `POST titles/{id}/rename {apply}` |
| `controls_downloads` | `POST downloads/control {action: "pause" \| "resume", item?}` |
| `follows_tvdb` | `GET lookup?tvdb=<id>`; `POST follow {ids, seasons}` (a show by TheTVDB's numbering, specials included) |

Every piece's action answers `Said`: `{said, details?}`, its words for the person and anything worth passing on.

### Downloads

A source reports a download up to **`on_disk`**. Whether it's ready to watch (the media server lists it) is
Couchdog's to say, so no source sends `ready`. States: `searching`, `queued`, `downloading`, `importing`, `on_disk`,
`gone` (no longer kept), `stopped` (kept, no longer wanted), `unknown`. A stuck download keeps its state and says why
in `problem`.

### Actions, retries and timeouts

- **Actions** (`POST`, `DELETE`) carry an `Idempotency-Key` header, new for each thing a person did. A source that sees
  a key again answers what it answered the first time and does nothing more. Couchdog never retries an action by
  itself. Reads may be retried.
- **Timeouts** Couchdog keeps: 5 s for `health`, 30 s for other reads, 2 minutes for actions. An action that runs on
  (a search) answers once it has started.

### Errors

A status with `{error, said?}`: 400 `bad_request`, 401 `unauthorized`, 404 `not_found` (no such source, title or
episode), 409 `cannot` (the source can't do that now, or lacks the piece), 503 `not_ready`. `said` is in words for the
person where it helps.

## 7. Events from a source to Couchdog

`POST /couchdog/v1/sources/{sourceId}/events` on Couchdog, with the pairing's events token: `{stream, events:
[Event]}` in the order they happened. Answer: `{taken: <n>}`, the last sequence number Couchdog has taken in that
stream.

- **A stream belongs to one pairing.** Sequence numbers start at 1 and rise by one per event, never reused. The connector
  keeps a counter and a log per pairing.
- **The connector resends everything after `taken`, in order, until it's taken.** Couchdog acknowledges and skips anything
  at or below what it has taken, so a repeat does nothing and nothing arrives out of order.
- **The connector keeps each stream's events for 7 days**, readable with `GET events?stream=&after=`. Couchdog reads it as
  it starts, and on a gap.
- **A new stream** (a new pairing, an adopted id, a connector that lost its data) starts at 1. Couchdog catches up with
  `GET imports?since=` from its last event, or from when the pairing started.

Events (`schemas/events.json`), each `{seq, at, type, ...}`:

| `type` | Fields | Meaning |
|---|---|---|
| `imported` | `title`, `episodes?` | the first copy of something arrived (not an upgrade) |
| `stuck` | `title`, `episodes?`, `item?`, `problem?`, `name?` | a download it can't finish on its own |
| `changed` | `title?` | anything else that changes a download: a copy found, a failure, something deleted |
| `files_gone` | `paths` | files (or a title's whole folder) left the library |
| `files_renamed` | `renames: [{from, to}]` | the same files at new paths |
| `files_replaced` | `replacements: [{from, to}]` | an upgrade replaced files; sent after their `files_gone` |

Paths are in the pairing's path space (§5).

## 8. Health

`GET health` → `{state, said?, eventsSent?}`: `fine`, `problems` (with `said`: its own words for each, "the
provider refused the password"), or `unknown`. `eventsSent` is the last number the connector has written in each of its
streams (by stream id), so Couchdog can tell when events it hasn't taken are waiting. Couchdog adds `not_answering` itself when the source
doesn't answer within 5 s.

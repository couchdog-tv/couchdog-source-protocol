# Couchdog source protocol, version 1 (draft)

A **source** brings titles (shows, films) to a household running Couchdog. Couchdog calls the source to read what it
keeps and to ask it for things; when something changes, the source has an event for Couchdog, which it sends or
Couchdog reads (§7). Couchdog never asks which
program a source is: it goes by what the source says it can do.

Words: **Couchdog** is the household's server. A **connector** is one program at one address, holding one or more
**sources** (a connector can be a show source and a film source). Every message is JSON (UTF-8). Its shape is in
`schemas/`, which every call below names; `examples/` has examples, all checked by `scripts/check.py`.

## 1. Reading and writing JSON

- **Unknown fields are ignored**, never refused. Both sides parse leniently, and the schemas leave objects open.
- **Optional fields**: a sender leaves an optional field out when it has nothing to say, and sends `null` only where a
  schema allows it. A reader treats `null` as absent. Absent lists are empty; absent booleans are `false`.
- **Enums are open.** A sender sends only the values of the revision it speaks (§3), which is what the schemas check.
  A reader takes a value it doesn't recognise as unknown, never as an error: an unknown `piece` is ignored, an unknown
  download `state` reads as "can't say", an unknown health `state` reads as `problems`, keeping its `said` (§8), an
  unknown `error` is read by its HTTP status (§6.6). A source whose `kind`,
  `speed` or `gives` Couchdog doesn't recognise, or a connector whose `events` it doesn't, isn't used, and Couchdog
  says so in its health ("needs a newer Couchdog").
- **Times** are RFC 3339 in UTC, with an upper case `T` and `Z` (`2026-12-13T20:15:00Z`; fractions of a second
  allowed). **Dates** (a release, an air date) are `YYYY-MM-DD`. In a query string, a time is percent-encoded like any
  value. **Sizes** are bytes.
- **Integers** are written without a fraction or an exponent (`12`, never `12.0`).
- Every body is sent with `Content-Type: application/json`, errors included.

## 2. The handshake

`GET /couchdog/source` on the connector, never versioned and needing no token: the first thing Couchdog asks, and how
a connector is recognised on the network. It says nothing secret. Answer: `handshake.json`.

```json
{
  "protocol": [1],
  "revision": 1,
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
- `gives` is what the source brings: `library_file`, files in the library, which Couchdog's media server lists and
  plays (a download manager); `place_to_watch`, where a title can be watched outside Couchdog (another app or
  service), with nothing for Couchdog itself to play; `stream` (revision 2), something Couchdog's own player plays,
  with no files (§6.7).
- `pieces` are what the source can do beyond the core (§6.2). Couchdog uses a piece only when it's listed.
- `setup` lists what the source needs from the household, each `{key, label, secret, optional}`. A secret is never
  shown again once entered.
- `pairing` (revision 5, required from it on) says where the pairing code is: the connector's pairing page, and a
  sentence on how to get it (§5); with `on_request` (revision 8), an open connector also gives a Couchdog that asks a
  code of its own (§5).
- `events` (revision 6) says how its events are delivered (§7): `send`, it sends them to Couchdog, or `read`, Couchdog
  reads them from it. Absent, it's `send`. It's the connector's as a whole, as it runs: one that can do both (sending
  at home, read where it's on the internet) says which it does there, as its own settings say.

## 3. Versions and revisions

- `protocol` lists every **major version** the connector speaks. Couchdog uses the highest one both speak, under
  `/couchdog/v<n>/`. A new major is for a change that breaks a reader: a field changing meaning, or something required
  going. **Both sides keep speaking the previous major for six months** after the next is published.
- Within a major, the spec has **revisions** (1, 2, …), each published with its schemas (tagged `v1.r<n>`). A revision
  adds: an optional field, a piece, an enum value, an event type, a catalogue in `ids` (§4). `revision` in the handshake
  says which one the connector was written to; a reader written to an older one still reads it (§1). Couchdog sends a
  connector only what its revision defines. A connector doesn't send a field, a value or an event type that a later
  revision than the one it says adds; other catalogues' ids are passed on all the same (§4). A revision can also ask
  more of a connector written to it, as revision 5 does, but never of a Couchdog: what any Couchdog sent before is still
  taken.
- **Revision 2** adds sources that give a stream Couchdog's own player plays (§6.7): `gives: stream`, a film's or
  episode's `playable`, the play calls, the `reads_ahead` piece, the `playable_changed` event and the errors
  `play_limit` and `not_in_region`; `follow` with absent or empty `seasons` following a show with nothing wanted
  (§6.2); `seasons: "all"` and `future` for `get` and `follow`, with the `follows_future` piece (§6.1); the health
  state `needs_setup` (§8); and where connectors listen and how they're found (§5).
- **Revision 3** adds a playable's `credit` and `licence` (§6.7), so a title's page can show them without a Play, and
  `playable_changed` when they change.
- **Revision 4** adds a connector's own updates (§9): the handshake's `update`, and `GET` and `POST
  /couchdog/v1/update`.
- **Revision 5** adds the pairing page (§5): the handshake's `pairing`, required from this revision on, a page that
  shows the code to the household, and events going back only to the address a pairing came from. That rule applies
  to new pairings: one made before keeps its address. A Couchdog of any revision meets it, and names the address its
  request comes from, or one the connector's settings allow (§5).
- **Revision 6** adds connectors whose events Couchdog reads (§7): the handshake's `events`; a connector whose events
  are read taking a pairing from any address, and giving each visitor to its page a code of their own (§5); `after`
  as what Couchdog has taken; a `gone` naming the first event still kept (§7); and a connector at a public name,
  checked by that name with nothing pinned (§5); and Couchdog's `revision` in its pairing request. A Couchdog before
  revision 6 sends none, so a connector open to anyone (§5) refuses its pairing: it would pin a certificate that is
  renewed, and expect events that are never sent; so does a connector checked by its name (§5), for the first reason. A
  connector whose events are read, whose page is only the household's and that isn't checked by its name may still
  pair with one, which gets its events by catching up, as for any connector (§7): as it starts,
  and when health's `eventsSent` says it's behind.
- **Revision 7** adds a download's queue items (§6.3): a status's `items`, each the `item` that `POST queue/{item}/fix`
  and `POST downloads/control` take, so Couchdog can fix or pause one download it was told about by `downloads/status`.
  A source written to revision 7 that lists `fixes_stuck` or `controls_downloads` gives them. A Couchdog before
  revision 7 ignores them (§1).
- **Revision 8** adds a code on request (§5): an open connector's `pairing.on_request`, and `POST
  /couchdog/pair/code`, which gives the Couchdog that asks a code as its page gives a visitor one, so pairing with it
  takes one tap. A Couchdog before revision 8 never asks, and pairs with the code from the page as before.
- **Revision 9** adds the second default port pair, 8810 and 8811 (§5), and asks of a connector written to it that a
  delete stops the title's downloads (§6.2). A Couchdog before revision 9 looks only at 8789 and 8790.
- **Revision 10** adds when a title came out to what `lookup` finds (§6.2): `released` and `firstAired`; and says how
  Couchdog uses the answer, and asks a connector written to it to answer a search within 10 s (§6.5). A Couchdog
  before revision 10 ignores the dates (§1).
- **Revision 11** adds, all optional: a source's `problems` in its health, each with an `id`, whether it's `retrying`
  and an `action` that opens the page where it's put right (§8); the connector's `folders`, every one missing in a
  `path_mismatch` and those in use in health, with what Couchdog should skip (§5); `POST /couchdog/v1/folders`, by which
  Couchdog tells a paired connector its folders have changed (§5); and `reading`, how far a source's first read of its
  titles has got (§8). Of a connector written to it, it asks that `needs_setup` is said whatever else is wrong (§8), and
  that one that lost its titles never gives those it has found again as all there are (§6.1). A Couchdog before revision
  11 ignores the new fields (§1), never makes the call, and goes by `said` as before, which still says everything.
- **Older Couchdogs**: a Couchdog names in its pairing request only the sources it will use, and the connector answers
  only those (§5). A revision-1 Couchdog never names a stream source (a `gives` it doesn't know isn't used, §1), so it
  never sees `"roots": []`.
- With no major in common, Couchdog says so in the source's health ("needs updating"). It never fails silently.
- The conformance kit (`kit/`) checks a connector against every major it lists, at the revision it says.

## 4. Ids

- **A source's own ids** for titles, episodes, files and queue items are integers from 1 to 2147483647 (32 bits, as
  Couchdog and the \*arr apps read them) that never change. A source whose own ids aren't such numbers keeps a
  numbering of its own.
- **A title is named across sources by `ids`**: a map from a catalogue's name to the title's id there, always a
  non-empty string: `{"tmdb": "1399", "tvdb": "121361", "imdb": "tt0944947"}`. Names defined now: `tmdb` and `tvdb`
  (digits) and `imdb` (`tt` and digits). Another catalogue is added in a revision by name (lowercase letters and
  digits).
  - A sender includes every id it knows, at least one. **TMDB's is never required.**
  - A reader finds a title by whichever id it has, and keeps and passes on ids it doesn't know. It never drops or
    refuses them.
  - A source's own ids never go in `ids`.
  - In a query string, `ids` is the JSON object, percent-encoded: `GET titles?ids=%7B%22tvdb%22%3A%22121361%22%7D`.
- **Couchdog's id for each source** (a `SourceId`, like `sonarr` or `shows-2`) is given at pairing (§5) and used in
  every path below.

## 5. Pairing

A connector can be paired with several Couchdogs (a test server and the household's), each pairing apart, and a
Couchdog with several connectors.

**Finding connectors.** A client looks for connectors at a list of default port pairs: **8789 (HTTP) and 8790
(HTTPS)**, and, from revision 9, **8810 (HTTP) and 8811 (HTTPS)**, so two connectors can share a machine, each on a
pair of its own. A connector picks one pair as its default (another port can be set), and a client looks at every pair
on the list, in no order that matters: when both pairs answer, both connectors are offered. A Couchdog written before
revision 9 knows only the first pair, so a connector on the second is added there by its address. A third connector on
one machine, or two that chose the same pair, need a port set, and are added by their address. The spec never says
which program uses which pair: a client asks the handshake. A connector may also
advertise itself by mDNS/DNS-SD as `_couchdog-source._tcp`, with TXT records `name=` (its name, as in its
handshake) and `tls=0|1` (whether that port is HTTPS). So a client can find any connector without knowing which
program it is, then ask its handshake. Anything on the network can advertise, so a client offers a connector found on
another machine only when it advertises `tls=1`, where the certificate's check guards pairing (step 2); plain HTTP (at any
port of the list) is offered only on the same machine or its containers' network. The TXT `name` is unverified, and shown as such until
the connector is paired. The conformance kit checks none of this: it's given the address.

**Its pairing page** (revision 5). The handshake says where the code is shown, in `pairing`:

```json
"pairing": { "page": "/pair", "port": 8789, "tls": false,
             "said": "Sign in to Example connector's page; the code is under Pair." }
```

- `page` is the page's path: `/` and then printable ASCII, with no `/` next, no `\` and no space. It's on the host
  Couchdog reached the connector at, so a connector never needs to know its own name: a client puts the scheme, that
  host, the port and the path together, and never resolves the path against an address. `port` and `tls` (whether
  it's HTTPS) are where the page is when that isn't the address Couchdog called; each is that address's own when
  absent. Where it can, a connector serves the page on the address Couchdog calls, and leaves both out: in a container
  it can't know the port it's published on.
- That host is Couchdog's view of the connector. Where another device can't reach it (a loopback address, a
  container's name), a client shows `said` with no link.
- `said` is one plain sentence for whoever is pairing, on how to get the code ("Open Example connector's page and
  enter the code it shows."). Couchdog shows it as it says it.
- **The page shows the code to the household**: to anyone who reaches it from the same machine, a private network
  (RFC 1918, link-local, IPv6 unique local) or over the household's tailnet, or only behind the connector's own
  sign-in when what the page holds needs one. It's never shown only on the connector's own machine. It shows the code
  that's good now, and says it changes every 10 minutes; over HTTPS, the certificate's check too (step 1). It works in
  a phone's browser.
- **A connector whose events are read** (§7, revision 6) may show its page to anyone, from anywhere, when it gives
  each visitor a code of their own (below): it is then **open to anyone**, and pairing with it gets only what it serves
  every Couchdog it's paired with. So an open connector:
  - has only stream sources (`gives: stream`, §6.7), whose pieces only read (`reads_ahead`): no source of its brings
    anything into a library, and every call that would change what it holds is `unsupported`;
  - never updates itself at a Couchdog's asking: its handshake's `update` is absent or `reports`, and
    `POST /couchdog/v1/update` is never `202` (§9);
  - keeps each pairing's own state apart: its token, its streams, their events and test events, and whatever it
    counts for it are that pairing's alone, and no call made with one pairing's token reads or changes another's;
  - takes only a pairing request whose `revision` is 6 or later (`bad_request` otherwise, saying it needs a newer
    Couchdog).
- **A code on request** (revision 8): an open connector may also give a code to a Couchdog that asks, so whoever is
  pairing needn't fetch it from the page and type it in. Its handshake then says `"on_request": true` in `pairing`, and
  `POST /couchdog/pair/code` (`pairing.json#/$defs/CodeRequest`, Couchdog's `revision`, 8 or later) answers
  `pairing.json#/$defs/CodeAnswer`: a code and when it stops being good (`until`), each as a visit to the page gets
  them (a code of its own, 10 minutes, used once), counted against the address the request came from as a visit is.
  Asked for more than it gives that address, `too_many` (429, with `Retry-After`); holding as many codes or pairings as
  it takes, `not_ready` (503). Couchdog asks for one when it pairs, never before, and pairs with it at once.
  - **What the connector does on this route**, so the code goes only to the program that asked, never to a web page:
    - it gives a code only to a request whose `Content-Type` is `application/json`, refusing any other (or none) with
      `bad_request` and no code, whatever the body: that's the one a page on another site can't send without asking
      the browser first (a CORS preflight);
    - it answers no CORS on it: no `Access-Control-Allow-*` header on any answer, a preflight's included, so a browser
      never sends the request and no page reads a code;
    - it should refuse (`bad_request`) a request that carries `Origin`, `Sec-Fetch-Site` or `Sec-Fetch-Mode`, which a
      browser adds to what a page sends and a Couchdog never does, so a proxy in front that adds CORS can't undo the
      rest.
  - **Its page**, as it now shares a count with the Couchdog that asks (a household's browsers and its Couchdog are
    often one address): an open connector that says `on_request` should make a code only for a visit, a top-level
    navigation (`Sec-Fetch-Dest: document` with `Sec-Fetch-Mode: navigate`, or a request without them), answering any
    other load (an image, a frame, a script on another site) without one, and should forbid framing it
    (`Content-Security-Policy: frame-ancestors 'none'`), so no other site can spend a visitor's codes by loading it.
  - It gives nobody more than the page does: anyone may visit the page and be given a code, and an open connector
    serves every pairing alike.
  - **Couchdog's side**: it acts on `on_request` only from a connector written to revision 8 or later (an earlier
    one's means nothing, §1). An ask that's refused for anything but `too_many` (whose count the page shares), that
    isn't answered, or whose answer isn't a `CodeAnswer`, falls back to the page: Couchdog asks for the code its page
    shows, as for any connector, so one whose route is broken (a proxy without it, a partial deploy) can still be
    paired.
  - Only an open connector says `on_request`. A connector whose page is the household's own never gives a code to
    whoever asks: being on the household's network, or behind its sign-in, is what its code proves.
- **So it can be checked**: the code is in the page as text, not only drawn by a script. Tags and spaces may stand
  between its digits, and one hyphen in the middle with no space beside it, as `123-456` (or a non-breaking hyphen or
  an en dash), whichever revision the connector is written to. Only the page shows it so: in a call, a code is its 6
  digits alone. A page behind a sign-in asks for it by redirecting to the sign-in or answering `401`, never with a
  `200` that shows something else, or a `403`, which reads as the page refusing.

1. **The connector shows a code**: 6 digits, valid for 10 minutes, used once, in its log and on its pairing page. Where
   it's reached over HTTPS with a certificate of its own (not one checked by its name, below) it also shows its
   certificate's **check**: the first 8 characters of the SHA-256 of its
   certificate (DER-encoded), in base32 (RFC 4648's alphabet, upper case, no padding). Its SHA-256 starting
   `e3b0c44298…`, the check is `4OYMIQUY`.
2. **Someone enters the code in Couchdog**, with the connector's address. Over HTTPS, unless it checks the connector
   by its name (Transport, below), Couchdog shows the check of the certificate it sees and asks them to confirm it's
   the one the connector shows. Then Couchdog calls `POST
   /couchdog/pair` on the connector (`pairing.json#/$defs/Request`).
3. **The connector answers** (`pairing.json#/$defs/Answer`) with the token Couchdog calls it with, for each source
   its event **stream** id and its root folders, and `pairedAt`, its own time at pairing, which Couchdog keeps (§7).

The request carries the code; Couchdog's own `instance` and address; the token the connector is to send events with;
Couchdog's certificate fingerprint if its address is HTTPS (the connector pins it); the `SourceId` for each source
being paired, and whether it **adopts** an id Couchdog already had; and Couchdog's **path space**.

Rules:
- **Codes**: a wrong code counts against it; after 5 wrong codes the connector makes a new one, and past 20 wrong
  codes in an hour it answers `too_many`. A code is used by the pairing it makes, and is wrong from then on
  (`wrong_code`), except that the same request repeated with the same code and `couchdog.instance` within the code's
  10 minutes (an answer that was lost) gets the same answer again. A request refused for anything but its code
  (`bad_request`, `unknown_source`, `cannot_adopt`, `path_mismatch`) neither uses the code nor counts against it, so
  it can be corrected and sent again.
- **Each visitor's own code** (revision 6), on the page of a connector whose events are read, open to anyone (above):
  each visit gets a code of its own, valid for 10 minutes and used once, as above. A wrong code is no one code's, so
  it counts against the address it came from: past 20 in an hour from one address, that address is answered
  `too_many`. The connector limits how many codes it gives one address and how many it holds at once, and forgets a
  pairing that never calls it, with numbers of its own.
- **Events go back only to the Couchdog that paired** (revision 5). Checked before the code, so a refusal neither uses
  it nor counts against it (`bad_request`, which says what was named, where the request came from, and the setting
  below):
  - `couchdog.address`'s host must be the address the request came from, or a name that resolves to it. A request
    from this machine (over loopback, or from one of its own addresses) may name any of this machine's own addresses.
    An IPv4-mapped IPv6 address (`::ffff:192.168.1.5`) is its IPv4 address.
  - **Events go to the address that was checked**, never to the name looked up again: a name can resolve to other
    addresses later, or to several at once. (A certificate is matched by its SHA-256 alone, so no name is needed.)
  - **Behind a proxy or port forwarding that every request comes through** (a reverse proxy on its machine, a rootless
    container's port forwarding, which shows every request as from its gateway), the address a request came from
    says nothing of who sent it. The connector takes the sender's address from the proxy only where it trusts the
    proxy to say so, and otherwise allows only the addresses its setting names (below).
  - **A setting of its own**: every connector lets whoever runs it name other Couchdog addresses that may be paired
    with, each a scheme, host and port, for address translation (a container's published port, a rootless
    container's gateway) and for a pairing made from elsewhere. Only an address named whole is allowed, never a host
    on any port.
  - This is what makes showing the code on the home network safe: a pretend Couchdog that pairs can't send the
    connector's events anywhere but to itself, and gets only what the connector would serve any Couchdog it's paired
    with.
  - **A connector whose events are read** (§7, revision 6) never calls Couchdog, so it skips this check and takes a
    pairing from any address: from behind a router, a request comes from the router's public address.
- **Pairing again**: a pairing from a Couchdog `instance` the connector is already paired with replaces the old one:
  old tokens and streams end. New streams start (§7). **An open connector never ends a pairing for another**: an
  `instance` isn't secret (every connector a Couchdog pairs with learns it), so a pairing naming one it already has is
  a pairing of its own beside the old one, which goes once it's unused (above). A stream source accepts `adopt` from
  it as from the same `instance` pairing again.
- **Sources**: the request names at least one of the connector's sources, the ones Couchdog will use; it can leave
  some out. The connector answers for the sources named, and no others. A key the connector doesn't have is
  `unknown_source`.
- **Adopting** an id: the connector accepts only when its source keeps the same ids the old one did (pointed at the
  same program and library), else `cannot_adopt`. A stream source accepts it only from the same Couchdog
  `instance` pairing again with the same `sourceId`.
- **Path space**: Couchdog names the space every path is in (`library`: its own folders; `media_server`: the paths its
  media server lists) and its root folders there. The connector maps its own paths into that space. Each root folder
  it answers with must be one of Couchdog's roots or inside one, by whole path segments (`/data/tv/Anime` is inside
  `/data/tv`; `/data/tv2` isn't), else `path_mismatch`, naming the folder. Every path is absolute in its space
  (`/data/tv`, or on Windows `D:\Media\TV`, either slash, its letters' case not counting), and never has a `.` or `..`
  segment. Couchdog ignores, and logs, any path a connector later sends that isn't inside the roots it answered with
  (at pairing, or since to `POST /couchdog/v1/folders`, below).
  A **stream source** (§6.7) has no files, so it always answers with no roots (`"roots": []`), and Couchdog accepts
  that from it alone; every other source answers at least one. The request's `space` is sent all the same, and a
  stream source ignores it.
- **Folders Couchdog doesn't have** (revision 11). A `path_mismatch` can carry `folders`, so Couchdog can name every one
  at once and offer to add them, then pair again with the same code, which the refusal didn't use up:

  ```json
  { "error": "path_mismatch", "said": "Couchdog doesn't have D:\\Movies or E:\\Shows.",
    "folders": {
      "titles": [ { "kind": "movie", "path": "D:\\Movies" }, { "kind": "show", "path": "E:\\Shows" } ],
      "skip": [ "D:\\Example connector downloads" ],
      "change": { "page": "/folders" } } }
  ```

  - `titles`: **every** folder Couchdog doesn't have, for the sources the request names, each with the `kind` of the
    source that puts titles there (a folder two kinds share is there twice). In health (§8) it's every folder the
    source uses, whether Couchdog has it or not.
  - **`unmapped: true`** on a folder says its path is the connector's own view (a container's), which it couldn't map
    into Couchdog's space. The same path can be another folder where Couchdog runs, so Couchdog shows one only as the
    connector's words: it never offers to add it, opens it or compares it with a folder of its own, and says where to
    change it in the connector instead (`change`, which a connector sends with one). Every other path here is in
    Couchdog's space, as everywhere.
  - `skip`: folders **the connector itself writes to**, holding what isn't a title to watch: its downloads still under
    way, its own recycle bin. Never a folder of the household's, whatever is in it: only what the connector puts there
    is hidden. Couchdog shows nothing in them, even when it plays from a folder they're in (a whole drive). They're sent
    wherever they are, as Couchdog's folders can change; one the connector can't map is left out. Couchdog ignores one
    that is a drive's or a share's root, or that is, or holds, a folder of its own or one any source keeps titles in. It
    shows its owner what it skips and for which connector, goes on skipping it while the connector doesn't answer, and
    stops when it's unpaired.
  - `change`: how someone changes these folders in the connector, for whoever would rather do that than add them to
    Couchdog. `page` is a page of the connector's that can, as an action's is (§8); `said`, one plain sentence on where
    it's done when no page can ("Run Example connector's Setup again."). At least one of the two.
  - **Only after the right code**: a request whose code is wrong or expired is refused for that, and names no folder.
  - Only folders Couchdog doesn't have are named in a refusal, and at least one is.
  - `said` names every folder too, for a Couchdog before revision 11.
  - **Couchdog's side**: a folder named here is only a name. Couchdog adds none by itself: its owner does, having been
    shown them, and Couchdog judges each as it would one typed in. It doesn't open a network path a connector named
    until then, as opening one can send the machine's sign-in to whoever is there: any path that starts with two slashes,
    of either kind (`\\nas\media`, `//nas/media`, `\\?\UNC\nas\media`). Nobody approves a `skip`, so Couchdog never opens
    one: it only compares it, as text, with the paths it has.
  - **Limits**: at most 200 `titles` and 200 to `skip`, a path at most 4096 characters, and `change`'s `said` 500.
    Couchdog may ignore what's over. One it can't read is left out alone, and the rest is used. Words and paths are
    plain text, as a problem's are (§8).
- **When folders change after pairing** (revision 11). Either side can change its folders later, and neither needs a new
  pairing:
  - **The connector's**: its health's `folders` (§8) say what it uses now, and Couchdog compares them with its own. A
    folder Couchdog doesn't have is offered to its owner as when pairing. Until Couchdog has it, the connector should go
    on putting new titles where Couchdog looks: it's listed in `titles` from when it's chosen, used or not.
  - **Couchdog's**: `POST /couchdog/v1/folders`, a call to the connector as a whole with its pairing's token
    (`unauthorized` without one): `{"space": {"kind": "library", "roots": ["D:\\Movies", "E:\\Shows"]}}`, as in the
    pairing request (`calls.json#/$defs/FoldersRequest`). It takes the place of the space the pairing was made with. The
    answer, `FoldersAnswer`, is each of the pairing's sources with its root folders, as at pairing, but only those
    Couchdog has: one it doesn't is left out, never refused, so here a source that isn't a stream can have none
    (`"roots": []`). Couchdog checks them as it does at pairing: one that isn't in its own folders, or that overlaps
    another source's, isn't used, and it says so. From then on the rest are the source's roots, on both sides.
  - It isn't an action (§6.4): the same again changes nothing, so it needs no key and may be retried. It's answered
    within a read's timeout.
  - **A connector that sends `folders` in its health has this call**, and Couchdog makes it only to one that does: as
    Couchdog starts, and whenever its own folders, or the `titles` in one of its sources' health, aren't what they were
    at the last call that was answered. So a folder the connector starts using inside one Couchdog already has (`D:\Films 2`,
    with all of `D:\`) is one of its roots as soon as health says it. A call that isn't answered is made again the next
    time health is.
- **Tokens** are sent as `Authorization: Bearer <token>`, at least 32 characters, random. One pair per pairing. The
  connector refuses a call for a `SourceId` its token wasn't paired for (`forbidden`), and Couchdog refuses events for
  one.
- **Transport**: on the same machine, the containers' own network or a tailnet, plain HTTP is allowed. Across a LAN,
  HTTPS: each side keeps the other's certificate from pairing and refuses any other. A pinned certificate is matched by
  its SHA-256 alone, never by the name it was made for or who signed it (each side's is its own, self-signed). Only a
  connector whose events are read is meant to be reachable from the internet (below); Couchdog never is.
- **Checked by its name** (revision 6): a connector at an `https` address with a domain name
  (`https://archive.example.com`), whose certificate is valid for that name by the public certificate authorities
  Couchdog trusts, is checked as the web is, by its name, and nothing is pinned, so its certificate can be renewed.
  Couchdog asks nobody to confirm a check for it, and the connector's page shows none. Such a connector takes only a
  pairing request whose `revision` is 6 or later (`bad_request` otherwise, saying it needs a newer Couchdog): a
  Couchdog before revision 6 would pin its certificate, and lose it at the certificate's next renewal. A pairing keeps the way it was
  checked: a connector checked by its name at pairing is always checked by its name, and one whose certificate was
  pinned is always pinned. An address that's an IP address, or plain HTTP, is never checked by name.
  - **A name whose certificate isn't valid for it** is checked as a certificate of its own: Couchdog shows the check
    of the one it sees, and says to pair only if the connector's page shows the same check. A page that shows no check
    is one checked by its name, so someone else's certificate is in the way: they don't pair.
  - **A connector whose events are read** (§7) is reached at its name or not at all: Couchdog never pins one, and pairs
    with one at `https` only when it's checked by its name.
- **Unpairing**: Couchdog calls `DELETE /couchdog/pair` with the pairing's token, and the connector forgets the
  tokens and streams, answering `204`; that token is `unauthorized` from then on. Unpaired on the connector's side (its
  own page), it does the same; Couchdog learns it from a `401` and says so in the source's health.
- Pairing errors (`Error`, §6.6): `bad_request` (400), `wrong_code` (401), `code_expired` (410), `too_many` (429),
  `unknown_source` (400), `cannot_adopt` (409), `path_mismatch` (409); and asking for a code (revision 8): `bad_request`
  (400, a body that isn't JSON, or a `revision` before 8), `too_many` (429), `not_ready` (503).

## 6. Calls from Couchdog to a source

Under `/couchdog/v1/sources/{sourceId}/`. Schemas: `calls.json` (named below by their `$defs`) and `types.json`.

### 6.1 Core (every source)

| Call | Body | Answer |
|---|---|---|
| `GET titles?after=&limit=` | | `TitlePage` |
| `GET titles/{id}` | | `Title` |
| `GET titles?ids=` | | `Titles` (those matching any of the ids, usually one; none is `{"titles": []}`) |
| `GET titles/{id}/episodes?pictures=` | | `Episodes` (shows) |
| `GET episodes/{id}/show` | | `ShowOf` |
| `POST get` | `GetRequest` | `GetAnswer` |
| `POST stop` | `StopRequest` | `Said` |
| `GET disk` | | `Disk`, or `404` (`not_found`) when it can't say |
| `GET imports?since=&until=` | | `Imports`: what came into the library since then (and before `until`, when given) |
| `GET health` | | `Health` (§8) |
| `GET upcoming?from=&to=` | | `UpcomingList`: what it expects to air or come out then |
| `GET titles/{id}/files` | | `Files` |
| `GET events?stream=&after=` | | `EventPage` (§7) |
| `POST events/test` | | `Said`: a `test` event written to its stream and sent (§7) |

- **`titles` comes in pages**, in order of id: `after` (an id; none for the first page) and `limit` (default 500, at
  most 1000; a larger one is read as 1000). The answer has `next` (the `after` for the next page) while there are
  more.
- **A list never leaves out, as if it were whole, titles it may have given before** (revision 11): a Couchdog takes a list
  read to its end as all there is, and drops what isn't in it.
  - **Reading for the first time**, a source lists what it has found so far, and its events say what it finds after (§7).
    Nothing was given before, so nothing is dropped, and titles appear as they're found in a Couchdog of any revision.
  - **Having lost what it had**, a source answers `GET titles` with `not_ready` until it has read to the end again, and
    Couchdog keeps what it knows. So it does for a title it can't find (`GET titles/{id}` and what's under it, `GET
    titles?ids=` with none of them), never `not_found` or an empty answer: it may be one it hasn't read again.
- **`imports`**: each entry is one import (a film, or a show's episode), at the time it came in. `since` is inclusive
  (an import at exactly `since` is in the answer) and `until` exclusive. An import's time never changes, and its entry
  here and its `imported` event (§7) carry the same time, to the millisecond: however each is written (§1), they read
  as the same instant, and a source that keeps finer times keeps them, but an import is known by its time truncated
  to the millisecond. Couchdog knows an import it already told by its source, title, episode and that time.
- **`get`** names the title by `ids`. `seasons` are the ones asked for (Couchdog has already decided how many): a list
  of season numbers, or from revision 2 the string `"all"`: every regular season with at least one episode aired (or
  released) now, never season 0 (specials only when listed as a number), in `get` and `follow` alike. Seasons yet to
  come, announced or not, are `future`'s: from revision 2, `future: true` also wants the seasons that come out later;
  a source offers it only when its handshake lists the `follows_future` piece, and without it `future: true` is
  `unsupported` and nothing is done (where §6.4's order checks for the call). From revision 2, nothing is implied by
  leaving a field out: no `seasons` (or an empty list) wants no season, and no `future` wants none to come. A
  revision-1 source's handling of a show's `get` without `seasons` is undefined, so Couchdog always sends `seasons` to
  one (as for `follow`, §6.2). With `episode`,
  `seasons` is exactly one season and only that episode is asked for. `shown` is how Couchdog showed the
  episode, for a source that wants it. The answer: the source's `title` id; the `episodes` it now wants (ids; empty for
  a film); and `claim`, what this request added: `seasons` newly wanted (as numbers, for `"all"` too), `alreadyHere` (everything asked for was
  already on disk) and `alreadyWanted` (it was already being got). `said` is optional words for the person. Asked
  again for what it already wants, it claims nothing new: `seasons` empty, and `alreadyWanted` or `alreadyHere`.
- **`stop`** stops getting the title (with `season`, that season): it's no longer `wanted`, and what's on disk stays.
  Without `season` it also ends `future`. A title's `future` (revision 2, from a source with `follows_future`) says
  whether it's following the seasons to come.
- **A source never learns who asked**: no person's name or id is ever sent.
- **A stream source** (§6.7) brings nothing into the library, so `get`, `stop`, `disk`, `imports` and
  `titles/{id}/files` are `unsupported` for it; `upcoming` lists what it expects to add, or nothing.

### 6.2 Pieces (only when listed)

| Piece | Calls (body → answer) |
|---|---|
| `downloads` | `POST downloads/status` `Refs` → `Statuses`; `POST downloads/progress` `Statuses` → `Statuses` (cheap, often); `POST downloads/describe` `Ref` → `DownloadRef`; `GET titles/{id}/card` → `Card` |
| `replaces_copies` | `POST titles/{id}/replace` `Replace` → `Said` |
| `searches_again` | `POST titles/{id}/search` `Search` → `Said` |
| `deletes` | `GET recycle-bin` → `RecycleBin`; `DELETE titles/{id}` → `Said`; `DELETE titles/{id}/seasons/{n}` → `Said`; `POST titles/{id}/delete-files` `DeleteFiles` → `Said` |
| `changes_quality` | `GET qualities` → `Qualities`; `POST titles/{id}/quality` `SetQuality` → `Said` |
| `chooses_episodes` | `POST episodes/choose` `ChooseEpisodes` → `Said`; `POST titles/{id}/seasons/{n}/choose` `ChooseSeason` → `Said` |
| `finds_titles` | `GET lookup?q=&kind=` → `FoundList` |
| `fixes_stuck` | `POST queue/{item}/fix` `Fix` → `Said` |
| `renames` | `POST titles/{id}/rename` `Rename` → `Said` |
| `controls_downloads` | `POST downloads/control` `Control` → `Said` |
| `follows_tvdb` | `GET lookup?tvdb=` → `FoundList`; `POST follow` `Follow` → `GetAnswer` (a show by TheTVDB's numbering, specials included) |
| `follows_future` | no calls of its own: `future: true` in `POST get` and `POST follow` (revision 2) |

`Said` is `{said, details?}`: words for the person, and anything worth passing on. A source without a piece answers
its calls `unsupported`. `GET lookup` is two pieces' call, told apart by its query: with `q`, it's `finds_titles`'s;
with `tvdb`, `follows_tvdb`'s. `follow`'s `seasons` are the ones wanted, a list or `"all"`, and its `future` is as
`get`'s (§6.1). From revision 2, absent or empty, the show is
followed with nothing wanted, and a show already followed keeps what it wants (nothing is unwanted); to a revision-1
connector, Couchdog sends `seasons: []` explicitly.

**Finding titles** (`lookup` with `q`). A person is typing: Couchdog asks at each pause, every source that finds titles
at once, beside a catalogue of its own when it has one, and shows what each finds as it comes. Couchdog's side here is
from revision 10; an earlier one may do otherwise.
- **Answer soon.** Titles that arrive within about a second are shown together, later ones as they come, and after 10 s
  Couchdog stops waiting (§6.5). A short list now is better than a long one later.
- **Best match first.** A title is *called what was typed* when its `name` has the letters and digits typed in it, in a
  row, whatever their case, accents, spaces and punctuation; when only two are typed, they must be all of it, but for an
  article such as "The". Couchdog puts those first, a name that is exactly what was typed before the others, and
  otherwise keeps each source's order; with only two typed, it shows no others. Where a catalogue of its own has
  answered, it adds only titles called what was typed. It may show only the first few.
- **Every id it knows goes in `ids`** (§4), `tmdb` above all, as the same title found in two places is then shown once.
  Of the titles that come without `tmdb`, Couchdog looks up only the first few called what was typed, by their `imdb` or
  `tvdb`, and leaves out the rest and any it can't place. A title is still valid without `tmdb`.

**When a title came out** (revision 10), in what `lookup` answers to `q` and to `tvdb` alike, as a date (§1): `released`
for a film, the first day it could be seen anywhere, in cinemas or at home; `firstAired` for a show, its first
episode's. A day still to come is sent too: by it, Couchdog says a title isn't out yet. Both are optional. Send `year`
whenever it's known, beside a date too; when only the year is known, send it alone, never a made-up day. A title with
neither is taken as not out yet, as an announced one is.

**A delete stops the downloads** (revision 9, asked of a connector written to it). `DELETE titles/{id}` also stops
whatever the source is still downloading for that title, and `DELETE titles/{id}/seasons/{n}` whatever it is still
downloading for that season, so nothing keeps downloading (using disk and the download service's connections) for
something deleted. Afterwards the title's downloads read `gone` (§6.3), and what the download client held for them
(the part already fetched) is removed with them. A download already `importing` may finish its import, but the connector then
removes what it brought in, so nothing stays on disk for the deleted title; an `imported` event for it may still
arrive, and a client reads it as it would for any title the source no longer keeps (its title is `not_found`). When one download also holds other seasons (a pack), a season delete stops that whole download: the
other seasons in it can be got again.

### 6.3 Downloads

A source reports a download up to **`on_disk`**. Whether it's ready to watch (the media server lists it) is
Couchdog's to say, so no source sends `ready`. States: `searching`, `queued`, `downloading`, `importing`, `on_disk`,
`gone` (no longer kept), `stopped` (kept, no longer wanted). A stuck download keeps its state and says why in
`problem`.

**Queue items** (revision 7). A status's `items` are what the source has in its queue for that download, each
`{id, name?, episodes?, paused?, problem?}`.
- **An item is one download in the source's queue**, however many records its own app keeps for it (Sonarr keeps a
  season pack as one record per episode, all of one download). `id` is the item's own id (§4). It's the `item` of
  `POST queue/{item}/fix`, of `POST downloads/control` and of a `stuck` event (§7), and it doesn't change while the
  item is queued: the same in `downloads/status`, `downloads/progress` and `stuck`. `fix` and `control` act on the
  whole item.
- `name` is the item's own name where it helps tell it apart (a release's name).
- `episodes` are the episodes it holds, as a `stuck` event names them: a show's download can be several items.
  Absent for a film, and for a show's item whose episodes the source can't say yet. There, unlike §1's absent list,
  absent means not known, and Couchdog takes the item as holding what the status's `ref` asked for.
- `paused` says the item isn't moving because it's paused: by `POST downloads/control`, in the source's own app, or
  with the whole downloader (`control` without `item`). A download's `state` stays what it was (`queued`,
  `downloading`) while its items are paused.
- `problem` says why that item is stuck, where it is. The status's own `problem` still says why the download is
  stuck; an item's `problem` says which item to fix.

Which statuses have items:
- A source written to revision 7 or later that lists `fixes_stuck` or `controls_downloads` lists every queue item it
  has for the download, whatever the status's `state`. The queue decides, not the state. A download usually has items
  while `queued`, `downloading` or `importing`, but may have none there, while its downloader has taken it and the
  queue hasn't listed it yet, or while a failed copy waits to be searched again (`retrying`). A stuck download keeps
  its state (above) and still lists its items. Another source may leave `items` out.
- A status names each item once. One item is in two statuses when it holds what both refs asked for (a season pack,
  asked for by a ref for the show and one for its season): fixing or pausing it acts on it once.
- `downloads/progress` may leave `items` out, so it stays cheap. Where a status in its answer has them, they're the
  items the source has for it now, as `downloads/status` would give them, whatever `items` the request carried: an
  item that has joined since is in it, and one that has left isn't. A reader takes a download's queue items from
  `downloads/status`, never from an answer to `downloads/progress`. Couchdog may send its statuses without their items,
  and sends `items` to no connector written before revision 7 (§3).
- An item gone from the queue since (finished, removed) is `not_found` to `fix` and `control` (§6.4): Couchdog asks
  for the status again.

### 6.4 Actions and idempotency

Every `POST` and `DELETE` above is an **action**, except `POST downloads/status`, `downloads/progress` and
`downloads/describe`, which are reads sent as `POST` for their bodies: they change nothing, need no key, may be retried
and get a read's timeout. An action carries an `Idempotency-Key` header (at most 64 characters), new for each call
Couchdog makes for something a person did: one key per call, never the same key on two calls, even when one thing a
person did takes several. A source checks an action in this order: the token (`unauthorized`, or `forbidden` for a
`SourceId` the token wasn't paired for, §5); then the key, whose absence or excess length (more than 64 characters) is
`bad_request`; then whether it has the call at all (`unsupported`, §6.2, §6.7); then the key's earlier use (below);
then the rest. So a stream source's `get` without a key is `bad_request`, and with a key `unsupported`; and nothing
answered before the key's earlier use is looked up (`unauthorized`, `forbidden`, `bad_request`, `unsupported`) is
kept under the key.
- A key is the source's, within its pairing, and kept at least 24 hours. The two passing answers, `not_ready` and
  `too_many`, are never kept under their key: the answer isn't kept, so a client that sends the key again later gets
  the call run.
- The same key again, on the same call (method and path) with the same body (compared as JSON values, so its fields'
  order and spacing don't count), gets the first answer again and does nothing more. On another call, or with another
  body: `idempotency_conflict`. While the first is still running: `in_progress`, and Couchdog asks again later with
  the same key.
- **`not_found`**, and nothing done:
  - an action on something the source must already have (a title by its own id, a season, an episode, a file, a queue
    item) when it doesn't;
  - `get` and `follow` only when no catalogue it looks in knows any of the `ids` (getting a title it doesn't have yet
    is what they're for);
  - `stop` when it doesn't keep the title.
- **Couchdog never retries an action by itself.** One that times out, or ends without an answer, is reported to the
  person as not known to have happened. Reads may be retried.

### 6.5 Timeouts

Couchdog waits 5 s for `health`, 10 s for `lookup` with `q` (someone is waiting), 30 s for other reads and 2 minutes
for actions. The 10 s is a Couchdog's from revision 10, and it waits no longer for a connector written to an earlier
revision: that one still keeps to its own, but what it finds later isn't shown. An action that runs on (a search)
answers once it has started. `POST /couchdog/v1/update` (§9) is answered within 30 s: it never waits for a download.

### 6.6 Errors

Any call can answer an error status with `Error` (`{error, said?}`; `said` in words for the person where it helps).
A reader that doesn't know an `error` goes by the status. A query a source can't read (an `ids` that isn't a JSON
object, a time that isn't one) is `bad_request`.

| Status | `error` |
|---|---|
| 400 | `bad_request`, `unknown_source` |
| 401 | `unauthorized` (no token, or one not known), `wrong_code` |
| 403 | `forbidden` (a token for another `SourceId`) |
| 404 | `not_found` (no such title, episode, file or item) |
| 409 | `cannot` (can't do it now), `idempotency_conflict`, `in_progress`, `cannot_adopt`, `path_mismatch`, `unknown_stream`, `play_limit` (§6.7) |
| 410 | `gone` (events past what's kept), `code_expired` |
| 429 | `too_many`, with `Retry-After` |
| 451 | `not_in_region` (§6.7) |
| 501 | `unsupported` (the source doesn't have that piece) |
| 503 | `not_ready` (starting, or its own apps aren't answering) |

### 6.7 Streams (revision 2)

A source with `gives: stream` hands Couchdog something to play in its own player, rather than bringing a file into
the library. Its `speed` is `right_away`: a title is ready as soon as it's listed. Its pieces are `reads_ahead` and,
if it can look titles up, `finds_titles`; it never lists one of the library's (`downloads`, `replaces_copies`,
`searches_again`, `deletes`, `changes_quality`, `chooses_episodes`, `fixes_stuck`, `renames`, `controls_downloads`,
`follows_tvdb`).

- **What can be played** is on the film or episode: `playable`, `{version, lengthMs?, credit?, licence?}`, present
  while it can be played now and absent while it can't (not yet, or no longer). `wanted` is always `false`.
  - `credit` and `licence` (revision 3): as on the `Play` below, given here so a title's page shows them without asking
    for a Play, which would count as a play. A source that has them sends them in both places, the same.
  - A film with a `playable` has `hasFile: true`.
  - A show has `hasFile: true` when any of its episodes is playable, and its title's and each season's `files` count
    its playable episodes. `playable` on a show's title is ignored.
- **`version`** is the source's own string, and changes whenever what's behind it changes (a new copy, a new encode),
  never otherwise. Couchdog keeps what it works out about it (its tracks, intros and credits, black bars) by its title
  or episode and `version`, and works it out again for a new one. Within one `version`, positions are the same: a
  moment is at the same time in every play, so Couchdog can switch to a fresh URL at the current position mid-play.
- **`GET titles/{id}/play`** (a film) and **`GET episodes/{id}/play`** → `Play`. Couchdog asks at each play, and
  again for a play that outlasts `expiresIn`; it never keeps the URL longer. A read, with a read's timeout (§6.5),
  but a source should answer within a few seconds, as someone is waiting.
  - **Who reads it**: Couchdog's server, which relays or remuxes it for the household's devices. `headers` never
    leave the server, and devices are never given `url`.
  - `url` and `form`: `file` (one file, answering range requests), `hls` (a playlist) or `dash` (a manifest). No
    DRM: what Couchdog can't read isn't listed.
  - `headers`: sent with every request for a URL of the `Play` (its `url`, what its playlist or manifest names, its
    `subtitles` and `previews`) on `url`'s origin (scheme, host and port), and with nothing on any other origin. Their
    names are HTTP tokens, never `Host`, `Range`, `Content-Length` or a hop-by-hop header (`Connection`,
    `Keep-Alive`, `Proxy-Authenticate`, `Proxy-Authorization`, `Proxy-Connection`, `TE`, `Trailer`,
    `Transfer-Encoding`, `Upgrade`), whatever their case: Couchdog sets those itself.
  - `expiresIn`: for how many seconds from when Couchdog receives the answer `url` (and what it names) can be read,
    at least 600. Absent, Couchdog takes it as 6 hours.
  - `version`: as on the title or episode. One that differs means it changed between the two reads; Couchdog reads
    the title again.
  - Optional, each sparing Couchdog a read of the stream: `lengthMs`, `sizeBytes`, `tracks` (`kind`, `codec`,
    `language` as BCP 47, `width`, `height`, `hdr`, `channels`, `default`, `forced`), `chapters`, `markers` (where an
    intro starts and ends, where credits start), `subtitles` (files beside the stream: `url`, `language`, `format`
    `srt` or `vtt`, `forced`), `previews` (an HLS I-frame playlist for the seek bar).
  - `credit` and `licence`: the words a title's page must show (a Creative Commons licence's attribution) and the
    licence's address.
- **Addresses and trust**: `url`, `subtitles[].url` and `previews.url` are absolute, or relative (starting with `/`)
  to the address Couchdog called the connector at. That address's origin (scheme, host and port) is the connector's
  own address, reached as the connector is: over HTTPS by its pinned certificate, and over plain HTTP where §5 allows
  it. Any other origin is `https`, trusted as the web is, and Couchdog refuses it when it's a loopback, link-local or
  private address. Couchdog follows a redirect only to `https`, or within the connector's own origin, and never
  carries `headers` to another origin.
- **Refusals**: a film or episode without a `playable` is `not_found`; the account's streams all in use is
  `play_limit` (409, and it may carry `Retry-After`); not available where Couchdog is, `not_in_region` (451); the
  provider behind the source not answering now, `not_ready` (503). `said` names it for the person.
- **`reads_ahead`** (a piece): Couchdog may read a stream outside a play, to work out ahead what a first play needs
  (its tracks, intros and credits, black bars, seek-bar pictures), at most two streams of a source at a time. Reading
  ahead counts against the source's streams: plays go first, and Couchdog stops reading ahead from a source that
  refuses a play with `play_limit`. Without the piece, Couchdog reads a stream only while someone plays it, and only
  what the play needs.
- **`playable_changed`** (an event, §7): what can be played of a title changed (a film's or episodes' `playable`
  came, went, or got a new version), or, from revision 3, a `playable`'s `credit` or `licence` changed with its
  `version` the same: a source sends it then too. Couchdog reads the title, and the episodes named, again; for a show with no
  `episodes` named, all its episodes. A title the source no longer lists at all is `not_found` there. A new title is
  announced the same way (its `playable` came), since `imported` and `imports` don't apply to a stream source.
- **One playable** per film or episode is all revision 2 offers: its qualities and languages go inside one HLS or DASH
  presentation. Alternatives may come in a later revision.

## 7. Events from a source to Couchdog

Each source of a pairing has its own **stream** (its id from pairing). How events are delivered is the connector's
handshake's `events` (§2): **sent**, the connector sending them to Couchdog (absent, and before revision 6, always),
or **read** (revision 6), Couchdog reading them from the connector (below). Either way they're the same events,
numbered and kept the same. **How a pairing's events are delivered is the pairing's**, from the handshake it was
made after, on both sides: a connector never sends events on a pairing made to be read, whose address was never
checked (§5), and Couchdog answers events sent on one `unknown_stream`. A connector that changes its `events` keeps
each pairing as it was made; a Couchdog that finds a paired connector's `events` changed stops using its sources, and
says they need pairing again.

**Sent.** Events go to `POST /couchdog/v1/sources/{sourceId}/events` on Couchdog, with the pairing's events token:
`EventBatch`, `{stream, events}`, at most 100 events in the order they happened. Answer: `EventAnswer`, `{taken}`.

- **Sequence numbers** start at 1 in each stream and rise by one per event, never reused.
- **`taken` is the last number Couchdog has taken in that stream, with none missing before it** other than events the
  source no longer kept (below). Couchdog takes events in order from `taken + 1`; at a gap inside a batch it stops and
  answers, and a batch starting past `taken + 1` is caught up (below). It keeps `taken` across restarts.
- **The source resends everything after `taken`, in order, until it's taken.** An event at or below `taken` is
  skipped, so a repeat does nothing and nothing arrives out of order. A delivery that fails (no answer, its token
  refused, Couchdog not ready, any error but `unknown_stream`) is tried again within a minute, and for as long as it
  fails; so is what a batch taken only in part left untaken.
- **Events it no longer keeps** (Couchdog was away more than 7 days, or came back from a backup with a lower
  `taken`): the source sends from the later of `taken + 1` and the earliest event it still keeps. Couchdog, given a
  batch that starts past `taken + 1`, catches up:
  - It reads `GET events?stream=&after=<taken>` and takes what it gets, in order.
  - Answered `gone`, it reads `GET imports?since=&until=` instead: since the `at` of the last event it took (with
    none taken, the source's `pairedAt`, or for a source that sent none, Couchdog's own time at pairing less an hour, a
    margin for clocks), until the `at` of the batch's first event. All of them are the source's own times. Couchdog
    never tells the same import's news twice: it keeps what it has told. A stream source has no imports (§6.7):
    Couchdog reads its titles, and a show's episodes, again instead, which is also how a lost `playable_changed` is
    made good.
  - Then, if it's still short of the batch (`gone`, or events that stopped short without it), it takes the stream from
    the batch's first number (`taken` becomes that number less one). For a source that brings files into the library,
    it says in the source's health that events were lost; a stream source's were made good by reading its titles
    again.

  Only imports are caught up across such a gap: anything else in it (files gone, renamed or replaced, a download
  stuck) is lost, as with a new stream. So a gap never stops a stream for good.
- **An event Couchdog can't read** (malformed, or of a type it knows but missing a field) is taken and skipped,
  logged, and never blocks the stream. A type it doesn't know is taken and ignored.
- **A stream Couchdog doesn't know** (unpaired, replaced) is answered `unknown_stream`: the source stops sending on it.
  Couchdog keeps the SHA-256 of every events token it has revoked (unpairing, or a pairing replaced) and answers
  events sent with one `unknown_stream` too, so a connector that missed the unpairing stops. Events with a token it
  never issued are `unauthorized`; with the right token for a `SourceId` it wasn't paired for, `forbidden`.
- **A test event**: `POST events/test` (Couchdog's token; an action, §6.4, so with an `Idempotency-Key`; no body)
  makes the source write a `test` event (`{seq, at, type: "test"}`) to its stream and send it like any other,
  answering `Said` once it's written, not once it's taken. Couchdog asks for one to see events arrive (when pairing,
  and the conformance kit in its runs) and otherwise takes it and does nothing with it. A source may answer
  `too_many` past 30 an hour.
- **A source keeps each stream's events for 7 days**, readable with `GET events?stream=&after=` in pages (`EventPage`,
  at most 100, with `next`). Couchdog reads it as it starts and whenever it finds itself behind (health's
  `eventsSent`, §8). Asked for numbers older than it keeps: `gone`, which from revision 6 names in `from` the first
  number it still keeps (`{"error": "gone", "from": 212}`), or, keeping none, the number its next event will have.
- **A new stream** (a new pairing, an adopted id, a connector that lost its data) starts at 1. Couchdog catches up
  what fell between with `GET imports?since=` from its last event in the old stream, or from when the pairing
  started, and does the same after a `gone`; for a stream source, it reads its titles, and a show's episodes, again.

**Read** (revision 6). The connector sends nothing; it never calls Couchdog, and the pairing's events token, sent in
the request all the same, goes unused.

- **Couchdog reads each stream** with `GET events?stream=&after=<taken>` as it starts, and then at least every 2
  minutes while it runs, a page after another until there's no `next`. It takes what it reads as it would a batch: in
  order from `taken + 1`, skipping at or below `taken`, an event it can't read taken and skipped.
- **`after` is what Couchdog has taken.** The connector may mark everything up to it as taken. It keeps its events 7
  days all the same: a Couchdog back from a backup reads from a lower `after`.
- **Events it no longer keeps** (Couchdog was away more than 7 days, or came back from a backup): answered `gone`,
  Couchdog reads from `from` (`after=<from - 1>`), catches up as for a batch past `taken + 1` (above) until the `at`
  of the first event that read gives (with none, until now), and takes the stream from there (`taken` becomes
  `from - 1`). A `gone` without a `from` past `taken + 1` (a connector before revision 6, or a mistake) is made good the
  same way from health's `eventsSent` (§8): caught up until now, the stream taken from there.
- **A test event** (`POST events/test`) is written as for any connector, and Couchdog finds it in its next read.
- **When Couchdog can't read a source's events** (no answer, its token refused, an error) for 15 minutes, it says so
  in the source's health.

Events (`events.json#/$defs/Event`), each `{seq, at, type, ...}`:

| `type` | Fields | Meaning |
|---|---|---|
| `imported` | `title`, `episodes` (a show's; none for a film) | the first copy of something arrived (not an upgrade) |
| `stuck` | `title`, `episodes?`, `item?`, `problem?`, `name?` | a download it can't finish on its own |
| `changed` | `title?` | anything else that changes a download: a copy found, a failure, something deleted |
| `files_gone` | `paths` | files (or a title's whole folder) left the library |
| `files_renamed` | `renames: [{from, to}]` | the same files at new paths |
| `files_replaced` | `replacements: [{from, to}]` | an upgrade replaced files; sent after their `files_gone` |
| `test` | | asked for with `POST events/test`: nothing happened |
| `playable_changed` | `title`, `episodes?` (ids) | revision 2: what can be played of the title changed, a new title included; from revision 3, also a playable's `credit` or `licence` (§6.7) |

Paths are in the pairing's path space (§5). An `imported` event's `at` is the import's own time, to the millisecond
the same as its entries in `GET imports` (§6.1), and never changes, so Couchdog never tells the same import twice. A
show source's `imported` event always lists its `episodes`, one for each episode imported.

## 8. Health

`GET health` → `Health`: `state` is `fine`, `problems` (with `said`: its own words for each, "the provider refused
the password"), `cannot_tell`, or from revision 2 `needs_setup`: it works, but can't do its job until the household
gives it something (an account, a key), with `said` saying what in plain words. A reader that doesn't know
`needs_setup` takes it as `problems`. A source that `cannot_tell` may still serve titles and plays (§6.7) from what it last
read. `reachesCouchdog` is false when its events can't be delivered (Couchdog not answering,
or refusing its token). A connector whose events are read (§7) sends `true`, as no delivery of its can fail, and
Couchdog doesn't go by it for such a pairing. `eventsSent` is the last number it has written in each of its streams, by stream id, so
Couchdog can tell when events are waiting. Couchdog adds "not answering" itself when a source doesn't answer within
5 s.

**Problems, each with what to do about it** (revision 11). `problems` says what `said` does, in a form Couchdog can act
on:

```json
{ "state": "problems",
  "said": [ "The provider refused the password.", "The index didn't answer. Trying again in 3 minutes." ],
  "problems": [
    { "id": "provider-password", "said": "The provider refused the password.",
      "action": { "label": "Check the account", "page": "/setup#provider" } },
    { "id": "index-away", "said": "The index didn't answer. Trying again in 3 minutes.", "retrying": true } ] }
```

- **`said` stays as it is**, for a Couchdog before revision 11: a source that sends `problems` sends all it has, and
  each one's `said` is a line of `said` too, the same in both. A Couchdog from revision 11 goes by `problems` where
  there are any, and by `said` where there are none. `fine` has no problems.
- **`id`** names the problem, in lowercase letters, digits and dashes, and is the connector's own. It's the same for as
  long as the problem lasts and each time it comes back, across restarts, whatever its words say by then: no count, time
  or name of a title in it. Couchdog tells a problem apart by its connector and `id`, so **one that two sources share
  (the disk both use) has one `id` in both**, with the same words, `retrying` and `action`, and is shown once. An `id`
  is in one answer once.
- **`said`** is for whoever runs Couchdog: what's wrong, in plain words, with no web address (`action` is where to go)
  and nothing meant for a log. It's at most 500 characters.
- **Plain text**: `said` and `label` here, and the words and paths in `folders`, are shown as they are, never as markup
  or a link, and have no control characters and none that change the direction of text.
- **`retrying`**: the connector is putting it right by itself and nobody need do anything. Couchdog says so quietly,
  and notifies nobody. Once it has gone on long enough that someone should look, the connector leaves `retrying` out,
  the `id` the same.
- **`action`**: where it's put right, as a button. `label` is what the button says, a few words (at most 40 characters:
  "Add accounts", "Sign in again"). `page` is a path on the connector's own pages, under the rule `pairing`'s `page`
  has (§5), and it's put together the same way, with `pairing`'s `port` and `tls`: never a whole address, so Couchdog's
  link always goes to the connector's own host. What's there is the connector's: its page can link on, but **never
  redirects to another site**, except to its sign-in. Couchdog gives no link where the address put together is its own.
  **Opening it changes nothing by itself**, it answers as a page does, and behind a sign-in it asks for that by a
  redirect or `401` and then goes on to the page asked for. Without an `action`, Couchdog can offer the connector's page
  instead.
- **What Couchdog does** (so a connector knows what to expect): it lists them for whoever manages Couchdog, and notifies
  them once of one that lasts 15 minutes, unless it's `retrying`, or the source `needs_setup` and has never worked.
  Setting up is quiet only until then: a source has worked once its `state` has been `fine` or `problems` since it was
  paired. After that, what it needs again (an account that lapsed) is a problem as any other, and so is what's beside
  it. One that's never set up stays on the list, and nobody is notified.
- **Limits**: at most 50 `problems`, an `id` at most 64 characters, a `page` 2000. Couchdog may cut what's over, and
  leaves out alone a problem it can't read: the rest, and the rest of the health, are used.
- **`needs_setup` is said whatever else is wrong**, from revision 11: a source that can't do its job until it's given
  something says `needs_setup`, its other problems beside that one in `problems`, never `problems` in its place.

**Folders** (revision 11). `folders` has the shape a `path_mismatch`'s has (§5). Its `titles` are all the source uses
now: each it puts titles in or keeps them in, among them every root it answered with and still uses, each named as
itself and never by a folder that holds it, and one it's been set to use next. Each has the source's own `kind`. A
source that sends `folders` sends it in every answer, whatever its `state`: while its own app doesn't answer, those it
last knew, and with no folder left, `"titles": []`. A stream source (§6.7) has no `folders`.

**How far a first read has got** (revision 11). `reading`, `{done, total?}`, is there while a source is reading what it
has for the first time, or again after losing it, and gone once it has read it all: a later read, with what the
last one found still there, doesn't say it. `done` is how many it has looked at, whether or not each turned out to be
one it offers, and `total` how many there are to look at, once it knows. `state` is what it would be without it.
For the first time, `GET titles` meanwhile gives what it has found so far and more come as anything new does (§7), so a
household can pair, and watch what's there, before it's done; after losing what it had, it's `not_ready` (§6.1).
Couchdog takes nothing as missing from a source that's `reading`, and reads the list again once it isn't.

## 9. Updating a connector (revision 4)

A connector says in its handshake what it does about its own updates, in `update`:

- **absent**: it says nothing about them. Couchdog never asks; the connector is updated however its maker ships it.
- **`reports`**: it answers `GET /couchdog/v1/update`, so Couchdog can show its version and say when it's behind, but it
  can't be asked to update (installed in a way it can't change itself, say).
- **`updates_itself`**: it answers `GET` and `POST /couchdog/v1/update`, and Couchdog decides when it updates.

Both calls are the connector's as a whole, not a source's, and take any of its pairings' tokens (`unauthorized`
without one).

**`GET /couchdog/v1/update`** → `Update`:

```json
{ "version": "1.4.0", "code": 14, "latest": "1.5.0", "latestCode": 15, "behind": true,
  "download": { "state": "downloading", "done": 12000000, "total": 34000000 } }
```

- `version`: the version running, as people read it. `code`, when it has one: a number from 1 that only grows from
  one release to the next (a build that isn't a release's leaves it out). `latest` and `latestCode`: the newest release it has heard of, once it has. `behind`: that
  release is newer than this one.
- `download`, while it's getting or holds an update it hasn't switched to: `state` is `waiting` (to start, or to try
  again after a failure of the network, at `retryAt` when it knows), `downloading` (with `done` and `total`, in
  bytes, when it knows them) or `ready` (got and checked, waiting to be switched to). Absent otherwise. An unknown
  `state` reads as `waiting` (§1). `done` can go back (a download that has to start again).
- `problem`: why its last update didn't happen, in words for whoever set Couchdog up ("Relayarr 1.5.0 didn't start
  well, so it went back to 1.4.0"; "1.5.0's download isn't what its release says"), until it's up to date or a newer
  release is out. Couchdog shows it as it says it.
- `blocked`: the newest release needs something Couchdog can't ask for (a newer image, a newer system), and what to do
  instead, in words. A blocked connector isn't asked to update.

**`POST /couchdog/v1/update`** (body `{}`) asks it to update. It answers within the read timeout (§6.5), never
waiting for a download, with `Update`:

- **`202`: it's switching now.** An update it got and checked is ready, and still its newest release, and it restarts
  into it at once. It's expected back within 10 minutes, newer, or on the version before if the new one didn't start
  well (then with a `problem`).
- **`409`: it isn't switching.** With `download` (and `behind`): it's getting the update, and this call started it,
  or started it again, if it had stopped; ask again later. Also with `download` when it can't read its releases just
  now (`waiting`, with `retryAt`): it can't tell whether what it holds is still the newest. Without: nothing to do
  (up to date, `blocked`, or a `problem` that stands until a newer release).
- Any other answer, a `2xx` other than `202` included, isn't switching.

The rules a connector keeps:

- **Paired, it restarts for an update only after answering `202`**, and only into the update it said was ready.
  Nothing else it reports means it's restarting. (Unpaired, when it updates is its own business.)
- **Getting an update restarts nothing**, so it can take as long as it takes. It starts when Couchdog first asks, or
  earlier where its own settings say so. A failure of the network is tried again, waiting at most an hour between
  tries. A download that's complete but isn't what its release says (size, digest, signature) isn't fetched again
  until the release changes: it's a `problem`.
- **Before answering `202`** it checks that what it holds is still its newest release, and that it can run here; if
  not, it drops it and answers `409`, getting the newer one.
- **A new version that doesn't start well is gone back from**, by the connector itself, and that release isn't tried
  again: its `problem` stands until a newer release is out. How it goes back is the connector's own;
  one way is [relaunch](https://github.com/couchdog-tv/relaunch), a launcher any connector can take, and
  `launcher/README.md` in this repository says how a connector keeps this section with it.

What Couchdog does (so a connector knows what to expect): it asks at night, when nothing is playing, or when its owner
taps Update now (then as soon as the update is ready and nothing is playing); it restarts one program at a time,
waiting for a connector that answered `202`, or that it asked and didn't hear from, until it's back or 30 minutes,
and reads its handshake again once it is; a `409` with `download` doesn't count as a try, and while it still wants
the update it asks again every few minutes; and it tells its owner when a `download` hasn't got further in an hour,
or a `problem` stands.

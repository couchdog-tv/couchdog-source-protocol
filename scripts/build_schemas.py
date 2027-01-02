"""Writes schemas/*.json. The schemas are generated so their many small types stay consistent; edit this file, run
it (python3 scripts/build_schemas.py), and commit both."""
import json
import pathlib

BASE = "https://github.com/couchdog-tv/couchdog-source-protocol/schemas/v1"
OUT = pathlib.Path(__file__).resolve().parent.parent / "schemas"
SCHEMA = "https://json-schema.org/draft/2020-12/schema"


def obj(props, required=()):
    return {"type": "object", "properties": props, "required": list(required)}


def arr(item, **more):
    return {"type": "array", "items": item, **more}


def t(name):
    return {"$ref": f"types.json#/$defs/{name}"}


def local(name):
    return {"$ref": f"#/$defs/{name}"}


S = {"type": "string"}
S1 = {"type": "string", "minLength": 1}
B = {"type": "boolean"}
I = {"type": "integer"}
# A source's own id: what Couchdog and the *arr apps read as a 32-bit integer (SPEC §4).
ID = {"type": "integer", "minimum": 1, "maximum": 2147483647}
SEQ = {"type": "integer", "minimum": 1}
N0 = {"type": "integer", "minimum": 0}
TIME = {"type": "string", "format": "date-time", "pattern": "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]+)?Z$"}
DATE = {"type": "string", "format": "date"}
URL = {"type": "string", "format": "uri", "pattern": "^https?://"}
# A Play's addresses: absolute, or relative to the connector's own address (SPEC §6.7).
PLAY_URL = {"type": "string", "format": "uri-reference", "pattern": "^(https?://|/)"}
TOKEN = {"type": "string", "minLength": 32}
KEY = {"type": "string", "pattern": "^[a-z0-9-]+$"}
# A page of the connector's own (SPEC §5): a path on the host Couchdog reached it at, never a whole URL. Printable ASCII
# with no space or backslash, and no "/" after the first: URL parsers read "//", "/\" and a tab dropped between them as
# naming a host.
PAGE = {"type": "string", "pattern": r"^/([!-.0-\[\]-~][!-\[\]-~]*)?$"}


def plain(longest):
    """Text shown as it is (revision 11, SPEC §5, §8): no control characters, and none that turn its direction round."""
    unseen = "[\x00-\x1f\x7f-\x9f\u061c\u200e\u200f\u2028-\u202e\u2066-\u2069]"
    return {"type": "string", "minLength": 1, "maxLength": longest, "not": {"pattern": unseen}}


# A page an action or a folder's change opens (revision 11, SPEC §8).
ACTION_PAGE = {**PAGE, "maxLength": 2000}


# Seasons asked for: their numbers, or (revision 2) "all", every regular season the catalogue lists now.
SEASONS = {"oneOf": [{"type": "array", "items": {"type": "integer", "minimum": 0}, "uniqueItems": True}, {"const": "all"}]}


def enum(*values):
    return {"type": "string", "enum": list(values)}


def any_case(word):
    """A regex for [word] in any case (JSON Schema's regexes have no case-insensitive flag)."""
    return "".join(f"[{c.upper()}{c.lower()}]" if c.isalpha() else c for c in word)


# Headers a Play never names, whatever their case: Couchdog sets them itself (SPEC §6.7).
FORBIDDEN_HEADERS = ["Host", "Range", "Content-Length", "Connection", "Keep-Alive", "Proxy-Authenticate",
                     "Proxy-Authorization", "Proxy-Connection", "TE", "Trailer", "Transfer-Encoding", "Upgrade"]
HEADERS = {
    "type": "object",
    "propertyNames": {"pattern": "^[!#$%&'*+.^_`|~0-9A-Za-z-]+$",
                      "not": {"pattern": "^(" + "|".join(any_case(h) for h in FORBIDDEN_HEADERS) + ")$"}},
    "additionalProperties": S,
}


types = {
    "Ids": {
        "type": "object",
        "description": "A catalogue's name to the title's id there; at least one. TMDB's is never required.",
        "minProperties": 1,
        "propertyNames": {"pattern": "^[a-z0-9]+$"},
        "properties": {
            "tmdb": {"type": "string", "pattern": "^[1-9][0-9]*$"},
            "tvdb": {"type": "string", "pattern": "^[1-9][0-9]*$"},
            "imdb": {"type": "string", "pattern": "^tt[0-9]+$"},
        },
        "additionalProperties": S1,
    },
    "Kind": enum("show", "movie"),
    "Speed": enum("right_away", "later"),
    "Gives": enum("library_file", "place_to_watch", "stream"),
    "Piece": enum("downloads", "replaces_copies", "searches_again", "deletes", "changes_quality", "chooses_episodes",
                  "finds_titles", "fixes_stuck", "renames", "controls_downloads", "follows_tvdb", "reads_ahead",
                  "follows_future"),
    "SetupField": obj({"key": S1, "label": S1, "secret": B, "optional": B}, ["key", "label"]),
    "Description": obj({"name": S1, "year": I, "overview": S, "rating": S, "network": S, "runtimeMinutes": N0,
                        "released": DATE, "firstAired": DATE, "genres": arr(S1), "poster": URL, "backdrop": URL},
                       ["name"]),
    "EpisodeDescription": obj({"name": S, "overview": S, "still": URL, "airDate": DATE, "runtimeMinutes": N0}),
    # What a stream source's film or episode carries while it can be played (SPEC §6.7).
    "Playable": obj({"version": S1, "lengthMs": N0, "credit": S1, "licence": URL}, ["version"]),
    "Season": obj({"number": N0, "wanted": B, "files": N0, "aired": N0, "total": N0, "airsNext": B},
                  ["number", "wanted", "files", "aired", "total"]),
    "Title": obj({"id": ID, "kind": t("Kind"), "ids": t("Ids"), "path": S1, "file": S1, "fileAddedAt": TIME,
                  "wanted": B, "hasFile": B, "files": N0, "aired": N0, "ended": B, "seasons": arr(t("Season")),
                  "addedAt": TIME, "description": t("Description"),
                  "quality": obj({"id": I, "name": S1}, ["id", "name"]), "playable": t("Playable"),
                  "future": B},
                 ["id", "kind", "ids", "wanted", "hasFile", "description"]),
    "Episode": obj({"id": ID, "title": ID, "season": N0, "number": N0, "wanted": B, "file": S1, "fileId": ID,
                    "fileAddedAt": TIME, "ids": t("Ids"), "description": t("EpisodeDescription"),
                    "playable": t("Playable")},
                   ["id", "title", "season", "number", "wanted", "description"]),
    "EpisodeNumber": obj({"season": N0, "number": N0, "id": ID, "name": S}, ["season", "number"]),
    "Import": obj({"title": ID, "name": S, "year": I, "ids": t("Ids"), "season": N0, "number": N0, "at": TIME},
                  ["title", "at"]),
    "Upcoming": obj({"title": ID, "season": N0, "number": N0, "name": S, "at": TIME}, ["title", "at"]),
    "File": obj({"id": ID, "path": S1, "sizeBytes": N0, "season": N0, "numbers": arr(N0)}, ["id", "path", "sizeBytes"]),
    # When it came out is revision 10's (SPEC §6.2): a film's released, a show's firstAired.
    "Found": obj({"ids": t("Ids"), "kind": t("Kind"), "name": S1, "year": I, "released": DATE, "firstAired": DATE,
                  "overview": S, "poster": URL, "title": ID}, ["ids", "kind", "name"]),
    "DownloadState": enum("searching", "queued", "downloading", "importing", "on_disk", "gone", "stopped"),
    "DownloadRef": obj({"title": ID, "seasons": arr(N0), "episodes": arr(ID), "name": S, "poster": URL}, ["title"]),
    "DownloadStatus": obj({"ref": t("DownloadRef"), "name": S1, "state": t("DownloadState"), "poster": URL,
                           "sizeBytes": N0, "leftBytes": N0, "secondsLeft": N0,
                           "progress": {"type": "number", "minimum": 0, "maximum": 1}, "retrying": B,
                           "episodesOnDisk": N0, "episodesTotal": N0, "problem": S1, "lastSearchedAt": TIME,
                           "ids": t("Ids"),
                           # Its queue items (revision 7, SPEC §6.3).
                           "items": arr(t("QueueItem"))}, ["ref", "name", "state"]),
    "QueueItem": obj({"id": ID, "name": S1, "episodes": arr(t("EpisodeNumber")), "paused": B, "problem": S1}, ["id"]),
    "Said": obj({"said": S1, "details": {}}, ["said"]),
    "Error": obj({"error": enum("bad_request", "unknown_source", "unauthorized", "wrong_code", "forbidden",
                                "not_found", "cannot", "idempotency_conflict", "in_progress", "cannot_adopt",
                                "path_mismatch", "unknown_stream", "gone", "code_expired", "too_many",
                                "unsupported", "not_ready", "play_limit", "not_in_region"),
                  "said": S1,
                  # With gone, from GET events (revision 6, SPEC §7): the first event the stream still keeps.
                  "from": SEQ,
                  # With path_mismatch (revision 11, SPEC §5): every folder Couchdog doesn't have.
                  "folders": {**t("Folders"), "properties": {"titles": {"minItems": 1}}}}, ["error"]),
    # The connector's folders (revision 11, SPEC §5, §8): those its titles are in, those holding what isn't a title, and
    # how someone changes them in the connector. An unmapped one is the connector's own view, not in Couchdog's space.
    "Folder": obj({"kind": t("Kind"), "path": plain(4096), "unmapped": B}, ["kind", "path"]),
    "Folders": obj({"titles": arr(t("Folder"), maxItems=200), "skip": arr(plain(4096), maxItems=200),
                    "change": {**obj({"page": ACTION_PAGE, "said": plain(500)}), "anyOf": [{"required": ["page"]}, {"required": ["said"]}]}},
                   ["titles"]),
    # Something wrong, and where it's put right (revision 11, SPEC §8).
    "Problem": obj({"id": {**KEY, "maxLength": 64}, "said": plain(500), "retrying": B,
                    "action": obj({"label": plain(40), "page": ACTION_PAGE}, ["label", "page"])},
                   ["id", "said"]),
}

handshake = obj({
    "protocol": arr({"type": "integer", "minimum": 1}, minItems=1, uniqueItems=True),
    "revision": {"type": "integer", "minimum": 1},
    "instance": S1,
    "name": S1,
    "sources": arr(obj({"key": KEY, "kind": t("Kind"), "name": S1, "speed": t("Speed"), "gives": t("Gives"),
                        "pieces": arr(t("Piece"), uniqueItems=True), "setup": arr(t("SetupField"))},
                       ["key", "kind", "name", "speed", "gives"]), minItems=1),
    # What it does about its own updates (revision 4, SPEC §9); absent, nothing.
    "update": enum("reports", "updates_itself"),
    # Where its pairing code is shown (revision 5, SPEC §5). At another port or scheme than the address Couchdog called
    # when given.
    "pairing": obj({"page": PAGE,
                    "port": {"type": "integer", "minimum": 1, "maximum": 65535},
                    "tls": B, "said": S1,
                    # An open connector gives a Couchdog that asks a code of its own (revision 8, SPEC §5).
                    "on_request": B}, ["page", "said"]),
    # How its events are delivered (revision 6, SPEC §7): sent to Couchdog, or read by it. Absent, sent.
    "events": enum("send", "read"),
}, ["protocol", "revision", "instance", "name", "sources"]) | {
    # Required from revision 5 on (SPEC §2).
    "if": {"properties": {"revision": {"minimum": 5}}, "required": ["revision"]},
    "then": {"required": ["pairing"]},
}

pairing = {
    "Request": obj({
        "code": {"type": "string", "pattern": "^[0-9]{6}$"},
        "couchdog": obj({"instance": S1, "address": URL,
                         "certificate": {"type": "string", "pattern": "^[0-9a-f]{64}$",
                                         "description": "SHA-256 of Couchdog's certificate, when its address is HTTPS"}},
                        ["instance", "address"]),
        "eventsToken": TOKEN,
        # Couchdog's own revision, from 6 (SPEC §3): an open connector takes no pairing without it.
        "revision": {"type": "integer", "minimum": 6},
        "sources": arr(obj({"key": KEY, "sourceId": KEY, "adopt": B}, ["key", "sourceId"]), minItems=1),
        "space": local("Space"),
    }, ["code", "couchdog", "eventsToken", "sources", "space"]) | {
        # An HTTPS Couchdog sends its certificate's fingerprint, which the connector pins (SPEC §5).
        "if": {"properties": {"couchdog": {"properties": {"address": {"pattern": "^https://"}}}}},
        "then": {"properties": {"couchdog": {"required": ["certificate"]}}},
    },
    # Couchdog's path space and its root folders there (SPEC §5).
    "Space": obj({"kind": enum("library", "media_server"), "roots": arr(S1, minItems=1)}, ["kind", "roots"]),
    # POST /couchdog/pair/code (revision 8, SPEC §5): a code asked for by a Couchdog, from an open connector.
    "CodeRequest": obj({"revision": {"type": "integer", "minimum": 8}}, ["revision"]),
    "CodeAnswer": obj({"code": {"type": "string", "pattern": "^[0-9]{6}$"}, "until": TIME}, ["code", "until"]),
    "Answer": obj({"token": TOKEN,
                   # A stream source has no folders, so its roots are empty; any other source answers at least one (SPEC §5).
                   "sources": arr(obj({"key": KEY, "stream": S1, "roots": arr(S1)},
                                      ["key", "stream", "roots"]), minItems=1),
                   "pairedAt": TIME},
                  ["token", "sources"]),
}

calls = {
    "TitlePage": obj({"titles": arr(t("Title")), "next": ID}, ["titles"]),
    "Titles": obj({"titles": arr(t("Title"))}, ["titles"]),
    "Episodes": obj({"episodes": arr(t("Episode"))}, ["episodes"]),
    "ShowOf": obj({"title": ID}, ["title"]),
    "GetRequest": {
        **obj({"ids": t("Ids"), "seasons": SEASONS, "future": B, "episode": N0,
               "shown": t("EpisodeDescription")}, ["ids"]),
        "if": {"required": ["episode"]},
        "then": {"required": ["seasons"], "properties": {"seasons": {"type": "array", "minItems": 1, "maxItems": 1}}},
    },
    "GetAnswer": obj({"title": ID, "episodes": arr(ID),
                      "claim": obj({"seasons": arr(N0), "alreadyHere": B, "alreadyWanted": B},
                                   ["seasons", "alreadyHere", "alreadyWanted"]),
                      "said": S1}, ["title", "episodes", "claim"]),
    "StopRequest": obj({"ids": t("Ids"), "season": N0}, ["ids"]),
    "Disk": obj({"freeBytes": N0, "totalBytes": N0}, ["freeBytes", "totalBytes"]),
    "Imports": obj({"imports": arr(t("Import"))}, ["imports"]),
    "Health": obj({"state": enum("fine", "problems", "cannot_tell", "needs_setup"), "said": arr(S1), "reachesCouchdog": B,
                   "eventsSent": {"type": "object", "additionalProperties": N0},
                   # Revision 11 (SPEC §8): its problems with what to do about each, its folders, and its first read.
                   "problems": arr(t("Problem"), maxItems=50), "folders": t("Folders"),
                   "reading": obj({"done": N0, "total": N0}, ["done"])}, ["state"]),
    # POST /couchdog/v1/folders (revision 11, SPEC §5): Couchdog's folders as they are now, and each source's among them.
    "FoldersRequest": obj({"space": {"$ref": "pairing.json#/$defs/Space"}}, ["space"]),
    "FoldersAnswer": obj({"sources": arr(obj({"key": KEY, "roots": arr(S1)}, ["key", "roots"]), minItems=1)}, ["sources"]),
    "UpcomingList": obj({"upcoming": arr(t("Upcoming"))}, ["upcoming"]),
    "Files": obj({"files": arr(t("File"))}, ["files"]),
    "EventPage": obj({"events": arr({"$ref": "events.json#/$defs/Event"}), "next": N0}, ["events"]),
    "Refs": obj({"refs": arr(t("DownloadRef"))}, ["refs"]),
    "Ref": obj({"ref": t("DownloadRef")}, ["ref"]),
    "Statuses": obj({"statuses": arr(t("DownloadStatus"))}, ["statuses"]),
    "Card": obj({"name": S1, "poster": URL}, ["name"]),
    "Replace": obj({"episodeFiles": arr(ID)}),
    "Search": obj({"season": N0, "episodes": arr(ID)}),
    "RecycleBin": obj({"keeps": B, "days": N0}, ["keeps"]),
    "DeleteFiles": obj({"episodeFiles": arr(ID, minItems=1), "searchForReplacements": B}, ["episodeFiles"]),
    "Qualities": obj({"qualities": arr(obj({"id": I, "name": S1}, ["id", "name"]))}, ["qualities"]),
    "SetQuality": obj({"quality": S1, "search": B}, ["quality"]),
    "ChooseEpisodes": obj({"episodes": arr(ID, minItems=1), "wanted": B, "search": B}, ["episodes", "wanted"]),
    "ChooseSeason": obj({"wanted": B, "search": B}, ["wanted"]),
    "FoundList": obj({"titles": arr(t("Found"))}, ["titles"]),
    "Fix": obj({"action": enum("import", "remove")}, ["action"]),
    "Rename": obj({"apply": B}),
    "Control": obj({"action": enum("pause", "resume"), "item": ID}, ["action"]),
    "Follow": obj({"ids": t("Ids"), "seasons": SEASONS, "future": B}, ["ids"]),
    # GET titles/{id}/play and GET episodes/{id}/play (SPEC §6.7).
    "Play": obj({
        "url": PLAY_URL,
        "form": enum("file", "hls", "dash"),
        "version": S1,
        "headers": HEADERS,
        "expiresIn": {"type": "integer", "minimum": 600},
        "lengthMs": N0,
        "sizeBytes": N0,
        "tracks": arr(obj({"kind": enum("video", "audio", "subtitle"), "codec": S1, "language": S1, "name": S1,
                           "default": B, "forced": B, "width": N0, "height": N0, "hdr": B, "channels": N0},
                          ["kind"])),
        "chapters": arr(obj({"startMs": N0, "name": S1}, ["startMs"])),
        "markers": obj({"introStartMs": N0, "introEndMs": N0, "creditsStartMs": N0}),
        "subtitles": arr(obj({"url": PLAY_URL, "language": S1, "format": enum("srt", "vtt"), "name": S1, "forced": B},
                             ["url", "language", "format"])),
        "previews": obj({"url": PLAY_URL, "form": enum("hls_iframes")}, ["url", "form"]),
        "credit": S1,
        "licence": URL,
    }, ["url", "form", "version"]),
    # GET and POST /couchdog/v1/update (revision 4, SPEC §9).
    "Update": obj({
        "version": S1,
        "code": {"type": "integer", "minimum": 1},
        "latest": S1,
        "latestCode": {"type": "integer", "minimum": 1},
        "behind": B,
        "download": obj({"state": enum("waiting", "downloading", "ready"), "done": N0, "total": N0, "retryAt": TIME},
                        ["state"]),
        "problem": S1,
        "blocked": S1,
    }, ["version"]),
}

KNOWN = ["imported", "stuck", "changed", "files_gone", "files_renamed", "files_replaced", "test", "playable_changed"]


def event(kind, props, required=()):
    return obj({"seq": SEQ, "at": TIME, "type": {"const": kind}, **props}, ["seq", "at", "type", *required])


move = obj({"from": S1, "to": S1}, ["from", "to"])
events = {
    "EventBatch": obj({"stream": S1, "events": arr(local("Event"), maxItems=100)}, ["stream", "events"]),
    "EventAnswer": obj({"taken": N0}, ["taken"]),
    "Event": {"oneOf": [
        event("imported", {"title": ID, "episodes": arr(t("EpisodeNumber"))}, ["title"]),
        event("stuck", {"title": ID, "episodes": arr(t("EpisodeNumber")), "item": ID, "problem": S1, "name": S1},
              ["title"]),
        event("changed", {"title": ID}),
        event("files_gone", {"paths": arr(S1, minItems=1)}, ["paths"]),
        event("files_renamed", {"renames": arr(move, minItems=1)}, ["renames"]),
        event("files_replaced", {"replacements": arr(move, minItems=1)}, ["replacements"]),
        event("test", {}),
        event("playable_changed", {"title": ID, "episodes": arr(ID)}, ["title"]),
        {**obj({"seq": SEQ, "at": TIME, "type": {"type": "string", "pattern": "^[a-z_]+$", "not": {"enum": KNOWN}}},
               ["seq", "at", "type"]),
         "description": "A type from a later revision: taken for its number, otherwise ignored."},
    ]},
}


def write(name, title, doc=None, defs=None):
    out = {"$schema": SCHEMA, "$id": f"{BASE}/{name}.json", "title": title}
    if defs is not None:
        out["$defs"] = defs
    if doc is not None:
        out.update(doc)
    (OUT / f"{name}.json").write_text(json.dumps(out, indent=2) + "\n", encoding="utf-8", newline="\n")


write("types", "Types shared by every message", defs=types)
write("handshake", "GET /couchdog/source", doc=handshake)
write("pairing", "POST /couchdog/pair", defs=pairing)
write("calls", "Bodies and answers of the calls from Couchdog to a source", defs=calls)
write("events", "Events, from a source to Couchdog", defs=events)

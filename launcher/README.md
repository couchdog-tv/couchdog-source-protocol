# Updating a connector with relaunch

One way for a connector to keep `SPEC.md` §9: **[relaunch](https://github.com/couchdog-tv/relaunch)**, a launcher that
lets a self-hosted program update itself and go back by itself when a new version doesn't become healthy. It has a
POSIX shell launcher for Linux (a container's entrypoint, or a systemd unit) and a jar for Windows services. MIT.
Couchdog's own server updates itself with it, and so does its example connector, Relayarr. A connector may go back
from a bad version any other way; relaunch is there so it needn't invent one.

**relaunch's README is the reference** for everything that isn't Couchdog's: the signed app bundle and its
`bundle.info`, the launcher's settings, what it does with a staged bundle, the trial and going back, `outcome` and
`.good`, the runtime number, and how to take a release into a program (pin it and check its `SHA256SUMS`). Read its
"The app's side" first: check, verify, stage, stop.

What follows is only what §9 adds to that: when a connector gets an update, when it switches, and what it reports.

## Getting an update ready

Getting an update restarts nothing (§9), so a connector gets it **ahead of the switch**: when Couchdog first asks, or
earlier where the connector's own settings say so.

1. Read the update list. Nothing newer than `LAUNCHER_APP_CODE`: nothing to do. A release whose runtime
   (`minRuntime`) is above `LAUNCHER_RUNTIME`: `blocked` (below).
2. Download the bundle to a file of its own in `LAUNCHER_HOME`, not named `.download.*` (which the launcher deletes at
   each start), named by the release's sha256 so a changed release starts afresh. Resume a partial download with
   `Range`, from the list's address each time (never a redirect's, which may have expired), accepting a `206` only
   when its `Content-Range` starts where the file ends and its total is the list's size; a `200` starts again from
   nothing; a `416` drops the partial and starts again (a partial already the list's size goes straight to the checks,
   without asking). Network failures are tried again, at most an hour apart, and reported as `download` `waiting`
   with `retryAt`.
3. Check it as relaunch's README says (size, sha256, signature, `bundle.info`'s `name` and `code`). A bundle that
   fails these isn't downloaded again until the list names another: a `problem`. A failure of the machine's own (a
   full disk, a folder it can't write) is a `problem` too, said in words, but tried again once the connector restarts:
   it isn't the release's fault.
4. Keep it **ready**: the checked bundle and its signature in a folder of their own, made whole and renamed into place.
   `GET /couchdog/v1/update` then says `download` `ready`.

At start, drop a ready update that's no newer than the version running (a newer image came), for a runtime this one
hasn't, or whose signature this runtime's key doesn't take.

## `POST /couchdog/v1/update`: `202` or `409`

Answered within the read timeout (§6.5), never waiting for a download.

- **`202`**, only when a ready update is there and still the newest. Read the list afresh first: the ready bundle must
  still be the list's newest (its `code` and `sha256`), newer than this version, and for a runtime this one has. Then
  note which release it's switching to (its code and version, in a file of its own), rename it to `staged/` in
  `LAUNCHER_HOME` in one step (one staged before and never taken in is replaced), answer `202`, and stop. relaunch
  does the rest.
- **`409`** otherwise:
  - the ready bundle is no longer the newest: drop it and answer `409` with `download`, getting the newer one;
  - still getting it: `409` with `download`, and a download that had stopped, or is waiting to try again, is started
    again at once by this call;
  - the list can't be read now: `409` with `download` `waiting` and `retryAt`, never "nothing to do", as it can't tell
    whether what it holds is still the newest;
  - nothing to do (up to date, `blocked`, or a `problem` that stands): `409` without `download`.

## Unpaired: switching by itself at night

Paired, a connector restarts for an update only after answering Couchdog's `202`. Unpaired, when it updates is its
own business, and a connector may switch by itself at night. Just before staging, it checks that it still isn't
paired: once paired, only Couchdog's `POST` switches it.

## `problem` and `blocked`

- **`problem`**, coming back from a switch: read relaunch's `outcome`. A `rolled-back` or `refused` for the release it
  staged (its `at=` after the staging) is the `problem` to report, in words for whoever set Couchdog up ("Relayarr
  1.5.0 didn't start well, so it went back to 1.4.0"), until a newer release is out; that release isn't tried again.
  A bundle refused before it was unpacked has no `version=` in `outcome`: the note made before staging says which
  release it was. A download that isn't what its release says is a `problem` too (above).
- **`blocked`**: the newest release needs a newer runtime than this one (its `minRuntime` above `LAUNCHER_RUNTIME`).
  Say what to do instead, in words: take the newest image, or the newest installer. A blocked connector isn't asked to
  update.

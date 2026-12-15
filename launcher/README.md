# A launcher for connectors that update themselves

One way for a connector to keep `SPEC.md` §9 on Linux, in a container or installed straight on the machine:
`app-launcher.sh`, one POSIX shell file with nothing of any one program in it, and the rules below for the program
it runs. Couchdog's own server updates itself this way, and so does its example connector, Relayarr. A connector may
go back from a bad version any other way; this is here so it needn't invent one. MIT, like the rest of this
repository: copy it.

**In short:** the image (or the machine) is a stable **runtime** with the launcher as its entrypoint. Each release
publishes a signed **app bundle**. The program downloads its release's bundle, checks it, and keeps it **ready**; when
Couchdog asks (`POST /couchdog/v1/update` answered `202`), it **stages** it beside the launcher and stops. The
launcher checks it again, unpacks it, runs it, and **goes back** to the version before if it doesn't become healthy.
No container socket, no container recreated: it works the same on Docker, Podman (rootless too), a NAS and systemd.

## The parts

| Part | What it is |
|---|---|
| Launcher | `app-launcher.sh`, copied unchanged into the program's repository; its first line's number says which version |
| Runtime | what the bundle runs on (its language's runtime, the launcher): the image, or the machine's packages; a number, `LAUNCHER_RUNTIME` |
| App bundle | a `.tar.gz` of the program, `bundle.info` first, signed, one per release |
| Update list | where the program hears of its newest release: its version, and its bundle's address, size, sha256, signature and runtime |
| Signing key | RSA, its private half a secret of the program's release workflow alone, its public half in the runtime |

## The app bundle

A gzipped tar, unpacked as the version's folder, with **`bundle.info`** first (so it's read without unpacking the
rest):

```
name=example          the program's name: the launcher runs only its own program's bundles
code=15               the version's code, an integer that only grows: newest wins
version=1.5.0         the version as people read it
minRuntime=1          the oldest runtime it runs on
```

Everything else in it is the program's: what `LAUNCHER_COMMAND` starts, run in that folder.

**Its signature**: RSA, PKCS #1 v1.5 over SHA-256 of the `.tar.gz`'s bytes, base64, made in the release workflow
(`openssl dgst -sha256 -sign key.pem bundle.tar.gz | base64 -w0`). The host it's downloaded from never has the key, so
a host that's broken into can't hand out a bundle that runs, and the launcher checks it again at every start.

## The launcher

Settings, in its environment (the image's `ENV`, or the systemd unit's):

| Setting | What it is |
|---|---|
| `LAUNCHER_APP` | the program's name, as `bundle.info` says it |
| `LAUNCHER_HOME` | a folder it may write that outlives the container (in the program's data volume) |
| `LAUNCHER_RUN` | where the version that runs is unpacked, rebuilt at each start (default: a folder in `$TMPDIR`) |
| `LAUNCHER_BUNDLED` | the version it was installed with (the image's), a folder with its own `bundle.info` |
| `LAUNCHER_COMMAND` | how to start a version, run by `sh` in its folder (`exec`'d, so it gets signals) |
| `LAUNCHER_HEALTH_CHECK` | a command that succeeds once the program is healthy (below) |
| `LAUNCHER_HEALTH_TIMEOUT` | seconds a new version has to become healthy, from its start (default 180) |
| `LAUNCHER_PUBLIC_KEY` | the PEM of the public key bundles are signed with |
| `LAUNCHER_RUNTIME` | this runtime's number |
| `LAUNCHER_RELEASES` | the program's update list, passed on to it (the launcher never reads it) |

The program gets them all, and `LAUNCHER_VERSION` (the launcher's own), `LAUNCHER_APP_DIR` and `LAUNCHER_APP_CODE`
(the version running), and `LAUNCHER_ON_TRIAL` (`true` while that version hasn't been healthy here yet).

**What the signature protects**: only what a signed bundle holds ever runs, or what the launcher was installed with.
Each version is kept in `versions/<code>/` as its signed `bundle.tar.gz` and `bundle.sig`, never unpacked there. At
every start the launcher copies the one to run off the data folder once, checks the signature on that copy, and
unpacks that same copy into `LAUNCHER_RUN`, which it empties first. So a file written into the data folder never runs
unless the key signed it, and nothing can be swapped between the check and the unpacking.

What it does, each time it starts and each time the program stops:

1. **Tidies up** what a stop or a power cut left half done: `$LAUNCHER_HOME/.download.*` and `.staging.*`, and its
   own unfinished take-ins.
2. **A staged bundle** (`$LAUNCHER_HOME/staged/`, holding `bundle.tar.gz` and `bundle.sig`) is checked, then its
   `bundle.info`: this program's `name`, a `code`, a `minRuntime` it has. The copy it checked is kept as
   `versions/<code>/`, renamed into place whole; anything else is refused. Either way `staged/` goes.
3. **The newest version it has runs**: the highest `code` among the kept versions that check out and
   `LAUNCHER_BUNDLED`. So a newer image wins over older versions it updated itself to (as long as the image's
   `bundle.info` says its real code). A version kept for a newer runtime is left for when a newer image comes.
4. **A version that hasn't been healthy here yet is on trial**: if it stops, or `LAUNCHER_HEALTH_CHECK` hasn't
   succeeded within `LAUNCHER_HEALTH_TIMEOUT` seconds of its start, it's stopped and removed, and the next newest runs
   (going back). Once healthy it's marked good (`versions/<code>/.good`), and only it and the newest good version
   before it are kept. A good version that stops later is restarted like any program, never gone back from.
5. **What came of a bundle** is written to `$LAUNCHER_HOME/outcome`, replaced whole, for the program to read and tell:
   `result=` `installed`, `rolled-back` or `refused`; `version=`; `from=`; `reason=` in words; `at=` (seconds since
   1970).
6. **When the program stops** with a bundle staged, back to 1, whatever its exit code. Otherwise the launcher stops too,
   with the program's exit code, so the container's restart policy or systemd's `Restart=` starts it again. A stop it's
   sent (`SIGTERM`) is passed on to the program.

**The names it owns in `LAUNCHER_HOME`**: `versions/`, `staged/`, `outcome` (and `outcome.tmp`), and anything named
`.download.*` or `.staging.*`, which it deletes at every start. Everything else there is the program's, and a later
launcher never takes it. A download that must survive a restart (§9's getting an update) goes under another name.

**The health check** is run by `sh`, with `eval`, in the version's folder and with the program's environment, every 2
seconds until it succeeds. It must end by itself (`curl --max-time 5`): its time counts against the trial.

**A version on trial runs in full** before anything has said it's healthy, so a program makes no change at startup an
older version can't read (a data migration that can't be undone) while `LAUNCHER_ON_TRIAL=true`: it waits until
`versions/$LAUNCHER_APP_CODE/.good` exists, or makes the change in a way the version before still reads.

**A runtime only adds.** A newer runtime must still run every bundle before it that could still be kept: its number
goes up only when something is added, never when something an older bundle uses is removed or changed. A change like
that is a new program name, or a new key.

It needs a POSIX `sh`, `openssl`, `tar` with `gzip`, `sed`, `sort`, `cp` and `date`; in a container, an init in front
of it that reaps (`tini --`, or `docker run --init`). Its own file must keep LF line endings.

## The program's side

**Getting an update** (§9: when Couchdog first asks, or earlier where the program's own settings say so):

1. Read the update list. Nothing newer than `LAUNCHER_APP_CODE`: nothing to do. A release whose `minRuntime` is above
   `LAUNCHER_RUNTIME`: `blocked`, saying to take the newest image.
2. Download the bundle to a file of its own in `LAUNCHER_HOME`, not named `.download.*` (which the launcher deletes),
   named by the release's sha256 so a changed release starts afresh. Resume a partial download with `Range`, from the
   list's address each time (never a redirect's, which may have expired), accepting a `206` only when its
   `Content-Range` starts where the file ends and its total is the list's size; a `200` starts again from nothing; a
   `416` drops the partial and starts again (a partial already the list's size goes straight to the checks, without
   asking). Network failures are tried again, at most an hour apart.
3. **Check it**: `size` and `sha256` as the list says; the signature with `LAUNCHER_PUBLIC_KEY`; its `bundle.info`:
   this program's `name`, the `code` the list names, newer than this version's. A bundle that fails these isn't
   downloaded again until the list names another (§9's `problem`). A failure of this machine's own (a full disk, a
   folder it can't write) is a `problem` too, said in words, but tried again once the program restarts: it isn't the
   release's fault.
4. Keep it **ready**: the checked bundle and its signature in a folder of their own, made whole and renamed into place.

**Switching**, when Couchdog asks and a ready update is there:

1. Read the list afresh. Switch only if the ready bundle is still the list's newest (its `code` and `sha256`), newer
   than this version, and for a runtime this one has; else drop it and answer `409`, getting the newer one. A list
   that can't be read now is a `409` with `download` (`waiting`, and when it reads again), never "nothing to do". A
   download that had stopped, or is waiting to try again, is started again at once by the `POST`. An unpaired
   program switching by itself (at night) checks, just before staging, that it still isn't paired: once paired, only
   Couchdog's `POST` switches it.
2. Note which release it's switching to (its code and version, in a file of its own), rename it to `staged/` in one
   step (one staged before and never taken in is replaced), answer `202`, and stop.
3. **Coming back**, read `outcome`: a `rolled-back` or `refused` for that release is the `problem` to tell, until a
   newer release is out. A bundle the launcher refuses before unpacking it has no `version=` in `outcome`: the note
   from step 2 says which release it was.

At start, drop a ready update that's no newer than the version running (a newer image came), for a runtime this one
hasn't, or whose signature this image's key doesn't take.

## Using it

- **The image** (a sketch):

  ```dockerfile
  FROM <the program's runtime>
  RUN <install curl, openssl, tini>
  COPY <the bundle, unpacked> /app/
  COPY app-launcher.sh /usr/local/bin/app-launcher
  COPY update-key.pem /etc/<program>/update-key.pem
  ENV LAUNCHER_RUNTIME=1 LAUNCHER_APP=<program> LAUNCHER_HOME=/data/launcher LAUNCHER_BUNDLED=/app \
      LAUNCHER_PUBLIC_KEY=/etc/<program>/update-key.pem LAUNCHER_COMMAND="<start it>" \
      LAUNCHER_HEALTH_CHECK="curl -fsS -o /dev/null --max-time 5 http://127.0.0.1:<port>/couchdog/source"
  ENTRYPOINT ["tini", "--", "sh", "/usr/local/bin/app-launcher"]
  ```

  An image built from source says its real `code` in its `bundle.info` (the release's with the same source), or a
  version it updated itself to will always outrank it.
- **Its key**: `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072`; the private half a secret of its
  release workflow alone (a protected environment), the public half in its image.
- **Its releases**: build the bundle with `bundle.info` first, sign it, check the signature against the public half,
  publish it with its list entry.
- **Raising the runtime**: when the image changes in a way a release needs, raise `LAUNCHER_RUNTIME` in the image and
  the `minRuntime` its releases say.

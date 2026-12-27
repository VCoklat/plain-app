#!/usr/bin/env python3
"""PlainApp Hemat's changes to plain-core, made in cargo's own checkout before the build.

Screen sharing: two more qualities, SUPER and ULTRA, for slow networks (ScreenMirrorMode.kt has them too); and
line.rs, with which the pictures follow a slow line instead of piling up in front of it.

Paired devices are pinged every 20 seconds for as long as the process lives, also when nobody uses the app.
pace.rs makes that every 5 minutes while the app is not on the screen, and a device that is away is tried
less and less often.

Each change names the exact text it replaces. If upstream has moved it, that change is left out: without the
qualities the viewer falls back to Data Saver, without the line a slow one lags as in the original app, and
without the pace the script ends with an error, for the app to be built without it (see .github/workflows/hemat-apk.yml).
Usage: patch_core.py [plain-core folder]   (default: the one Cargo.lock names, as cargo checked it out)
"""
import json, os, shutil, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
PEERS = "plain-rs/src/features/services/peers/"

MIRROR = "plain-server/src/graphql/resolvers/screen_mirror/"

QUALITIES = {
    MIRROR + "mod.rs": [
        ("    Hd,\n    Smooth,\n}\n", "    Hd,\n    Smooth,\n    Super,\n    Ultra,\n}\n"),
        ("            \"SMOOTH\" => Self::Smooth,\n",
         "            \"SMOOTH\" => Self::Smooth,\n            \"SUPER\" => Self::Super,\n            \"ULTRA\" => Self::Ultra,\n"),
        ("            Self::Smooth => \"SMOOTH\",\n",
         "            Self::Smooth => \"SMOOTH\",\n            Self::Super => \"SUPER\",\n            Self::Ultra => \"ULTRA\",\n"),
    ],
    MIRROR + "mutation.rs": [
        ("if mode==ScreenMirrorMode::Smooth {720}else{1080}", "if mode==ScreenMirrorMode::Hd {1080}else{720}"),
    ],
}

SOCKET = "plain-server/src/http/websocket/"

LINE = {
    SOCKET + "mod.rs": [
        ("#[cfg(feature = \"core\")]\npub(crate) mod screen;\n",
         "#[cfg(feature = \"core\")]\npub(crate) mod screen;\n\n#[cfg(feature = \"core\")]\nmod line;\n"),
    ],
    SOCKET + "runtime.rs": [
        ("    ws.max_message_size(65536)", "    if channel == Channel::Screen {\n        super::line::keep_short(&params.cid, remote);\n    }\n    ws.max_message_size(65536)"),
        ("\nfn close(code: u16, reason: &'static str) -> Message {\n", "\npub(super) fn close(code: u16, reason: &'static str) -> Message {\n"),
        ("\nfn enabled(state: &ServerState) -> bool {\n", "\npub(super) fn enabled(state: &ServerState) -> bool {\n"),
        ("""                    if channel == Channel::ImageEditor {
                        let Some(bytes) = stream""", """                    if channel == Channel::Screen {
                        let Some(stream) = stream.take() else { break; };
                        super::line::serve(&mut socket, stream, &mut receiver, &mut closed, &mut stop, &state, &params.cid).await;
                        break;
                    }
                    if channel == Channel::ImageEditor {
                        let Some(bytes) = stream"""),
    ],
}

PACE = {
    PEERS + "mod.rs": [
        ("pub mod management;\n", "pub mod management;\n\npub mod pace;\n"),
    ],
    PEERS + "management.rs": [
        ("""    let mut stop = state.stop.clone();
    let mut delay = Duration::from_secs(1);
    loop {
""", """    let mut stop = state.stop.clone();
    let mut delay = Duration::from_secs(1);
    let mut pace = super::pace::Pace::new(&state);
    loop {
"""),
        ("""                    let mut heartbeat = tokio::time::interval_at(
                        tokio::time::Instant::now() + Duration::from_secs(20),
                        Duration::from_secs(20),
                    );
""", """                    let mut heartbeat = pace.heartbeat();
"""),
        ("""                            _ = heartbeat.tick() => {
""", """                            pings = pace.changed() => {
                                heartbeat = pings;
                                continue;
                            },
                            _ = heartbeat.tick() => {
"""),
        ("""            _ = tokio::time::sleep(delay) => {},
        }
        delay = next_delay(delay);
""", """            _ = pace.wait(delay) => {},
        }
        delay = next_delay(delay);
"""),
    ],
    PEERS + "status_outgoing.rs": [
        ("""        let mut attempts = 0u32;
        while self.current(epoch) {
            if attempts > 0 {
                tokio::time::sleep(Duration::from_millis(
""", """        let mut attempts = 0u32;
        let mut pace = super::pace::Pace::new(&state);
        while self.current(epoch) {
            if attempts > 0 {
                pace.wait(Duration::from_millis(
"""),
    ],
}

SUBSCRIPTION_PACE = {
    PEERS + "subscriptions.rs": [
        ("""        let mut heartbeat = tokio::time::interval_at(
            tokio::time::Instant::now() + Duration::from_secs(20),
            Duration::from_secs(20),
        );
        let mut pong_deadline = None;
""", """        let mut pace = super::pace::Pace::new(&self.state);
        let mut heartbeat = pace.heartbeat();
        let mut pong_deadline = None;
"""),
        ("""                _ = heartbeat.tick() => {
""", """                pings = pace.changed() => {
                    heartbeat = pings;
                    continue;
                },
                _ = heartbeat.tick() => {
"""),
    ],
}

NODELAY = {
    "plain-server/src/http/listeners/mod.rs": [
        ("plain_libs::axum::serve(http, app)", "plain_libs::axum::serve(http, app).tcp_nodelay(true)"),
    ],
    "plain-server/src/native/sockets.rs": [
        ("        path == \"/screen\",\n        Some(plain_libs::tokio_tungstenite::Connector::Rustls(",
         "        true,\n        Some(plain_libs::tokio_tungstenite::Connector::Rustls("),
    ],
}

SOCKET_FAST_LOOP = {
    "plain-server/src/native/sockets.rs": [
        ("""    let mut changed = state.db.peer_changes();
    let result = async {
        loop {
            route.check_current(state)?;
            tokio::select! {""", """    let mut changed = state.db.peer_changes();
    route.check_current(state)?;
    let result = async {
        loop {
            tokio::select! {"""),
        ("""                message = socket.next() => match message {
                    Some(Ok(Message::Binary(bytes))) => {
                        route.check_current(state)?;
                        let plain = stream.decode(&bytes, &route.key)""", """                message = socket.next() => match message {
                    Some(Ok(Message::Binary(bytes))) => {
                        let plain = stream.decode(&bytes, &route.key)"""),
    ],
}


def checkout():
    out = subprocess.check_output(
        ["cargo", "metadata", "--locked", "--format-version", "1", "--manifest-path",
         os.path.join(HERE, "..", "..", "plain-rs", "Cargo.toml")])
    found = [p["manifest_path"] for p in json.loads(out)["packages"] if p["name"] == "plain-rs"]
    if len(found) != 1:
        sys.exit(f"expected one plain-rs package, found {found}")
    return os.path.dirname(os.path.dirname(found[0]))


def patch(core, changes):
    """all of them or none"""
    done = {}
    for rel, fixes in changes.items():
        path = os.path.join(core, *rel.split("/"))
        with open(path, encoding="utf-8") as f:
            text = f.read()
        for old, new in fixes:
            if new in text:
                continue
            if text.count(old) != 1:
                raise LookupError(f"{rel}: expected 1 of {old.strip()[:80]!r}, found {text.count(old)}; plain-core changed, update scripts/hemat/patch_core.py")
            text = text.replace(old, new)
        done[path] = text
    for path, text in done.items():
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        print(f"patched {os.path.relpath(path, core)}")


def main(core):
    try:
        patch(core, QUALITIES)
    except (LookupError, OSError) as e:
        print(f"::warning::only the first two screen sharing qualities in this build: {e}")
    try:
        patch(core, LINE)
        shutil.copyfile(os.path.join(HERE, "line.rs"), os.path.join(core, *SOCKET.split("/"), "line.rs"))
        print(f"added {SOCKET}line.rs")
    except (LookupError, OSError) as e:
        print(f"::warning::the shared screen lags on slow lines in this build: {e}")
    try:
        patch(core, PACE)
    except (LookupError, OSError) as e:
        sys.exit(str(e))
    shutil.copyfile(os.path.join(HERE, "pace.rs"), os.path.join(core, *PEERS.split("/"), "pace.rs"))
    print(f"added {PEERS}pace.rs in {core}")
    for label, optional in [
        ("subscription heartbeat pacing", SUBSCRIPTION_PACE),
        ("HTTP and native socket TCP_NODELAY", NODELAY),
        ("native socket per-packet DB check skip", SOCKET_FAST_LOOP),
    ]:
        try:
            patch(core, optional)
        except (LookupError, OSError) as e:
            print(f"::warning::skipped {label} in this build: {e}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else checkout())

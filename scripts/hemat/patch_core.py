#!/usr/bin/env python3
"""PlainApp Hemat's change to plain-core, made in cargo's own checkout before the build.

Paired devices are pinged every 20 seconds for as long as the process lives, also when nobody uses the app.
pace.rs makes that every 5 minutes while the app is not on the screen, and a device that is away is tried
less and less often.

Each change names the exact text it replaces. If upstream has moved it, nothing is written and the script
ends with an error: the app is then built without the change (see .github/workflows/hemat-apk.yml).
Usage: patch_core.py [plain-core folder]   (default: the one Cargo.lock names, as cargo checked it out)
"""
import json, os, shutil, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
PEERS = "plain-rs/src/features/services/peers/"

FIXES = {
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


def checkout():
    out = subprocess.check_output(
        ["cargo", "metadata", "--locked", "--format-version", "1", "--manifest-path",
         os.path.join(HERE, "..", "..", "plain-rs", "Cargo.toml")])
    found = [p["manifest_path"] for p in json.loads(out)["packages"] if p["name"] == "plain-rs"]
    if len(found) != 1:
        sys.exit(f"expected one plain-rs package, found {found}")
    return os.path.dirname(os.path.dirname(found[0]))


def main(core):
    done = {}
    for rel, fixes in FIXES.items():
        path = os.path.join(core, *rel.split("/"))
        with open(path, encoding="utf-8") as f:
            text = f.read()
        for old, new in fixes:
            if new in text:
                continue
            if text.count(old) != 1:
                sys.exit(f"{rel}: expected 1 of {old.strip()[:80]!r}, found {text.count(old)}; plain-core changed, update scripts/hemat/patch_core.py")
            text = text.replace(old, new)
        done[path] = text
    # all or nothing
    for path, text in done.items():
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        print(f"patched {os.path.relpath(path, core)}")
    shutil.copyfile(os.path.join(HERE, "pace.rs"), os.path.join(core, *PEERS.split("/"), "pace.rs"))
    print(f"added {PEERS}pace.rs in {core}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else checkout())

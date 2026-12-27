#!/bin/bash
# Changes plain-core for PlainApp Hemat before the APKs are built, and makes sure that it still compiles. If it
# does not, plain-core is put back as it was: an app without these changes is better than none.
#
#   scripts/hemat/prepare_core.sh          # changes and checks
#   scripts/hemat/prepare_core.sh test     # changes, then runs the tests of what was changed
#
# Prints "paced" as its last line when the app may be built with --cfg hemat_core.
set -euo pipefail
cd "$(dirname "$0")/../.."
app=$PWD
# plain-core pins a toolchain of its own; the app is built with this one.
RUSTUP_TOOLCHAIN=$(rustup show active-toolchain | cut -d' ' -f1)
export RUSTUP_TOOLCHAIN
cargo fetch --locked --manifest-path plain-rs/Cargo.toml >&2
core=$(python3 scripts/hemat/patch_core.py --where)
target=${CORE_TARGET_DIR:-${RUNNER_TEMP:-/tmp}/hemat-core}

paced=1
python3 scripts/hemat/patch_core.py "$core" >&2 || {
  paced=0
  echo "::warning::scripts/hemat/patch_core.py no longer fits plain-core: this build pings as often as the original" >&2
}
cd "$core"

if [ "${1:-}" = test ]; then
  [ "$paced" = 1 ] || exit 1
  cargo test --locked --target-dir "$target" -p plain-server --lib --features core,http_transport \
    -- websocket::line native::sockets websocket::runtime >&2
  cargo test --locked --target-dir "$target" -p plain-rs --lib --no-default-features \
    --features "runtime,runtime-media,tls,test-seams,linux-platform" \
    -- peers::pace peers::subscriptions host::bridge >&2
  exit
fi

if ! cargo check --locked --target-dir "$target" -p plain-server --features core,http_transport >&2; then
  echo "::warning::plain-core does not compile with the changes of scripts/hemat: this build is made without them" >&2
  git checkout -q -- .
  git clean -fdq -e .cargo-ok
  paced=0
fi
rm -rf "$target"
cd "$app"
if [ "$paced" = 1 ]; then echo paced; else echo plain; fi

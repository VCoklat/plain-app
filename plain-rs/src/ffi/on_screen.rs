//! Whether the app is on the screen. While it is not, the connections to paired devices are checked far less
//! often: scripts/hemat/patch_core.py adds that to plain-core, and `hemat_core` says that it did.
#![allow(unexpected_cfgs)]
use jni::{EnvUnowned, objects::JObject, sys::jboolean};

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_ismartcoding_plain_rust_native_RustNativeBindings_setOnScreen(
    _: EnvUnowned<'_>,
    _: JObject<'_>,
    on: jboolean,
) {
    #[cfg(hemat_core)]
    plain_rs::features::services::peers::pace::set_on_screen(on);
    #[cfg(not(hemat_core))]
    let _ = on;
}

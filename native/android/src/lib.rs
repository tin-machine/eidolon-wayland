pub mod build_info;
mod clipboard_ui;
pub mod registry;
mod ui_snapshot;

#[cfg(target_os = "android")]
mod bridge;

#[cfg(any(test, target_os = "android"))]
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
// JNI is present only in the Android build.
mod terminal;

#[cfg(target_os = "android")]
mod terminal_glyph;

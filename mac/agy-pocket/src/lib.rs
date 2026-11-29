//! agy-pocket Mac helper: the `agy` wrapper, the daemon and the menu-bar app.

pub mod daemon;
pub mod state;
pub mod tls;
#[cfg(target_os = "macos")]
pub mod tray;
pub mod update_check;
pub mod wrapper;

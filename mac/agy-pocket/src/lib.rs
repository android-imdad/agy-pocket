//! agy-pocket Mac helper: the `agy` wrapper, the daemon and the menu-bar app.

pub mod bundle;
pub mod daemon;
pub mod exec_env;
#[cfg(target_os = "macos")]
pub mod macos;
pub mod state;
pub mod tls;
#[cfg(target_os = "macos")]
pub mod tray;
pub mod update_check;
pub mod wrapper;

//! Small AppKit and ServiceManagement calls for the menu-bar app: alerts,
//! the "Open at login" item (`SMAppService.mainApp`, macOS 13+), and opening
//! a release page.

use std::process::Command;

use objc2::runtime::AnyClass;
use objc2::MainThreadMarker;
use objc2_app_kit::{NSAlert, NSApplication};
use objc2_foundation::NSString;
use objc2_service_management::{SMAppService, SMAppServiceStatus};

use agy_pocket_core::update::is_release_page;

/// Show a modal alert and return the index of the button pressed (0 is the
/// first, the default). Main thread only.
pub fn alert(mtm: MainThreadMarker, title: &str, text: &str, buttons: &[&str]) -> usize {
    let app = NSApplication::sharedApplication(mtm);
    // A menu-bar app is not active; bring the alert to the front.
    #[allow(deprecated)]
    app.activateIgnoringOtherApps(true);
    let alert = NSAlert::new(mtm);
    alert.setMessageText(&NSString::from_str(title));
    alert.setInformativeText(&NSString::from_str(text));
    for b in buttons {
        alert.addButtonWithTitle(&NSString::from_str(b));
    }
    let response = alert.runModal();
    // NSAlertFirstButtonReturn is 1000, the second 1001, and so on.
    usize::try_from(response - 1000).unwrap_or(0)
}

/// Open an agy-pocket release page in the default browser. Anything else is
/// refused.
pub fn open_release_page(url: &str) {
    if !is_release_page(url) {
        eprintln!("agy-pocket: not opening {url:?}");
        return;
    }
    if let Err(e) = Command::new("/usr/bin/open").arg(url).spawn() {
        eprintln!("agy-pocket: open {url}: {e}");
    }
}

/// The app's login item, as System Settings > General > Login Items has it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LoginItem {
    Off,
    On,
    /// Registered, but the user has to allow it in System Settings.
    NeedsApproval,
}

/// Callers check [`crate::bundle::login_item_support`] first. This also
/// returns None if the class is missing (before macOS 13).
fn main_app_service() -> Option<objc2::rc::Retained<SMAppService>> {
    AnyClass::get(c"SMAppService")?;
    // SAFETY: the class exists (macOS 13+); mainAppService has no arguments.
    Some(unsafe { SMAppService::mainAppService() })
}

pub fn login_item() -> Option<LoginItem> {
    let service = main_app_service()?;
    // SAFETY: a plain property read on a valid SMAppService.
    let status = unsafe { service.status() };
    Some(match status {
        SMAppServiceStatus::Enabled => LoginItem::On,
        SMAppServiceStatus::RequiresApproval => LoginItem::NeedsApproval,
        _ => LoginItem::Off,
    })
}

/// Register or unregister the app as a login item.
pub fn set_login_item(on: bool) -> Result<(), String> {
    let service = main_app_service().ok_or("login items need macOS 13 or later")?;
    // SAFETY: valid SMAppService; errors come back as NSError.
    let result = unsafe {
        if on {
            service.registerAndReturnError()
        } else {
            service.unregisterAndReturnError()
        }
    };
    result.map_err(|e| e.localizedDescription().to_string())
}

/// System Settings > General > Login Items.
pub fn open_login_items_settings() {
    if main_app_service().is_some() {
        // SAFETY: a class method without arguments, macOS 13+.
        unsafe { SMAppService::openSystemSettingsLoginItems() };
    }
}

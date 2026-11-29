//! Where the running binary lives: inside `agy-pocket.app` or not, and
//! whether that place lasts. An app opened straight from its disk image, or
//! moved by Gatekeeper's App Translocation to a random read-only path, goes
//! away later, so the shell integration and the login item must not point
//! at it.

use std::ffi::OsString;
use std::path::{Path, PathBuf};

/// `…/X.app/Contents/MacOS/<exe>` gives `…/X.app`.
pub fn app_bundle_of(exe: &Path) -> Option<PathBuf> {
    let macos = exe.parent()?;
    let contents = macos.parent()?;
    let app = contents.parent()?;
    let named = |p: &Path, n: &str| p.file_name().is_some_and(|f| f == n);
    let is_app = app
        .extension()
        .is_some_and(|e| e.eq_ignore_ascii_case("app"));
    (named(macos, "MacOS") && named(contents, "Contents") && is_app).then(|| app.to_path_buf())
}

/// Finder, `open` and the login item start the app with no arguments (macOS
/// before 10.9 added a `-psn_…` one). From a terminal, a subcommand is given.
pub fn launched_as_app(exe: &Path, args: &[OsString]) -> bool {
    app_bundle_of(exe).is_some()
        && args
            .iter()
            .all(|a| a.to_string_lossy().starts_with("-psn_"))
}

/// A path that will not last: on a read-only volume (a mounted disk image,
/// or App Translocation's mount) or under App Translocation.
pub fn is_temporary(exe: &Path, read_only: bool) -> bool {
    read_only
        || exe
            .components()
            .any(|c| c.as_os_str() == "AppTranslocation")
}

pub const MOVE_FIRST: &str = "move agy-pocket to Applications first";

/// The binary the shell integration should run, or why it can't be this one.
pub fn shell_target(exe: &Path, read_only: bool) -> Result<PathBuf, &'static str> {
    if is_temporary(exe, read_only) {
        Err(MOVE_FIRST)
    } else {
        Ok(exe.to_path_buf())
    }
}

/// Whether "Open at login" (SMAppService.mainApp, macOS 13+) can work for
/// this binary, or a short reason why not.
pub fn login_item_support(
    exe: &Path,
    read_only: bool,
    macos_major: Option<u32>,
) -> Result<(), &'static str> {
    if app_bundle_of(exe).is_none() {
        return Err("open agy-pocket.app to use this");
    }
    if is_temporary(exe, read_only) {
        return Err(MOVE_FIRST);
    }
    match macos_major {
        Some(v) if v >= 13 => Ok(()),
        _ => Err("needs macOS 13 or later"),
    }
}

/// True if `path` is on a read-only file system.
#[cfg(target_os = "macos")]
pub fn is_read_only(path: &Path) -> bool {
    use std::os::unix::ffi::OsStrExt;
    let Ok(c) = std::ffi::CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    let mut st = std::mem::MaybeUninit::<libc::statfs>::zeroed();
    // SAFETY: c is NUL-terminated and st is valid for writes of one statfs.
    let rc = unsafe { libc::statfs(c.as_ptr(), st.as_mut_ptr()) };
    // SAFETY: statfs filled st when it returned 0.
    rc == 0 && unsafe { st.assume_init() }.f_flags & (libc::MNT_RDONLY as u32) != 0
}

#[cfg(not(target_os = "macos"))]
pub fn is_read_only(_path: &Path) -> bool {
    false
}

/// The macOS major version (`kern.osproductversion`, for example 15 for
/// 15.4.1).
#[cfg(target_os = "macos")]
pub fn macos_major() -> Option<u32> {
    let mut buf = [0u8; 32];
    let mut len = buf.len();
    // SAFETY: the name is NUL-terminated; buf and len describe a valid buffer.
    let rc = unsafe {
        libc::sysctlbyname(
            c"kern.osproductversion".as_ptr(),
            buf.as_mut_ptr().cast(),
            &mut len,
            std::ptr::null_mut(),
            0,
        )
    };
    if rc != 0 {
        return None;
    }
    let s = std::str::from_utf8(&buf[..len]).ok()?;
    s.trim_end_matches('\0').split('.').next()?.parse().ok()
}

#[cfg(not(target_os = "macos"))]
pub fn macos_major() -> Option<u32> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    const IN_APPS: &str = "/Applications/agy-pocket.app/Contents/MacOS/agy-pocket";

    #[test]
    fn finds_the_bundle() {
        assert_eq!(
            app_bundle_of(Path::new(IN_APPS)),
            Some(PathBuf::from("/Applications/agy-pocket.app"))
        );
        assert_eq!(
            app_bundle_of(Path::new("/opt/x/Agy Pocket.APP/Contents/MacOS/agy-pocket")),
            Some(PathBuf::from("/opt/x/Agy Pocket.APP"))
        );
        for not in [
            "/opt/agy-pocket/mac/target/release/agy-pocket",
            "/Applications/agy-pocket.app/agy-pocket",
            "/Applications/agy-pocket.app/Contents/agy-pocket",
            "/Applications/agy-pocket/Contents/MacOS/agy-pocket",
            "agy-pocket",
            "/",
        ] {
            assert_eq!(app_bundle_of(Path::new(not)), None, "{not}");
        }
    }

    #[test]
    fn opens_the_menu_bar_only_when_started_as_an_app() {
        let none: Vec<OsString> = vec![];
        assert!(launched_as_app(Path::new(IN_APPS), &none));
        assert!(launched_as_app(
            Path::new(IN_APPS),
            &[OsString::from("-psn_0_12345")]
        ));
        // From a terminal, the bundle binary is the CLI.
        assert!(!launched_as_app(
            Path::new(IN_APPS),
            &[OsString::from("run")]
        ));
        assert!(!launched_as_app(
            Path::new(IN_APPS),
            &[OsString::from("--help")]
        ));
        // A bare binary with no arguments prints its usage, as before.
        assert!(!launched_as_app(Path::new("/opt/bin/agy-pocket"), &none));
    }

    #[test]
    fn shell_integration_needs_a_lasting_path() {
        assert_eq!(
            shell_target(Path::new(IN_APPS), false),
            Ok(PathBuf::from(IN_APPS))
        );
        let translocated = "/private/var/folders/xy/T/AppTranslocation/0A1B/d/agy-pocket.app/Contents/MacOS/agy-pocket";
        assert_eq!(
            shell_target(Path::new(translocated), false),
            Err(MOVE_FIRST)
        );
        // Run from the mounted disk image.
        assert_eq!(
            shell_target(
                Path::new("/Volumes/agy-pocket/agy-pocket.app/Contents/MacOS/agy-pocket"),
                true
            ),
            Err(MOVE_FIRST)
        );
        // A development build is fine.
        assert!(shell_target(Path::new("/opt/src/mac/target/release/agy-pocket"), false).is_ok());
    }

    #[test]
    fn login_item_needs_the_bundle_in_a_lasting_place_on_macos_13() {
        let exe = Path::new(IN_APPS);
        assert_eq!(login_item_support(exe, false, Some(13)), Ok(()));
        assert_eq!(login_item_support(exe, false, Some(26)), Ok(()));
        assert_eq!(
            login_item_support(exe, false, Some(12)),
            Err("needs macOS 13 or later")
        );
        assert_eq!(
            login_item_support(exe, false, None),
            Err("needs macOS 13 or later")
        );
        assert_eq!(login_item_support(exe, true, Some(15)), Err(MOVE_FIRST));
        assert_eq!(
            login_item_support(Path::new("/opt/bin/agy-pocket"), false, Some(15)),
            Err("open agy-pocket.app to use this")
        );
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn reads_the_system() {
        assert!(macos_major().is_some_and(|v| v >= 11));
        let tmp = tempfile::tempdir().unwrap();
        assert!(!is_read_only(tmp.path()));
        assert!(!is_read_only(Path::new("/nonexistent/agy-pocket")));
    }
}

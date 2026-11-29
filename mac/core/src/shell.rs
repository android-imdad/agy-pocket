//! Shell integration: a marked block in `~/.zshrc` that routes `agy` through
//! `agy-pocket run`, falling back to the real agy if the binary is missing.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};

pub const BEGIN: &str = "# >>> agy-pocket >>>";
pub const END: &str = "# <<< agy-pocket <<<";

/// Double-quote a path for zsh.
fn quote(path: &str) -> String {
    let mut s = String::from("\"");
    for c in path.chars() {
        if matches!(c, '"' | '\\' | '$' | '`') {
            s.push('\\');
        }
        s.push(c);
    }
    s.push('"');
    s
}

pub fn block(exe: &Path) -> String {
    let p = quote(&exe.to_string_lossy());
    format!(
        "{BEGIN}\n\
         # Added by agy-pocket. Remove it from the agy-pocket menu (Remove shell integration).\n\
         agy() {{ if [ -x {p} ]; then {p} run -- \"$@\"; else command agy \"$@\"; fi }}\n\
         {END}\n"
    )
}

pub fn backup_path(rc: &Path) -> PathBuf {
    let mut name = rc.file_name().map(|n| n.to_os_string()).unwrap_or_default();
    name.push(".agy-pocket.bak");
    rc.with_file_name(name)
}

/// The text with our block removed, and whether one was there.
fn strip_block(text: &str) -> (String, bool) {
    let mut out = String::new();
    let mut inside = false;
    let mut found = false;
    for line in text.split_inclusive('\n') {
        let l = line.trim_end_matches(['\n', '\r']);
        if !inside && l == BEGIN {
            inside = true;
            found = true;
            continue;
        }
        if inside {
            if l == END {
                inside = false;
            }
            continue;
        }
        out.push_str(line);
    }
    (out, found)
}

pub fn is_installed(rc: &Path) -> bool {
    fs::read_to_string(rc)
        .map(|t| strip_block(&t).1)
        .unwrap_or(false)
}

/// Whether the block is installed and runs `exe` (not another copy).
pub fn is_installed_for(rc: &Path, exe: &Path) -> bool {
    fs::read_to_string(rc)
        .map(|t| t.contains(&block(exe)))
        .unwrap_or(false)
}

/// Copy `rc` to `<rc>.agy-pocket.bak` unless a backup already exists.
fn backup_once(rc: &Path) -> io::Result<()> {
    let bak = backup_path(rc);
    if rc.exists() && !bak.exists() {
        fs::copy(rc, &bak)?;
    }
    Ok(())
}

/// Install (or update) the block. Returns true if the file changed.
pub fn install(rc: &Path, exe: &Path) -> io::Result<bool> {
    let current = match fs::read_to_string(rc) {
        Ok(t) => t,
        Err(e) if e.kind() == io::ErrorKind::NotFound => String::new(),
        Err(e) => return Err(e),
    };
    let (mut rest, _) = strip_block(&current);
    if !rest.is_empty() && !rest.ends_with('\n') {
        rest.push('\n');
    }
    if !rest.is_empty() && !rest.ends_with("\n\n") {
        rest.push('\n');
    }
    let wanted = format!("{rest}{}", block(exe));
    // Keep an existing block in place if it is already correct.
    if current == wanted || current.contains(&block(exe)) {
        return Ok(false);
    }
    backup_once(rc)?;
    fs::write(rc, wanted)?;
    Ok(true)
}

/// Remove the block. Returns true if the file changed.
pub fn remove(rc: &Path) -> io::Result<bool> {
    let current = match fs::read_to_string(rc) {
        Ok(t) => t,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    let (mut rest, found) = strip_block(&current);
    if !found {
        return Ok(false);
    }
    // Drop the blank line install added before the block.
    if rest.ends_with("\n\n") {
        rest.pop();
    }
    backup_once(rc)?;
    fs::write(rc, rest)?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn install_is_idempotent_and_backs_up_once() {
        let dir = tempfile::tempdir().unwrap();
        let rc = dir.path().join(".zshrc");
        fs::write(&rc, "export FOO=1\nalias ll='ls -l'").unwrap();
        let exe = Path::new("/Applications/agy pocket/agy-pocket");
        assert!(install(&rc, exe).unwrap());
        let once = fs::read_to_string(&rc).unwrap();
        assert!(once.starts_with("export FOO=1\nalias ll='ls -l'\n\n# >>> agy-pocket >>>\n"));
        assert!(once.contains(r#"agy() { if [ -x "/Applications/agy pocket/agy-pocket" ]; then "/Applications/agy pocket/agy-pocket" run -- "$@"; else command agy "$@"; fi }"#));
        assert!(is_installed(&rc));
        let bak = backup_path(&rc);
        assert_eq!(
            fs::read_to_string(&bak).unwrap(),
            "export FOO=1\nalias ll='ls -l'"
        );
        assert!(
            !install(&rc, exe).unwrap(),
            "second install changes nothing"
        );
        assert_eq!(fs::read_to_string(&rc).unwrap(), once);

        // A new path replaces the block; the backup stays the original.
        assert!(install(&rc, Path::new("/opt/agy-pocket")).unwrap());
        let twice = fs::read_to_string(&rc).unwrap();
        assert_eq!(twice.matches(BEGIN).count(), 1);
        assert!(twice.contains(r#"[ -x "/opt/agy-pocket" ]"#));
        assert_eq!(
            fs::read_to_string(&bak).unwrap(),
            "export FOO=1\nalias ll='ls -l'"
        );

        assert!(remove(&rc).unwrap());
        assert_eq!(
            fs::read_to_string(&rc).unwrap(),
            "export FOO=1\nalias ll='ls -l'\n"
        );
        assert!(!is_installed(&rc));
        assert!(!remove(&rc).unwrap(), "second remove changes nothing");
    }

    #[test]
    fn install_into_missing_file_and_middle_block() {
        let dir = tempfile::tempdir().unwrap();
        let rc = dir.path().join(".zshrc");
        assert!(install(&rc, Path::new("/x/agy-pocket")).unwrap());
        assert!(fs::read_to_string(&rc).unwrap().starts_with(BEGIN));
        assert!(!backup_path(&rc).exists(), "nothing to back up");
        assert!(!remove(&dir.path().join("missing")).unwrap());

        let rc2 = dir.path().join("two");
        fs::write(&rc2, format!("a\n{}b\n", block(Path::new("/old")))).unwrap();
        assert!(remove(&rc2).unwrap());
        assert_eq!(fs::read_to_string(&rc2).unwrap(), "a\nb\n");
    }

    /// The installed function, run by a real zsh: it calls the binary inside
    /// the app bundle, passes arguments unchanged, and runs the real agy
    /// once the bundle is gone.
    #[cfg(target_os = "macos")]
    #[test]
    fn the_function_runs_the_bundle_binary_and_falls_back_to_agy() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let script = |path: &Path, tag: &str| {
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(
                path,
                format!("#!/bin/sh\necho {tag}\nprintf '%s\\n' \"$@\"\n"),
            )
            .unwrap();
            fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
        };
        let exe = dir
            .path()
            .join("Applications/agy-pocket.app/Contents/MacOS/agy-pocket");
        script(&exe, "wrapper");
        script(&dir.path().join("bin/agy"), "real agy");
        let rc = dir.path().join(".zshrc");
        assert!(install(&rc, &exe).unwrap());
        assert!(is_installed_for(&rc, &exe));
        assert!(!is_installed_for(&rc, Path::new("/opt/other/agy-pocket")));
        let run = || {
            let out = std::process::Command::new("/bin/zsh")
                // -f: no startup files, so the real ~/.zshrc is never read.
                .args(["-f", "-c", "source \"$RC\" && agy one 'two three' --flag"])
                .env_clear()
                .env("HOME", dir.path())
                .env("RC", &rc)
                .env(
                    "PATH",
                    format!("{}:/usr/bin:/bin", dir.path().join("bin").display()),
                )
                .output()
                .unwrap();
            assert!(out.status.success(), "{out:?}");
            String::from_utf8(out.stdout).unwrap()
        };
        assert_eq!(run(), "wrapper\nrun\n--\none\ntwo three\n--flag\n");
        fs::remove_file(&exe).unwrap();
        assert_eq!(run(), "real agy\none\ntwo three\n--flag\n");
    }

    #[test]
    fn quoting() {
        assert_eq!(quote(r#"/a "b"/$c`d\e"#), r#""/a \"b\"/\$c\`d\\e""#);
    }
}

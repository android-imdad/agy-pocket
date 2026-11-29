//! The environment agy gets: exactly the one agy-pocket was started with.
//!
//! On macOS, the process environment changes before `main` runs:
//!
//! - CoreFoundation, which the menu-bar code links, sets
//!   `__CF_USER_TEXT_ENCODING` when it is missing or names another user;
//! - under the hardened runtime (the signed release app), dyld removes every
//!   `DYLD_*` variable.
//!
//! So agy-pocket's `environ` is not quite what the shell passed, and agy must
//! get what the shell passed.
//!
//! The kernel keeps the strings `exec` passed (`sysctl KERN_PROCARGS2`); the
//! environment's original pointer array, which follows `argv` on the stack,
//! gives the count and names to check them against. The child's `environ` is
//! set to those strings between `fork` and `exec` (or just before `exec`).

use std::ffi::{CString, OsStr};
use std::os::raw::c_char;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::process::CommandExt;
use std::process::Command;
use std::sync::Arc;

/// The exec-time environment as C strings, with a NULL-terminated pointer
/// array ready to install as `environ`.
pub struct ExecEnv {
    strings: Vec<CString>,
    ptrs: Vec<*const c_char>,
}

// SAFETY: the pointers point into `strings`, which is owned and never changed
// after construction; the struct is only read.
unsafe impl Send for ExecEnv {}
// SAFETY: as above.
unsafe impl Sync for ExecEnv {}

impl ExecEnv {
    fn new(entries: Vec<Vec<u8>>) -> Option<ExecEnv> {
        let strings: Vec<CString> = entries
            .into_iter()
            .map(CString::new)
            .collect::<Result<_, _>>()
            .ok()?;
        let mut ptrs: Vec<*const c_char> = strings.iter().map(|s| s.as_ptr()).collect();
        ptrs.push(std::ptr::null());
        Some(ExecEnv { strings, ptrs })
    }

    /// The `KEY=value` strings, in exec order.
    pub fn entries(&self) -> impl Iterator<Item = &[u8]> {
        self.strings.iter().map(|s| s.as_bytes())
    }

    /// A variable's value, as the shell passed it.
    pub fn get(&self, key: &str) -> Option<&OsStr> {
        self.entries().find_map(|e| {
            let (k, v) = split(e)?;
            (k == key.as_bytes()).then(|| OsStr::from_bytes(v))
        })
    }

    /// Make `cmd` run with exactly this environment. `cmd`'s own environment
    /// must not be changed (no `env`, `env_remove`, `env_clear`), so that it
    /// execs with whatever `environ` holds.
    pub fn apply(self: &Arc<Self>, cmd: &mut Command) {
        let env = Arc::clone(self);
        // SAFETY: the closure only stores a pointer into `environ`, which is
        // async-signal-safe, and the array it points to lives as long as the
        // Arc the closure owns (until exec replaces the process image).
        unsafe {
            cmd.pre_exec(move || {
                *libc::_NSGetEnviron() = env.ptrs.as_ptr() as *mut *mut c_char;
                Ok(())
            });
        }
    }
}

/// `KEY=value` into key and value. The key may start with `=`.
fn split(entry: &[u8]) -> Option<(&[u8], &[u8])> {
    let at = entry.iter().skip(1).position(|&b| b == b'=')? + 1;
    Some((&entry[..at], &entry[at + 1..]))
}

fn key(entry: &[u8]) -> &[u8] {
    split(entry).map_or(entry, |(k, _)| k)
}

/// The environment strings in a `KERN_PROCARGS2` buffer: `argc`, the exec
/// path, NUL padding, `argc` argument strings, then the environment strings
/// up to the first empty one (the platform's own strings follow).
pub fn parse_procargs(buf: &[u8]) -> Option<Vec<Vec<u8>>> {
    let argc = i32::from_ne_bytes(buf.get(..4)?.try_into().ok()?);
    let mut rest = &buf[4..];
    let exec_end = rest.iter().position(|&b| b == 0)?;
    rest = &rest[exec_end..];
    let first = rest.iter().position(|&b| b != 0)?;
    rest = &rest[first..];
    let next = |rest: &mut &[u8]| -> Option<Vec<u8>> {
        let end = rest.iter().position(|&b| b == 0)?;
        let s = rest[..end].to_vec();
        *rest = &rest[end + 1..];
        Some(s)
    };
    for _ in 0..argc.max(0) {
        next(&mut rest)?;
    }
    let mut env = Vec::new();
    while let Some(s) = next(&mut rest) {
        if s.is_empty() {
            break;
        }
        env.push(s);
    }
    Some(env)
}

/// Pick the exec-time environment. The kernel's strings are exact; they are
/// used when they line up with the original pointer array. Otherwise the
/// pointer array is used: it is the exec-time list too, except a variable
/// CoreFoundation rewrote in place and `DYLD_*` variables dyld removed.
pub fn choose(procargs: Option<Vec<Vec<u8>>>, original: Vec<Vec<u8>>) -> Vec<Vec<u8>> {
    match procargs {
        Some(p) if lines_up(&p, &original) => p,
        _ => original,
    }
}

/// Same names in the same order, except that `original` may lack `DYLD_*`
/// entries (dyld removes them under the hardened runtime).
fn lines_up(procargs: &[Vec<u8>], original: &[Vec<u8>]) -> bool {
    let mut rest = original.iter().peekable();
    for p in procargs {
        if rest.peek().is_some_and(|o| key(o) == key(p)) {
            rest.next();
        } else if !key(p).starts_with(b"DYLD_") {
            return false;
        }
    }
    rest.next().is_none()
}

#[cfg(target_os = "macos")]
fn kernel_procargs() -> Option<Vec<Vec<u8>>> {
    // SAFETY: getpid has no preconditions.
    let mut mib = [libc::CTL_KERN, libc::KERN_PROCARGS2, unsafe {
        libc::getpid()
    }];
    let mut size: libc::size_t = 0;
    // SAFETY: a size query: no output buffer, mib is valid for 3 entries.
    let rc = unsafe {
        libc::sysctl(
            mib.as_mut_ptr(),
            3,
            std::ptr::null_mut(),
            &mut size,
            std::ptr::null_mut(),
            0,
        )
    };
    if rc != 0 || size == 0 {
        return None;
    }
    let mut buf = vec![0u8; size];
    // SAFETY: buf is valid for `size` bytes, which sysctl updates.
    let rc = unsafe {
        libc::sysctl(
            mib.as_mut_ptr(),
            3,
            buf.as_mut_ptr().cast(),
            &mut size,
            std::ptr::null_mut(),
            0,
        )
    };
    if rc != 0 {
        return None;
    }
    buf.truncate(size);
    parse_procargs(&buf)
}

/// The original environment pointer array: the one after `argv`'s NULL.
#[cfg(target_os = "macos")]
fn original_array() -> Option<Vec<Vec<u8>>> {
    // SAFETY: _NSGetArgv/_NSGetArgc point at the arguments main got, which
    // stay valid for the life of the process. The environment array follows
    // argv's terminating NULL and is itself NULL-terminated.
    unsafe {
        let argv = *libc::_NSGetArgv();
        let argc = *libc::_NSGetArgc();
        if argv.is_null() || argc < 0 || !(*argv.add(argc as usize)).is_null() {
            return None;
        }
        let mut envp = argv.add(argc as usize + 1) as *const *const c_char;
        let mut out = Vec::new();
        while !(*envp).is_null() {
            out.push(std::ffi::CStr::from_ptr(*envp).to_bytes().to_vec());
            envp = envp.add(1);
        }
        Some(out)
    }
}

/// The environment the shell started agy-pocket with, or None if it can't be
/// read (then agy inherits `environ`).
#[cfg(target_os = "macos")]
pub fn exec_env() -> Option<Arc<ExecEnv>> {
    let original = original_array()?;
    ExecEnv::new(choose(kernel_procargs(), original)).map(Arc::new)
}

#[cfg(not(target_os = "macos"))]
pub fn exec_env() -> Option<Arc<ExecEnv>> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn procargs(argv: &[&str], env: &[&str], pad: usize) -> Vec<u8> {
        let mut b = (argv.len() as i32).to_ne_bytes().to_vec();
        b.extend_from_slice(b"/usr/local/bin/agy-pocket\0");
        b.extend(std::iter::repeat_n(0u8, pad));
        for s in argv.iter().chain(env) {
            b.extend_from_slice(s.as_bytes());
            b.push(0);
        }
        b.extend([0u8; 37]);
        b.extend_from_slice(b"ptr_munge=\0\0\0executable_cdhash=abc\0");
        b
    }

    fn strs(v: &[Vec<u8>]) -> Vec<String> {
        v.iter()
            .map(|s| String::from_utf8_lossy(s).into_owned())
            .collect()
    }

    #[test]
    fn parses_the_kernel_layout() {
        let env = [
            "A=1",
            "WEIRD=a=b c\td",
            "__CF_USER_TEXT_ENCODING=0x0:0x8000100:0x0",
        ];
        for pad in [0, 3, 8] {
            let b = procargs(&["agy-pocket", "run", "", "--", "x y"], &env, pad);
            assert_eq!(strs(&parse_procargs(&b).unwrap()), env, "padding {pad}");
        }
        assert_eq!(
            parse_procargs(&procargs(&["agy-pocket"], &[], 2)).unwrap(),
            Vec::<Vec<u8>>::new()
        );
        assert!(parse_procargs(b"\x01\0").is_none());
        assert!(parse_procargs(&[]).is_none());
    }

    #[test]
    fn prefers_the_kernel_strings_when_they_line_up() {
        let kernel = vec![
            b"A=1".to_vec(),
            b"__CF_USER_TEXT_ENCODING=0x0:0x8000100:0x0".to_vec(),
        ];
        // CoreFoundation replaced the value in the original array.
        let array = vec![
            b"A=1".to_vec(),
            b"__CF_USER_TEXT_ENCODING=0x1F5:0x0:0x0".to_vec(),
        ];
        assert_eq!(choose(Some(kernel.clone()), array.clone()), kernel);
        // A mismatch (parsing went wrong, or dyld removed DYLD_* entries):
        // the array, which is what the process really got.
        let short = vec![b"A=1".to_vec()];
        assert_eq!(choose(Some(kernel.clone()), short.clone()), short);
        let renamed = vec![b"A=1".to_vec(), b"B=2".to_vec()];
        assert_eq!(choose(Some(kernel), renamed.clone()), renamed);
        assert_eq!(choose(None, array.clone()), array);
    }

    #[test]
    fn restores_what_dyld_removed() {
        let kernel = vec![
            b"DYLD_LIBRARY_PATH=/a".to_vec(),
            b"A=1".to_vec(),
            b"DYLD_FALLBACK_LIBRARY_PATH=/b".to_vec(),
            b"B=2".to_vec(),
        ];
        // The hardened runtime: dyld removed the DYLD_* entries.
        let pruned = vec![b"A=1".to_vec(), b"B=2".to_vec()];
        assert_eq!(choose(Some(kernel.clone()), pruned), kernel);
        // Not pruned (no hardened runtime): the same lists.
        assert_eq!(choose(Some(kernel.clone()), kernel.clone()), kernel);
        // Only DYLD_* entries may be missing.
        let missing_b = vec![b"A=1".to_vec()];
        assert_eq!(choose(Some(kernel.clone()), missing_b.clone()), missing_b);
        // An entry the kernel list does not have.
        let extra = vec![b"A=1".to_vec(), b"B=2".to_vec(), b"C=3".to_vec()];
        assert_eq!(choose(Some(kernel), extra.clone()), extra);
    }

    #[test]
    fn keys_and_values() {
        assert_eq!(split(b"A=b=c"), Some((&b"A"[..], &b"b=c"[..])));
        assert_eq!(split(b"=C:=x"), Some((&b"=C:"[..], &b"x"[..])));
        assert_eq!(split(b"novalue"), None);
        let e = ExecEnv::new(vec![b"A=1".to_vec(), b"B=".to_vec()]).unwrap();
        assert_eq!(e.get("A"), Some(OsStr::new("1")));
        assert_eq!(e.get("B"), Some(OsStr::new("")));
        assert_eq!(e.get("C"), None);
        assert_eq!(e.ptrs.len(), 3);
        assert!(e.ptrs[2].is_null());
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn reads_this_process() {
        let env = exec_env().expect("readable on macOS");
        // The test harness started this process with PATH set.
        assert!(env.get("PATH").is_some());
    }
}

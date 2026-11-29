//! The update check's decisions, without the network: version comparison,
//! the GitHub reply, and when to check. `agy_pocket::update_check` does the
//! one HTTPS request.
//!
//! The check is a GET of [`LATEST_PATH`] on [`API_HOST`]. GitHub's
//! `releases/latest` already leaves out drafts and prereleases; a reply that
//! is one anyway is ignored.

use std::cmp::Ordering;
use std::fmt;

use serde::Deserialize;

/// The only host the Mac helper connects out to.
pub const API_HOST: &str = "api.github.com";
/// The latest published, non-prerelease release of agy-pocket.
pub const LATEST_PATH: &str = "/repos/android-imdad/agy-pocket/releases/latest";
/// `https://` + [`API_HOST`] + [`LATEST_PATH`].
pub const LATEST_URL: &str =
    "https://api.github.com/repos/android-imdad/agy-pocket/releases/latest";
/// A release page must start with this, or the reply is not trusted.
pub const RELEASES_PAGE_PREFIX: &str = "https://github.com/android-imdad/agy-pocket/releases/";
/// Replies larger than this are an error.
pub const MAX_REPLY_BYTES: u64 = 2 << 20;

/// The first automatic check, this long after the app starts.
pub const FIRST_CHECK_DELAY_MS: u64 = 30_000;
/// Then one automatic check per this interval.
pub const CHECK_INTERVAL_MS: u64 = 24 * 60 * 60 * 1000;
/// After a failed check, the next one comes sooner.
pub const RETRY_AFTER_FAILURE_MS: u64 = 60 * 60 * 1000;
/// The scheduler looks at the wall clock at least this often, so a Mac that
/// slept past a due time checks soon after it wakes.
pub const MAX_WAIT_MS: u64 = 15 * 60 * 1000;

/// A semantic version: `MAJOR.MINOR.PATCH`, an optional pre-release
/// (`-rc.1`) and optional build metadata (`+abc`, ignored). A leading `v` is
/// accepted.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Version {
    pub major: u64,
    pub minor: u64,
    pub patch: u64,
    pub pre: Vec<String>,
}

impl Version {
    pub fn parse(text: &str) -> Option<Version> {
        let s = text.trim();
        let s = s.strip_prefix('v').unwrap_or(s);
        let s = s.split_once('+').map_or(s, |(v, _build)| v);
        let (core, pre) = match s.split_once('-') {
            Some((core, pre)) => (core, Some(pre)),
            None => (s, None),
        };
        let mut nums = core.split('.');
        let mut num = || -> Option<u64> {
            let n = nums.next()?;
            if n.is_empty() || !n.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            n.parse().ok()
        };
        let (major, minor, patch) = (num()?, num()?, num()?);
        if nums.next().is_some() {
            return None;
        }
        let pre = match pre {
            None => Vec::new(),
            Some(p) => {
                let ids: Vec<String> = p.split('.').map(String::from).collect();
                let valid = |id: &String| {
                    !id.is_empty() && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
                };
                if !ids.iter().all(valid) {
                    return None;
                }
                ids
            }
        };
        Some(Version {
            major,
            minor,
            patch,
            pre,
        })
    }

    /// The version of this build of agy-pocket.
    pub fn current() -> Version {
        Version::parse(env!("CARGO_PKG_VERSION")).expect("the crate version is semver")
    }
}

impl fmt::Display for Version {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}.{}.{}", self.major, self.minor, self.patch)?;
        if !self.pre.is_empty() {
            write!(f, "-{}", self.pre.join("."))?;
        }
        Ok(())
    }
}

fn cmp_pre_id(a: &str, b: &str) -> Ordering {
    let numeric = |s: &str| s.bytes().all(|c| c.is_ascii_digit());
    match (numeric(a), numeric(b)) {
        // Compare digit strings by value, without overflowing on long ones.
        (true, true) => {
            let (a, b) = (a.trim_start_matches('0'), b.trim_start_matches('0'));
            a.len().cmp(&b.len()).then_with(|| a.cmp(b))
        }
        (true, false) => Ordering::Less,
        (false, true) => Ordering::Greater,
        (false, false) => a.cmp(b),
    }
}

/// Semantic Versioning 2.0.0 precedence: a pre-release sorts before its
/// release, and pre-release identifiers compare one by one.
impl Ord for Version {
    fn cmp(&self, other: &Self) -> Ordering {
        (self.major, self.minor, self.patch)
            .cmp(&(other.major, other.minor, other.patch))
            .then_with(|| match (self.pre.is_empty(), other.pre.is_empty()) {
                (true, true) => Ordering::Equal,
                (true, false) => Ordering::Greater,
                (false, true) => Ordering::Less,
                (false, false) => {
                    for (a, b) in self.pre.iter().zip(&other.pre) {
                        let o = cmp_pre_id(a, b);
                        if o != Ordering::Equal {
                            return o;
                        }
                    }
                    self.pre.len().cmp(&other.pre.len())
                }
            })
    }
}

impl PartialOrd for Version {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// A published release.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Release {
    pub version: Version,
    /// The release page, under [`RELEASES_PAGE_PREFIX`].
    pub url: String,
}

/// What one check found.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CheckResult {
    /// The latest release is not newer than this build.
    UpToDate { latest: Version },
    /// A newer release exists.
    Available(Release),
    /// GitHub has no published release (404), or sent a draft or prerelease.
    NoRelease,
    /// The check did not work: network, HTTP status or an unexpected reply.
    Failed(String),
}

#[derive(Deserialize)]
struct GitHubRelease {
    tag_name: String,
    html_url: String,
    #[serde(default)]
    draft: bool,
    #[serde(default)]
    prerelease: bool,
}

/// Parse a `releases/latest` reply. `Ok(None)` for a draft or prerelease.
pub fn parse_release(body: &[u8]) -> Result<Option<Release>, String> {
    let r: GitHubRelease =
        serde_json::from_slice(body).map_err(|e| format!("unexpected reply from GitHub: {e}"))?;
    if r.draft || r.prerelease {
        return Ok(None);
    }
    let version = Version::parse(&r.tag_name)
        .ok_or_else(|| format!("the release tag {:?} is not a version", r.tag_name))?;
    if !is_release_page(&r.html_url) {
        return Err(format!("unexpected release page {:?}", r.html_url));
    }
    Ok(Some(Release {
        version,
        url: r.html_url,
    }))
}

/// Only an agy-pocket release page on github.com is ever opened.
pub fn is_release_page(url: &str) -> bool {
    url.len() > RELEASES_PAGE_PREFIX.len()
        && url.len() <= 512
        && url.starts_with(RELEASES_PAGE_PREFIX)
        && url
            .bytes()
            .all(|b| b.is_ascii_graphic() && !matches!(b, b'"' | b'\'' | b'\\' | b'<' | b'>'))
}

/// Turn an HTTP status and body into a result for the running `current`
/// version.
pub fn evaluate(current: &Version, status: u16, body: &[u8]) -> CheckResult {
    match status {
        200 => match parse_release(body) {
            Ok(Some(r)) if r.version > *current => CheckResult::Available(r),
            Ok(Some(r)) => CheckResult::UpToDate { latest: r.version },
            Ok(None) => CheckResult::NoRelease,
            Err(e) => CheckResult::Failed(e),
        },
        404 => CheckResult::NoRelease,
        s => CheckResult::Failed(format!("GitHub answered HTTP {s}")),
    }
}

/// The menu item for a newer release.
pub fn available_label(r: &Release) -> String {
    format!("Update available: v{}…", r.version)
}

/// Title and text of the "Check for updates now" report.
pub fn report(current: &Version, result: &CheckResult) -> (String, String) {
    match result {
        CheckResult::UpToDate { latest } if latest == current => (
            "agy-pocket is up to date".into(),
            format!("Version {current} is the latest release."),
        ),
        CheckResult::UpToDate { latest } => (
            "agy-pocket is up to date".into(),
            format!("You have version {current}. The latest release is {latest}."),
        ),
        CheckResult::Available(r) => (
            format!("agy-pocket {} is available", r.version),
            format!("You have version {current}. The release page has the download."),
        ),
        CheckResult::NoRelease => (
            "Couldn't check for updates".into(),
            "GitHub has no published release of agy-pocket.".into(),
        ),
        CheckResult::Failed(why) => ("Couldn't check for updates".into(), format!("{why}.")),
    }
}

/// What the automatic checker should do next.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Poll {
    CheckNow,
    /// Look again after this many milliseconds.
    Wait(u64),
}

/// When automatic checks happen: [`FIRST_CHECK_DELAY_MS`] after launch,
/// then every [`CHECK_INTERVAL_MS`], or [`RETRY_AFTER_FAILURE_MS`] after a
/// failure. Times are wall-clock milliseconds, which keep running while the
/// Mac sleeps.
#[derive(Debug, Clone)]
pub struct Schedule {
    next_due_ms: u64,
}

impl Schedule {
    pub fn new(launched_ms: u64) -> Schedule {
        Schedule {
            next_due_ms: launched_ms.saturating_add(FIRST_CHECK_DELAY_MS),
        }
    }

    pub fn poll(&mut self, auto: bool, now_ms: u64) -> Poll {
        // A clock set back must not postpone the next check by more than
        // one interval.
        let latest = now_ms.saturating_add(CHECK_INTERVAL_MS);
        if self.next_due_ms > latest {
            self.next_due_ms = latest;
        }
        if !auto {
            return Poll::Wait(MAX_WAIT_MS);
        }
        if now_ms >= self.next_due_ms {
            Poll::CheckNow
        } else {
            Poll::Wait((self.next_due_ms - now_ms).min(MAX_WAIT_MS))
        }
    }

    /// Record a finished check, automatic or not.
    pub fn checked(&mut self, now_ms: u64, result: &CheckResult) {
        let wait = match result {
            CheckResult::Failed(_) => RETRY_AFTER_FAILURE_MS,
            _ => CHECK_INTERVAL_MS,
        };
        self.next_due_ms = now_ms.saturating_add(wait);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(s: &str) -> Version {
        Version::parse(s).unwrap_or_else(|| panic!("{s} parses"))
    }

    fn release_json(tag: &str, url: &str, draft: bool, prerelease: bool) -> Vec<u8> {
        serde_json::json!({
            "url": "https://api.github.com/repos/android-imdad/agy-pocket/releases/1",
            "html_url": url,
            "id": 1,
            "tag_name": tag,
            "name": "agy-pocket",
            "draft": draft,
            "prerelease": prerelease,
            "assets": [],
            "body": "notes"
        })
        .to_string()
        .into_bytes()
    }

    const PAGE: &str = "https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0";

    #[test]
    fn versions_parse() {
        assert_eq!(
            v("v1.2.3"),
            Version {
                major: 1,
                minor: 2,
                patch: 3,
                pre: vec![]
            }
        );
        assert_eq!(v("0.1.0-rc.1").pre, ["rc", "1"]);
        assert_eq!(v("1.0.0+build.5"), v("1.0.0"));
        assert_eq!(v(" v2.0.0-beta.2+x ").to_string(), "2.0.0-beta.2");
        for bad in [
            "",
            "v",
            "1",
            "1.2",
            "1.2.3.4",
            "1.2.x",
            "1..3",
            "-1.2.3",
            "1.2.3-",
            "1.2.3-a..b",
            "1.2.3-a_b",
            "vv1.2.3",
            "1.2.3 4",
        ] {
            assert!(Version::parse(bad).is_none(), "{bad:?}");
        }
    }

    #[test]
    fn the_crate_version_parses() {
        assert_eq!(Version::current().to_string(), env!("CARGO_PKG_VERSION"));
    }

    #[test]
    fn the_url_is_the_host_and_path() {
        assert_eq!(LATEST_URL, format!("https://{API_HOST}{LATEST_PATH}"));
        assert!(!LATEST_URL.contains('?') && !LATEST_URL.contains('#'));
    }

    #[test]
    fn semver_precedence() {
        // The example chain from semver.org, section 11.
        let chain = [
            "1.0.0-alpha",
            "1.0.0-alpha.1",
            "1.0.0-alpha.beta",
            "1.0.0-beta",
            "1.0.0-beta.2",
            "1.0.0-beta.11",
            "1.0.0-rc.1",
            "1.0.0",
            "1.0.1",
            "1.1.0",
            "1.10.0",
            "2.0.0",
        ];
        for pair in chain.windows(2) {
            assert!(v(pair[0]) < v(pair[1]), "{} < {}", pair[0], pair[1]);
            assert!(v(pair[1]) > v(pair[0]));
        }
        assert_eq!(v("0.9.0").cmp(&v("v0.9.0")), Ordering::Equal);
        assert!(v("0.10.0") > v("0.9.99"));
        assert!(v("1.0.0-rc.99999999999999999999") > v("1.0.0-rc.9"));
    }

    #[test]
    fn newer_release_is_available() {
        let r = evaluate(
            &v("0.1.0"),
            200,
            &release_json("v0.2.0", PAGE, false, false),
        );
        assert_eq!(
            r,
            CheckResult::Available(Release {
                version: v("0.2.0"),
                url: PAGE.into()
            })
        );
        // A release candidate build is older than its release.
        assert!(matches!(
            evaluate(
                &v("0.2.0-rc.1"),
                200,
                &release_json("v0.2.0", PAGE, false, false)
            ),
            CheckResult::Available(_)
        ));
    }

    #[test]
    fn same_or_older_release_is_up_to_date() {
        for tag in ["v0.2.0", "v0.1.9", "0.2.0-rc.1"] {
            assert_eq!(
                evaluate(&v("0.2.0"), 200, &release_json(tag, PAGE, false, false)),
                CheckResult::UpToDate { latest: v(tag) },
                "{tag}"
            );
        }
    }

    #[test]
    fn drafts_prereleases_and_404_are_no_release() {
        let current = v("0.1.0");
        assert_eq!(
            evaluate(&current, 200, &release_json("v9.0.0", PAGE, true, false)),
            CheckResult::NoRelease
        );
        assert_eq!(
            evaluate(
                &current,
                200,
                &release_json("v9.0.0-rc.1", PAGE, false, true)
            ),
            CheckResult::NoRelease
        );
        assert_eq!(
            evaluate(&current, 404, br#"{"message":"Not Found"}"#),
            CheckResult::NoRelease
        );
    }

    #[test]
    fn bad_replies_fail() {
        let current = v("0.1.0");
        for (status, body) in [
            (200, b"not json".to_vec()),
            (200, br#"{"tag_name":"v1.0.0"}"#.to_vec()),
            (200, release_json("latest", PAGE, false, false)),
            (403, br#"{"message":"API rate limit exceeded"}"#.to_vec()),
            (500, Vec::new()),
            (301, Vec::new()),
        ] {
            assert!(
                matches!(evaluate(&current, status, &body), CheckResult::Failed(_)),
                "{status} {}",
                String::from_utf8_lossy(&body)
            );
        }
    }

    #[test]
    fn only_agy_pocket_release_pages_are_accepted() {
        assert!(is_release_page(PAGE));
        assert!(is_release_page(
            "https://github.com/android-imdad/agy-pocket/releases/tag/v1.0.0-rc.1"
        ));
        for bad in [
            "http://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0",
            "https://github.com/android-imdad/agy-pocket/releases/",
            "https://github.com/someone-else/agy-pocket/releases/tag/v0.2.0",
            "https://github.com.evil.example/android-imdad/agy-pocket/releases/x",
            "https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0 --args",
            "https://github.com/android-imdad/agy-pocket/releases/tag/\"x\"",
            "file:///etc/passwd",
            "javascript:alert(1)",
        ] {
            assert!(!is_release_page(bad), "{bad}");
            let body = release_json("v0.2.0", bad, false, false);
            assert!(
                matches!(evaluate(&v("0.1.0"), 200, &body), CheckResult::Failed(_)),
                "{bad}"
            );
        }
        let long = format!("{RELEASES_PAGE_PREFIX}{}", "a".repeat(600));
        assert!(!is_release_page(&long));
    }

    #[test]
    fn labels_and_reports() {
        let r = Release {
            version: v("0.2.0"),
            url: PAGE.into(),
        };
        assert_eq!(available_label(&r), "Update available: v0.2.0…");
        let current = v("0.1.0");
        assert_eq!(
            report(&current, &CheckResult::Available(r)).0,
            "agy-pocket 0.2.0 is available"
        );
        assert_eq!(
            report(&current, &CheckResult::UpToDate { latest: v("0.1.0") }),
            (
                "agy-pocket is up to date".to_string(),
                "Version 0.1.0 is the latest release.".to_string()
            )
        );
        assert_eq!(
            report(&current, &CheckResult::NoRelease).0,
            "Couldn't check for updates"
        );
        let (title, text) = report(&current, &CheckResult::Failed("timed out".into()));
        assert_eq!(title, "Couldn't check for updates");
        assert_eq!(text, "timed out.");
    }

    #[test]
    fn schedule_first_check_then_daily() {
        let t0 = 1_800_000_000_000u64;
        let mut s = Schedule::new(t0);
        assert_eq!(s.poll(true, t0), Poll::Wait(FIRST_CHECK_DELAY_MS));
        assert_eq!(s.poll(true, t0 + FIRST_CHECK_DELAY_MS - 1), Poll::Wait(1));
        assert_eq!(s.poll(true, t0 + FIRST_CHECK_DELAY_MS), Poll::CheckNow);
        let t1 = t0 + FIRST_CHECK_DELAY_MS;
        s.checked(t1, &CheckResult::NoRelease);
        assert_eq!(s.poll(true, t1), Poll::Wait(MAX_WAIT_MS));
        assert_eq!(s.poll(true, t1 + CHECK_INTERVAL_MS - 5), Poll::Wait(5));
        assert_eq!(s.poll(true, t1 + CHECK_INTERVAL_MS), Poll::CheckNow);
        // Woken from sleep well past the due time: check at once.
        assert_eq!(s.poll(true, t1 + 3 * CHECK_INTERVAL_MS), Poll::CheckNow);
    }

    #[test]
    fn schedule_retries_sooner_after_a_failure() {
        let t0 = 1_800_000_000_000u64;
        let mut s = Schedule::new(t0);
        s.checked(t0, &CheckResult::Failed("offline".into()));
        assert_eq!(s.poll(true, t0 + RETRY_AFTER_FAILURE_MS - 1), Poll::Wait(1));
        assert_eq!(s.poll(true, t0 + RETRY_AFTER_FAILURE_MS), Poll::CheckNow);
        s.checked(t0, &CheckResult::UpToDate { latest: v("0.1.0") });
        assert_eq!(
            s.poll(true, t0 + RETRY_AFTER_FAILURE_MS),
            Poll::Wait(MAX_WAIT_MS)
        );
    }

    #[test]
    fn schedule_off_and_clock_changes() {
        let t0 = 1_800_000_000_000u64;
        let mut s = Schedule::new(t0);
        // Off: never checks, keeps looking.
        assert_eq!(
            s.poll(false, t0 + 10 * CHECK_INTERVAL_MS),
            Poll::Wait(MAX_WAIT_MS)
        );
        // Turned on later, long past due: checks at the next look.
        assert_eq!(s.poll(true, t0 + 10 * CHECK_INTERVAL_MS), Poll::CheckNow);
        // The clock goes back a week after a check: still within one interval.
        let t1 = t0 + 10 * CHECK_INTERVAL_MS;
        s.checked(t1, &CheckResult::NoRelease);
        let back = t1 - 7 * CHECK_INTERVAL_MS;
        assert_eq!(s.poll(true, back), Poll::Wait(MAX_WAIT_MS));
        assert_eq!(s.poll(true, back + CHECK_INTERVAL_MS), Poll::CheckNow);
    }
}

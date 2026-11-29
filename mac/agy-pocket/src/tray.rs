//! `agy-pocket app`: the daemon plus a menu-bar item (no Dock icon).

use std::collections::HashMap;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::Arc;

use agy_pocket_core::protocol::SessionState;
use agy_pocket_core::shell;
use tao::dpi::LogicalSize;
use tao::event::{Event, StartCause, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tao::platform::macos::{ActivationPolicy, EventLoopExtMacOS};
use tao::window::{Window, WindowBuilder};
use tray_icon::menu::{Menu, MenuEvent, MenuId, MenuItem, PredefinedMenuItem, Submenu};
use tray_icon::{Icon, TrayIcon, TrayIconBuilder};
use wry::{WebView, WebViewBuilder};

use crate::daemon::{self, Handle, Options};

#[derive(Debug)]
enum UserEvent {
    Refresh,
    Menu(MenuId),
    CopyPayload,
}

#[derive(Default)]
struct MenuIds {
    pair: Option<MenuId>,
    install: Option<MenuId>,
    remove: Option<MenuId>,
    quit: Option<MenuId>,
    revoke: HashMap<MenuId, String>,
}

fn zshrc() -> PathBuf {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_default();
    home.join(".zshrc")
}

fn state_label(s: SessionState) -> &'static str {
    match s {
        SessionState::Starting => "starting",
        SessionState::Idle => "idle",
        SessionState::Working => "working",
        SessionState::Card => "needs input",
        SessionState::Interrupted => "interrupted",
        SessionState::ExitPending => "exiting",
        SessionState::Unknown => "running",
    }
}

/// An 18x18 template icon: a phone outline with a dot.
fn icon() -> Icon {
    let (w, h) = (18u32, 18u32);
    let mut rgba = vec![0u8; (w * h * 4) as usize];
    let mut put = |x: u32, y: u32| {
        let i = ((y * w + x) * 4) as usize;
        rgba[i..i + 4].copy_from_slice(&[0, 0, 0, 255]);
    };
    for y in 1..17 {
        for x in 4..14 {
            let edge = y == 1 || y == 16 || x == 4 || x == 13;
            let corner = (y == 1 || y == 16) && (x == 4 || x == 13);
            if edge && !corner {
                put(x, y);
            }
        }
    }
    for (x, y) in [(8, 14), (9, 14), (8, 13), (9, 13)] {
        put(x, y);
    }
    Icon::from_rgba(rgba, w, h).expect("valid icon")
}

fn build_menu(handle: &Handle, ids: &mut MenuIds) -> Menu {
    *ids = MenuIds::default();
    let menu = Menu::new();
    let sessions = handle.sessions();
    let devices = handle.devices();
    let connected = devices.iter().filter(|d| d.connected).count();
    let status = format!(
        "agy-pocket · port {} · {} of {} phone{} connected",
        handle.port(),
        connected,
        devices.len(),
        if devices.len() == 1 { "" } else { "s" }
    );
    let _ = menu.append(&MenuItem::new(status, false, None));
    let _ = menu.append(&PredefinedMenuItem::separator());

    let sess = Submenu::new(format!("Sessions ({})", sessions.len()), true);
    if sessions.is_empty() {
        let _ = sess.append(&MenuItem::new("No agy sessions running", false, None));
    }
    for s in &sessions {
        let _ = sess.append(&MenuItem::new(
            format!("{} · {}", s.project, state_label(s.state)),
            false,
            None,
        ));
    }
    let _ = menu.append(&sess);

    let pair = MenuItem::new("Pair new phone…", true, None);
    ids.pair = Some(pair.id().clone());
    let _ = menu.append(&pair);

    let phones = Submenu::new("Paired phones", true);
    if devices.is_empty() {
        let _ = phones.append(&MenuItem::new("No paired phones", false, None));
    }
    for d in &devices {
        let item = MenuItem::new(
            format!(
                "Revoke {} ({})",
                d.name,
                if d.connected { "connected" } else { "offline" }
            ),
            true,
            None,
        );
        ids.revoke.insert(item.id().clone(), d.device_id.clone());
        let _ = phones.append(&item);
    }
    let _ = menu.append(&phones);
    let _ = menu.append(&PredefinedMenuItem::separator());

    let installed = shell::is_installed(&zshrc());
    let install = MenuItem::new("Install shell integration", !installed, None);
    let remove = MenuItem::new("Remove shell integration", installed, None);
    ids.install = Some(install.id().clone());
    ids.remove = Some(remove.id().clone());
    let _ = menu.append(&install);
    let _ = menu.append(&remove);
    let _ = menu.append(&PredefinedMenuItem::separator());

    let quit = MenuItem::new("Quit agy-pocket", true, None);
    ids.quit = Some(quit.id().clone());
    let _ = menu.append(&quit);
    menu
}

fn html_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

fn pair_html(uri: &str, expires_at: u64) -> String {
    let svg = qrcode::QrCode::new(uri.as_bytes())
        .map(|c| {
            c.render::<qrcode::render::svg::Color<'_>>()
                .min_dimensions(280, 280)
                .build()
        })
        .unwrap_or_default();
    format!(
        r#"<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data:">
<style>
body {{ font: 14px -apple-system, sans-serif; margin: 20px; text-align: center; background: #fff; color: #111; }}
@media (prefers-color-scheme: dark) {{ body {{ background: #1f1f1f; color: #eee; }} }}
.qr {{ display: inline-block; background: #fff; padding: 12px; border-radius: 8px; }}
textarea {{ width: 100%; height: 84px; font: 11px ui-monospace, monospace; box-sizing: border-box; }}
button {{ margin-top: 8px; font-size: 13px; }}
</style></head><body>
<h2>Pair a phone</h2>
<p>In the agy-pocket app on your phone, tap Pair and scan this code.<br>Your phone must be on the same Wi-Fi as this Mac, or on the same Tailscale network.</p>
<div class="qr" id="qr">{svg}</div>
<p id="left"></p>
<p>No camera? Paste this into the app instead:</p>
<textarea readonly onclick="this.select()">{uri}</textarea>
<button onclick="window.ipc.postMessage('copy')">Copy</button>
<script>
const expires = {expires_at};
function tick() {{
  const s = Math.max(0, Math.round((expires - Date.now()) / 1000));
  const el = document.getElementById('left');
  if (s > 0) {{
    el.textContent = 'Expires in ' + Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0');
  }} else {{
    el.textContent = 'This code has expired. Choose "Pair new phone…" again.';
    document.getElementById('qr').style.opacity = 0.15;
  }}
}}
tick(); setInterval(tick, 1000);
</script></body></html>"#,
        uri = html_escape(uri),
    )
}

fn copy_to_clipboard(text: &str) {
    use std::io::Write;
    if let Ok(mut child) = Command::new("/usr/bin/pbcopy")
        .stdin(Stdio::piped())
        .spawn()
    {
        if let Some(mut stdin) = child.stdin.take() {
            let _ = stdin.write_all(text.as_bytes());
        }
        let _ = child.wait();
    }
}

struct PairWindow {
    window: Window,
    _webview: WebView,
    uri: String,
}

/// Run the menu-bar app. Only returns on a startup error.
pub fn run_app(dir: PathBuf) -> i32 {
    let rt = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            eprintln!("agy-pocket: {e}");
            return 1;
        }
    };
    let handle = match rt.block_on(daemon::start(Options::new(dir))) {
        Ok(h) => h,
        Err(e) => {
            eprintln!("agy-pocket: {e}");
            return 1;
        }
    };

    let mut event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    event_loop.set_activation_policy(ActivationPolicy::Accessory);
    let proxy = event_loop.create_proxy();
    {
        let proxy = proxy.clone();
        handle.set_on_change(move || {
            let _ = proxy.send_event(UserEvent::Refresh);
        });
    }
    {
        let proxy = proxy.clone();
        MenuEvent::set_event_handler(Some(Arc::new(move |e: MenuEvent| {
            let _ = proxy.send_event(UserEvent::Menu(e.id));
        })));
    }

    let mut tray: Option<TrayIcon> = None;
    let mut ids = MenuIds::default();
    let mut pair_window: Option<PairWindow> = None;

    event_loop.run(move |event, target, control_flow| {
        *control_flow = ControlFlow::Wait;
        let _keep_runtime = &rt;
        match event {
            Event::NewEvents(StartCause::Init) => {
                let menu = build_menu(&handle, &mut ids);
                tray = TrayIconBuilder::new()
                    .with_menu(Box::new(menu))
                    .with_icon_templated(icon())
                    .with_tooltip("agy-pocket")
                    .build()
                    .ok();
            }
            Event::UserEvent(UserEvent::Refresh) => {
                if let Some(t) = &tray {
                    t.set_menu(Some(Box::new(build_menu(&handle, &mut ids))));
                }
            }
            Event::UserEvent(UserEvent::CopyPayload) => {
                if let Some(w) = &pair_window {
                    copy_to_clipboard(&w.uri);
                }
            }
            Event::UserEvent(UserEvent::Menu(id)) => {
                if Some(&id) == ids.pair.as_ref() {
                    let (uri, expires_at) = handle.pair_payload();
                    let html = pair_html(&uri, expires_at);
                    if let Some(w) = &mut pair_window {
                        let _ = w._webview.load_html(&html);
                        w.uri = uri;
                        w.window.set_focus();
                    } else if let Ok(window) = WindowBuilder::new()
                        .with_title("Pair a phone")
                        .with_inner_size(LogicalSize::new(440.0, 640.0))
                        .build(target)
                    {
                        let proxy = proxy.clone();
                        let webview = WebViewBuilder::new()
                            .with_html(html)
                            .with_navigation_handler(|url| {
                                url == "about:blank" || url.starts_with("data:")
                            })
                            .with_ipc_handler(move |req| {
                                if req.body() == "copy" {
                                    let _ = proxy.send_event(UserEvent::CopyPayload);
                                }
                            })
                            .build(&window);
                        if let Ok(webview) = webview {
                            window.set_focus();
                            pair_window = Some(PairWindow {
                                window,
                                _webview: webview,
                                uri,
                            });
                        }
                    }
                } else if Some(&id) == ids.install.as_ref() {
                    if let Ok(exe) = std::env::current_exe().and_then(|p| p.canonicalize()) {
                        if let Err(e) = shell::install(&zshrc(), &exe) {
                            eprintln!("agy-pocket: install shell integration: {e}");
                        }
                    }
                    let _ = proxy.send_event(UserEvent::Refresh);
                } else if Some(&id) == ids.remove.as_ref() {
                    if let Err(e) = shell::remove(&zshrc()) {
                        eprintln!("agy-pocket: remove shell integration: {e}");
                    }
                    let _ = proxy.send_event(UserEvent::Refresh);
                } else if Some(&id) == ids.quit.as_ref() {
                    handle.shutdown();
                    tray = None;
                    *control_flow = ControlFlow::Exit;
                } else if let Some(device_id) = ids.revoke.get(&id).cloned() {
                    let _ = handle.revoke(&device_id);
                }
            }
            Event::WindowEvent {
                window_id,
                event: WindowEvent::CloseRequested,
                ..
            } if pair_window
                .as_ref()
                .is_some_and(|w| w.window.id() == window_id) =>
            {
                pair_window = None;
            }
            _ => {}
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pair_page_has_qr_escaped_payload_and_no_remote_content() {
        let uri = "agypocket://pair?v=1&name=A%20B&addrs=1.2.3.4%3A1&fp=x&t=y";
        let html = pair_html(uri, 1_795_000_000_000);
        assert!(html.contains("<svg"), "QR code rendered inline");
        assert!(html.contains("agypocket://pair?v=1&amp;name=A%20B&amp;addrs="));
        assert!(html.contains("default-src 'none'"));
        // The only URL is the SVG namespace; nothing is loaded from anywhere.
        assert!(!html.contains("src=") && !html.contains("href=") && !html.contains("https://"));
        assert!(html.contains("const expires = 1795000000000;"));
    }

    #[test]
    fn menu_icon_is_valid() {
        let _ = icon();
    }
}

use std::sync::Mutex;
use std::time::Duration;

use egui::{Align2, Color32, Rect, Sense, Stroke, Ui, pos2, vec2};

use crate::model::{Chip, Target};
use crate::theme::{self, icon};

use super::{Action, App, LibTab, NpTab, Page, widgets};

static SEARCH: Mutex<Option<String>> = Mutex::new(None);
static PROMPT: Mutex<Option<(egui::Id, String)>> = Mutex::new(None);

pub(super) fn take_search(app: &mut App) {
    if let Some(query) = SEARCH.lock().unwrap().take() {
        app.search_text = query.clone();
        app.go(Page::Search(query));
    }
    for link in crate::android::take_incoming_links() {
        open_shared_link(app, &link);
    }
}

fn open_shared_link(app: &mut App, text: &str) {
    // Extract the first URL from shared text (e.g. "Song Title https://music.youtube.com/watch?v=...")
    let url_str = text
        .split_whitespace()
        .find(|w| w.starts_with("https://") || w.starts_with("http://") || w.starts_with("aeri://") || w.starts_with("ytm-rs://"))
        .unwrap_or(text.trim());
    if let Some(link) = crate::link::parse(url_str) {
        app.actions.push(Action::OpenLink(link, false));
        return;
    }
    let Ok(url) = url::Url::parse(url_str) else { return };
    let host = url.host_str().unwrap_or("").to_ascii_lowercase();
    if host.ends_with("youtube.com") || host == "youtu.be" {
        let mut list = None;
        let mut video = None;
        for (k, v) in url.query_pairs() {
            if k == "list" && !v.is_empty() {
                list = Some(v.into_owned());
            } else if k == "v" && !v.is_empty() {
                video = Some(v.into_owned());
            }
        }
        if host == "youtu.be" {
            let seg = url.path().trim_matches('/');
            if !seg.is_empty() {
                video = Some(seg.to_owned());
            }
        }
        if let Some(v) = video {
            app.search_text = v.clone();
            app.go(Page::Search(v));
        } else if let Some(id) = list {
            app.actions.push(Action::Open(Target::Playlist(id)));
        } else if let Some(chan) = url.path().strip_prefix("/channel/").map(|s| s.trim_matches('/')).filter(|s| !s.is_empty()) {
            app.actions.push(Action::Open(Target::Artist(chan.to_owned())));
        }
    }
}

pub(super) fn open_search(ctx: egui::Context, initial: String) {
    let light = theme::light();
    std::thread::spawn(move || {
        if let Ok(Some(query)) = crate::android::request_search(light, &initial, Duration::from_secs(600)) {
            let query = query.trim();
            if !query.is_empty() {
                *SEARCH.lock().unwrap() = Some(query.to_owned());
                crate::android::wake();
                ctx.request_repaint();
            }
        }
    });
}

/// Bridges an `egui::TextEdit` on Android to a native Android `EditText` dialog on tap,
/// so full IME (Gboard, autocorrect, swipe typing, Arabic/CJK, emoji, paste) works reliably.
/// Returns `true` if a completed value was applied on this frame.
pub(super) fn prompt_if_clicked(
    ui: &Ui,
    resp: &egui::Response,
    text: &mut String,
    title: &str,
    hint: &str,
    submit_label: &str,
) -> bool {
    let mut applied = false;
    {
        let mut slot = PROMPT.lock().unwrap();
        if slot.as_ref().is_some_and(|(id, _)| *id == resp.id) {
            if let Some((_, value)) = slot.take() {
                *text = value;
                applied = true;
            }
        }
    }
    if resp.clicked() {
        let id = resp.id;
        let title = title.to_owned();
        let hint = hint.to_owned();
        let initial = text.clone();
        let submit = submit_label.to_owned();
        let light = theme::light();
        let ctx = ui.ctx().clone();
        std::thread::spawn(move || {
            if let Ok(Some(value)) = crate::android::prompt_text(&title, &hint, &initial, &submit, light, Duration::from_secs(600)) {
                *PROMPT.lock().unwrap() = Some((id, value));
                crate::android::wake();
                ctx.request_repaint();
            }
        });
    }
    applied
}

pub(super) fn nav(app: &mut App, ui: &mut Ui) {
    let full = ui.max_rect();
    let tabs = [
        (icon::HOUSE, "Home", Page::Home),
        (icon::COMPASS, "Explore", Page::Explore),
        (icon::LIBRARY, "Library", Page::Library(LibTab::Playlists)),
        (icon::USERS, "Together", Page::Jam),
        (icon::SETTINGS, "Settings", Page::Settings),
    ];
    let width = full.width() / tabs.len() as f32;
    for (index, (glyph, label, page)) in tabs.into_iter().enumerate() {
        let left = full.left() + index as f32 * width;
        let slot = Rect::from_min_size(pos2(left, full.top()), vec2(width, full.height()));
        let selected = if page == Page::Settings {
            app.settings_open
        } else {
            !app.settings_open && (page == app.page || matches!((&page, &app.page), (Page::Library(_), Page::Library(_))))
        };
        let response = ui.interact(slot, ui.scope_id().with(label), Sense::click());
        let color = if selected { app.accent_color() } else { theme::text_dim() };
        if selected {
            ui.painter().rect_filled(slot.shrink2(vec2(3.0, 5.0)), 12.0, theme::with_alpha(color, 0.10));
        }
        widgets::icon_at(ui, pos2(slot.center().x, slot.top() + 19.0), glyph, 19.0, color);
        ui.painter().text(pos2(slot.center().x, slot.bottom() - 7.0), Align2::CENTER_BOTTOM,
            label, theme::regular(11.0), color);
        if response.clicked() {
            app.actions.push(Action::Go(page));
        }
    }
}

pub(super) fn top_bar(app: &mut App, ui: &mut Ui) {
    let size = vec2(ui.available_width(), 46.0);
    let (full, _) = ui.allocate_exact_size(size, Sense::hover());
    let back = Rect::from_min_size(full.min, vec2(40.0, full.height()));
    if button(ui, back, icon::CHEVRON_LEFT, "Back", false) {
        app.nav_back(ui.ctx());
    }
    if app.page == Page::Settings {
        return;
    }
    let field = Rect::from_min_max(pos2(back.right() + 4.0, full.top() + 2.0), pos2(full.right() - 12.0, full.bottom() - 2.0));
    ui.painter().rect_filled(field, 12.0, theme::glass(0.10));
    widgets::icon_at(ui, field.left_center() + vec2(19.0, 0.0), icon::SEARCH, 17.0, theme::text_dim());
    let label = if app.search_text.is_empty() { "Search music" } else { &app.search_text };
    widgets::text_at(ui, field.min + vec2(36.0, 12.0), label, theme::regular(14.0), theme::text_dim(), field.width() - 48.0);
    if ui.interact(field, ui.scope_id().with("native-search"), Sense::click()).clicked() {
        open_search(ui.ctx().clone(), app.search_text.clone());
    }
}

pub(super) fn home_header(app: &mut App, ui: &mut Ui) {
    let (row, _) = ui.allocate_exact_size(vec2(ui.available_width(), 50.0), Sense::hover());
    let logo = Rect::from_center_size(row.left_center() + vec2(13.0, 0.0), vec2(26.0, 26.0));
    let png = crate::appicon::get("official").png();
    egui::Image::from_bytes("bytes://mobile-music-logo.png", png).paint_at(ui, logo);
    ui.painter().text(logo.right_center() + vec2(5.0, 0.0), Align2::LEFT_CENTER,
        "Music", theme::bold(19.0), theme::text());

    let slot = |index: f32| Rect::from_center_size(row.right_center() - vec2((index + 0.5) * 44.0, 0.0), vec2(44.0, row.height()));
    let account = slot(0.0);
    let avatar = Rect::from_center_size(account.center(), vec2(25.0, 25.0));
    if let Some(url) = app.account_avatar.as_ref().filter(|_| app.logged_in) {
        widgets::paint_remote(ui, url, avatar, avatar.width() / 2.0,
            Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)), Color32::WHITE);
    } else {
        ui.painter().circle_filled(avatar.center(), avatar.width() / 2.0, theme::glass(0.12));
        if let Some(initial) = app.account_name.as_deref().filter(|_| app.logged_in).and_then(|name| name.chars().next()) {
            ui.painter().text(avatar.center(), Align2::CENTER_CENTER, initial, theme::semibold(14.0), theme::text());
        } else {
            widgets::icon_at(ui, avatar.center(), icon::USER, 16.0, theme::text());
        }
    }
    if widgets::named(ui.interact(account, ui.scope_id().with("home-account"), Sense::click()), "Account").clicked() {
        app.settings_tab = super::pages::SettingsTab::Account;
        app.settings_page = true;
        app.actions.push(Action::Go(Page::Settings));
    }

    if button(ui, slot(1.0), icon::SEARCH, "Search music", false) {
        open_search(ui.ctx().clone(), app.search_text.clone());
    }

    let releases = slot(2.0);
    let center = releases.center();
    let stroke = Stroke::new(1.7, theme::text());
    let outline = [(-8.0, 4.0), (-6.0, 1.0), (-6.0, -2.0), (-5.0, -6.0), (-2.5, -8.0),
        (2.5, -8.0), (5.0, -6.0), (6.0, -2.0), (6.0, 1.0), (8.0, 4.0), (-8.0, 4.0)];
    ui.painter().add(egui::Shape::line(outline.into_iter().map(|(x, y)| center + vec2(x, y)).collect(), stroke));
    ui.painter().line_segment([center + vec2(-2.0, 7.0), center + vec2(2.0, 7.0)], stroke);
    if widgets::named(ui.interact(releases, ui.scope_id().with("home-releases"), Sense::click()), "New releases").clicked() {
        app.actions.push(Action::Go(Page::NewReleases));
    }
}

pub(super) fn home_chips(ui: &mut Ui, chips: &[Chip], actions: &mut Vec<Action>) {
    use egui::scroll_area::{ScrollBarVisibility, ScrollSource, State};
    use super::touch_scroll;

    const GAP: f32 = 8.0;
    let font = theme::semibold(13.0);
    let widths: Vec<_> = chips.iter().map(|chip| {
        ui.painter().layout_no_wrap(chip.title.clone(), font.clone(), Color32::PLACEHOLDER).size().x + 24.0
    }).collect();
    let viewport = ui.available_width();
    let width = widths.iter().sum::<f32>() + GAP * chips.len().saturating_sub(1) as f32;
    let max_offset = (width - viewport).max(0.0);
    let salt = egui::Id::unique("mobile-home-chips");
    let id = ui.make_persistent_id(egui::IdSalt::new(salt));
    let mut area = egui::ScrollArea::horizontal().id_salt(salt)
        .scroll_source(ScrollSource::SCROLL_BAR | ScrollSource::MOUSE_WHEEL)
        .scroll_bar_visibility(ScrollBarVisibility::AlwaysHidden);
    if let Some(dx) = touch_scroll::take_delta(ui.ctx(), id) {
        let current = State::load(ui.ctx(), id).map_or(0.0, |state| state.clamped_offset().x);
        let raw = current - dx;
        let next = raw.clamp(0.0, max_offset);
        if (next - raw).abs() > 0.1 {
            touch_scroll::stop_coast(ui.ctx(), id);
        }
        area = area.horizontal_scroll_offset(next);
    }
    let out = area.show(ui, |ui| ui.horizontal(|ui| {
        ui.spacing_mut().item_spacing.x = GAP;
        for (chip, width) in chips.iter().zip(widths) {
            let (rect, response) = ui.allocate_exact_size(vec2(width, 34.0), Sense::click());
            let response = widgets::named(response, &chip.title);
            let (fill, text) = if chip.selected {
                (theme::text(), theme::on_text())
            } else {
                (theme::glass(if response.hovered() { 0.15 } else { 0.10 }), theme::text())
            };
            ui.painter().rect_filled(rect, 7.0, fill);
            let galley = widgets::galley(ui, &chip.title, font.clone(), text, width - 12.0);
            ui.painter().galley(rect.center() - galley.size() * 0.5, galley, text);
            if response.clicked() {
                actions.push(Action::HomeChip(if chip.selected { None } else { chip.params.clone() }));
            }
        }
    }));
    if width > out.inner_rect.width() + 0.5 {
        let row = out.inner_rect.with_max_y(out.inner_rect.top() + out.content_size.y);
        touch_scroll::register(ui, id, row);
    }
}

/// Paint the Android pull-to-refresh circular indicator near the top of `viewport`.
pub(super) fn draw_pull_indicator(ctx: &egui::Context, viewport: Rect, accent: Color32, pull: f32, spinning: bool, now: f64) {
    let threshold = super::touch_scroll::PULL_THRESHOLD;
    if pull <= 1.0 && !spinning {
        return;
    }
    if spinning {
        ctx.request_repaint();
    }
    let progress = if spinning { 1.0 } else { (pull / threshold).clamp(0.0, 1.0) };
    let y = if spinning {
        viewport.top() + 34.0
    } else {
        viewport.top() - 16.0 + (pull * 0.82).min(68.0)
    };
    let center = pos2(viewport.center().x, y);
    let r = 18.0;
    let alpha = if spinning { 1.0 } else { (pull / 24.0).clamp(0.0, 1.0) };
    let layer = egui::LayerId::new(egui::Order::Foreground, egui::Id::unique("pull-to-refresh"));
    let painter = ctx.layer_painter(layer).with_clip_rect(viewport);
    let bg = theme::with_alpha(theme::panel(0.96), alpha);
    painter.circle_filled(center, r, bg);
    painter.circle_stroke(center, r, Stroke::new(1.0, theme::with_alpha(theme::glass(0.18), alpha)));

    let ready = spinning || progress >= 1.0;
    let arc_color = theme::with_alpha(if ready { accent } else { theme::text() }, alpha);
    let arc_r = 8.5;
    let start = if spinning {
        (now as f32 * 5.2) % std::f32::consts::TAU
    } else {
        -std::f32::consts::FRAC_PI_2 + progress * 1.4
    };
    let sweep = if spinning {
        std::f32::consts::TAU * 0.72
    } else {
        (std::f32::consts::TAU * 0.76 * progress).max(0.35)
    };
    let steps = 20usize;
    let pts: Vec<egui::Pos2> = (0..=steps).map(|i| {
        let a = start + sweep * (i as f32 / steps as f32);
        center + vec2(a.cos(), a.sin()) * arc_r
    }).collect();
    painter.add(egui::Shape::line(pts, Stroke::new(2.2, arc_color)));
    // Small arrow head at the leading end while pulling.
    if !spinning {
        let end_a = start + sweep;
        let tip = center + vec2(end_a.cos(), end_a.sin()) * arc_r;
        let tangent = vec2(-end_a.sin(), end_a.cos());
        let outward = vec2(end_a.cos(), end_a.sin());
        let arrow = vec![
            tip + tangent * 2.8,
            tip - tangent * 1.8 + outward * 3.0,
            tip - tangent * 1.8 - outward * 3.0,
        ];
        painter.add(egui::Shape::convex_polygon(arrow, arc_color, Stroke::NONE));
    }
}

fn button(ui: &mut Ui, rect: Rect, glyph: char, name: &str, active: bool) -> bool {
    let response = widgets::named(ui.interact(rect, ui.scope_id().with(name), Sense::click()), name).on_hover_text(name);
    let color = if active { theme::text_dim() } else { theme::text() };
    widgets::icon_at(ui, rect.center(), glyph, 21.0, color);
    response.clicked()
}

pub(super) fn player(app: &mut App, ui: &mut Ui) {
    let full = ui.max_rect();
    let Some(track) = app.current().cloned() else { return };
    let start = full.left() + 8.0;
    let end = full.right() - 8.0;
    let audio = app.audio.status.clone();
    let total = audio.duration().map(|duration| duration.as_secs_f32())
        .or(track.duration.map(|seconds| seconds as f32)).unwrap_or_default();
    let pos = audio.position_smooth().as_secs_f32();
    let progress = Rect::from_min_max(pos2(start, full.top()), pos2(end, full.top() + 18.0));
    let response = ui.interact(progress, ui.scope_id().with("seek"), Sense::click_and_drag());
    let line_y = progress.top() + 5.0;
    let dragging = response.dragged();
    let bar_thickness = if dragging { 4.0 } else { 2.5 };
    ui.painter().hline(progress.x_range(), line_y, egui::Stroke::new(bar_thickness, theme::glass(0.20)));
    if total > 0.0 {
        let preview_frac = if dragging {
            response.interact_pointer_pos().map(|p| ((p.x - start) / (end - start).max(1.0)).clamp(0.0, 1.0))
        } else {
            None
        };
        let fraction = preview_frac.unwrap_or_else(|| (pos / total).clamp(0.0, 1.0));
        let until = egui::lerp(progress.x_range(), fraction);
        ui.painter().hline(start..=until, line_y, egui::Stroke::new(bar_thickness, app.accent_color()));
        if dragging {
            ui.painter().circle_filled(pos2(until, line_y), 5.0, app.accent_color());
        }
        if (response.clicked() || response.drag_stopped()) && let Some(point) = response.interact_pointer_pos() {
            let fraction = ((point.x - start) / (end - start).max(1.0)).clamp(0.0, 1.0);
            app.actions.push(Action::Seek(fraction * total));
        }
    }
    let row = Rect::from_min_max(pos2(start, progress.top() + 10.0), pos2(end, full.bottom()));
    let height = row.height();
    let art = Rect::from_center_size(pos2(start + 20.0, row.center().y), vec2(39.0, 39.0));
    widgets::paint_cover(ui, art, &track.thumbs, 6.0, 1.0);
    let width = if full.width() < 330.0 { 38.0 } else { 44.0 };
    let transport = row.right() - 4.0 * width;
    let title = pos2(art.right() + 9.0, row.center().y - 16.0);
    let title_width = (transport - title.x - 3.0).max(0.0);
    widgets::title_at(ui, title, &track.title, track.explicit, theme::bold(13.0), theme::text(), title_width);
    widgets::text_at(ui, title + vec2(0.0, 17.0), &track.artist_line(), theme::regular(11.0), theme::text_dim(), title_width);
    let song = Rect::from_min_max(row.min, pos2(transport, row.bottom()));
    let song_resp = ui.interact(song, ui.scope_id().with("mobile-now-playing"), Sense::click_and_drag());
    let swipe_up = song_resp.drag_stopped() && ui.input(|i| i.pointer.press_origin().zip(i.pointer.latest_pos()).is_some_and(|(a, b)| a.y - b.y > 28.0));
    if song_resp.clicked() || swipe_up {
        app.np_tab = NpTab::Art;
        app.actions.push(Action::OpenNowPlaying(true));
    }
    let slot = |index: u32| Rect::from_min_size(pos2(transport + index as f32 * width, row.top()), vec2(width, height));
    if button(ui, slot(0), icon::SKIP_BACK, "Previous", false) { app.prev(); }
    let play_slot = slot(1);
    if app.buffering {
        let spin_resp = widgets::named(ui.interact(play_slot, ui.scope_id().with("Buffering"), Sense::click()), "Pause");
        let a = ui.input(|i| i.time) as f32 * 6.0;
        ui.painter().add(egui::Shape::Path(egui::epaint::PathShape::line(
            (0..20)
                .map(|i| {
                    let t = a + i as f32 * 0.22;
                    play_slot.center() + vec2(t.cos(), t.sin()) * 9.0
                })
                .collect(),
            egui::epaint::PathStroke::new(2.5, app.accent_color()),
        )));
        ui.ctx().request_repaint_after(Duration::from_millis(33));
        if spin_resp.clicked() { app.toggle(); }
    } else {
        let (glyph, label) = if app.shows_pause_control() { (icon::PAUSE, "Pause") } else { (icon::PLAY, "Play") };
        if button(ui, play_slot, glyph, label, false) { app.toggle(); }
    }
    if button(ui, slot(2), icon::SKIP_FORWARD, "Next", false) { app.next(); }
    if button(ui, slot(3), icon::LIST_MUSIC, "Play queue", app.queue_open) {
        app.queue_open = !app.queue_open;
    }
}

pub(super) fn system_back(app: &mut App, ctx: &egui::Context) {
    if egui::Popup::is_any_open(ctx) {
        egui::Popup::close_all(ctx);
    } else if app.notes_dialog.take().is_some() || app.dialog.take().is_some() {
        // Dismiss the top dialog before navigating the underlying page.
    } else if app.fullscreen {
        app.set_fullscreen(ctx, false);
    } else if app.np_open {
        app.set_np_open(false);
    } else if app.settings_open {
        if app.settings_page {
            app.settings_page = false;
        } else {
            app.settings_open = false;
        }
    } else if app.queue_open {
        app.queue_open = false;
    } else if app.selection.on(&app.page) {
        app.selection.clear();
    } else if !app.back.is_empty() {
        app.nav_back(ctx);
    } else {
        crate::android::background_from_back();
    }
}

/// Full-bleed Picture-in-Picture rendering for Android PiP mode: shows the active
/// music video (or track artwork) cleanly inside the small PiP window with a hairline
/// progress indicator; Prev / Play-Pause / Next are provided by Android's native PiP RemoteActions.
pub(super) fn android_pip(app: &mut App, ui: &mut Ui) {
    let ctx = ui.ctx().clone();
    let r = ctx.viewport_rect();
    ui.painter().rect_filled(r, 0.0, Color32::BLACK);
    let track = app.current().cloned();
    let video = app.shown_video().cloned();
    let frame = video.as_ref().and_then(|t| super::nowplaying::video_frame(app, &ctx, t));
    match (&frame, &video, &track) {
        (Some(tex), _, _) => {
            let size = tex.size_vec2();
            let fit = size * (r.width() / size.x.max(1.0)).min(r.height() / size.y.max(1.0));
            egui::Image::from_texture((tex.id(), fit)).paint_at(ui, Rect::from_center_size(r.center(), fit));
        }
        (None, Some(v), _) => {
            let fit = vec2(16.0, 9.0) * (r.width() / 16.0).min(r.height() / 9.0);
            super::nowplaying::video_placeholder(ui, Rect::from_center_size(r.center(), fit), v, 0.0);
        }
        (None, None, Some(t)) => {
            let side = r.width().min(r.height());
            widgets::paint_cover(ui, Rect::from_center_size(r.center(), egui::Vec2::splat(side)), &t.thumbs, 0.0, 1.0);
        }
        (None, None, None) => {
            widgets::icon_at(ui, r.center(), icon::MUSIC, 28.0, theme::text_faint());
        }
    }
    if let Some(t) = &track {
        let total = app.audio.status.duration().map(|d| d.as_secs_f32())
            .or(t.duration.map(|s| s as f32)).unwrap_or_default();
        if total > 0.0 {
            let frac = (app.audio.status.position_smooth().as_secs_f32() / total).clamp(0.0, 1.0);
            let bar = Rect::from_min_max(pos2(r.left(), r.bottom() - 3.0), r.max);
            ui.painter().rect_filled(bar, 0.0, Color32::from_white_alpha(45));
            ui.painter().rect_filled(Rect::from_min_size(bar.min, vec2(bar.width() * frac, 3.0)), 0.0, app.accent_color());
        }
    }
    if app.playing() || app.buffering {
        ctx.request_repaint_after(Duration::from_millis(33));
    }
}

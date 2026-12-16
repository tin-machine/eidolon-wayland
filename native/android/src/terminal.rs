//! One interactive model per panel. Credentials and the SSH connection stay with the transport owner.
use eidolon_transport::pty::{Endpoint, Event, Failure, Pty, Size};
use serde_json::json;
use std::io::{self, Write};
use std::sync::{Arc, Mutex, OnceLock};
use wezterm_term::color::{ColorAttribute, ColorPalette, SrgbaTuple};
use wezterm_term::{
    Intensity, KeyCode, KeyModifiers, Terminal, TerminalConfiguration, TerminalSize, Underline,
};

#[derive(Debug)]
struct Config;
impl TerminalConfiguration for Config {
    fn color_palette(&self) -> ColorPalette {
        ColorPalette::default()
    }
    fn scrollback_size(&self) -> usize {
        1000
    }
}

#[derive(Default)]
struct Pending {
    bytes: Vec<u8>,
    overflow: bool,
}
#[derive(Clone, Default)]
struct Outbox(Arc<Mutex<Pending>>);
impl Write for Outbox {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let mut pending = self.0.lock().unwrap();
        if pending.overflow || bytes.len() > 65536 - pending.bytes.len() {
            pending.overflow = true;
            return Err(io::ErrorKind::WouldBlock.into());
        }
        pending.bytes.extend_from_slice(bytes);
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn dimensions(s: Size) -> TerminalSize {
    TerminalSize {
        rows: s.rows as usize,
        cols: s.cols as usize,
        pixel_width: s.width as usize,
        pixel_height: s.height as usize,
        dpi: 96,
    }
}
fn rgb(color: SrgbaTuple) -> u32 {
    let (r, g, b, _) = color.as_rgba_u8();
    u32::from_be_bytes([0, r, g, b])
}
fn frame_json(
    model: &Terminal,
    status: &str,
    images: &mut Vec<Arc<wezterm_term::image::ImageData>>,
) -> String {
    images.clear();
    let mut tiles = Vec::new();
    let screen = model.screen();
    let range = screen.phys_range(&(0..screen.physical_rows as i64));
    let palette = model.palette();
    let cursor = model.cursor_pos();
    let mut out = json!({"status":status, "cursor":(cursor.visibility==wezterm_surface::CursorVisibility::Visible)
             .then_some((cursor.x,cursor.y)), "cols":screen.physical_cols,"rows":screen.physical_rows}).to_string().into_bytes();
    out.pop();
    out.extend_from_slice(b",\"cells\":[");
    let start = out.len();
    screen.with_phys_lines(range, |lines| {
        for (y, line) in lines.iter().enumerate() {
            for cell in line.visible_cells() {
                let a = cell.attrs();
                if let Some(attached) = a.images() {
                    for tile in attached {
                        let image = tile.image_data();
                        let index = images
                            .iter()
                            .position(|i| Arc::ptr_eq(i, image))
                            .unwrap_or_else(|| {
                                images.push(image.clone());
                                images.len() - 1
                            });
                        let tl = tile.top_left();
                        let br = tile.bottom_right();
                        tiles.push((
                            index,
                            cell.cell_index(),
                            y,
                            *tl.x,
                            *tl.y,
                            *br.x,
                            *br.y,
                            tile.padding(),
                        ));
                    }
                }
                let fg = rgb(palette.resolve_fg(a.foreground()));
                let bg = rgb(palette.resolve_bg(a.background()));
                let (foreground, background) = if a.reverse() ^ model.get_reverse_video() {
                    (bg, Some(fg))
                } else {
                    (
                        fg,
                        (a.background() != ColorAttribute::Default).then_some(bg),
                    )
                };
                let text = if a.invisible() { " " } else { cell.str() };
                let flags = u8::from(a.intensity() == Intensity::Bold)
                    | (u8::from(a.underline() != Underline::None) << 1)
                    | (u8::from(a.italic()) << 2);
                if text != " " || background.is_some() || flags & 2 != 0 {
                    if out.len() != start {
                        out.push(b',');
                    }
                    serde_json::to_writer(
                        &mut out,
                        &(
                            cell.cell_index(),
                            y,
                            cell.width(),
                            text,
                            foreground,
                            background,
                            flags,
                        ),
                    )
                    .expect("writing into memory");
                }
            }
        }
    });
    out.extend_from_slice(b"],\"tiles\":");
    serde_json::to_writer(&mut out, &tiles).expect("writing into memory");
    out.extend_from_slice(b",\"images\":");
    let keys: Vec<_> = images
        .iter()
        .map(|image| {
            let data = image.data();
            let wezterm_term::image::ImageDataType::Rgba8 { width, height, .. } = &*data else {
                return String::new();
            };
            let hash: String = image.hash().iter().map(|b| format!("{b:02x}")).collect();
            format!("{width}x{height}:{hash}")
        })
        .collect();
    serde_json::to_writer(&mut out, &keys).expect("writing into memory");
    out.push(b'}');
    String::from_utf8(out).expect("JSON is UTF-8")
}

#[cfg(test)]
fn content(model: &Terminal) -> serde_json::Value {
    serde_json::from_str(&frame_json(model, "ready", &mut Vec::new())).unwrap()
}

// The history viewer takes one immutable text snapshot on demand. Keep the newest
// complete rows within the byte budget and join soft wraps before Android selection.
fn history_text(model: &Terminal) -> String {
    const MAX_BYTES: usize = 1024 * 1024;
    let screen = model.screen();
    let mut rows = std::collections::VecDeque::new();
    let mut bytes = 0;
    screen.with_phys_lines(0..screen.scrollback_rows(), |lines| {
        for line in lines {
            let mut row = String::new();
            for cell in line.visible_cells() {
                if cell.attrs().invisible() {
                    for _ in 0..cell.width() {
                        row.push(' ');
                    }
                } else {
                    row.push_str(cell.str());
                }
            }
            if !line.last_cell_was_wrapped() {
                row.truncate(row.trim_end_matches(' ').len());
                row.push('\n');
            }
            bytes += row.len();
            rows.push_back(row);
            while bytes > MAX_BYTES {
                bytes -= rows.pop_front().unwrap().len();
            }
        }
    });
    let mut text = String::with_capacity(bytes);
    for row in rows {
        text.push_str(&row);
    }
    if text.ends_with('\n') {
        text.pop();
    }
    text
}

struct Session {
    pty: Option<Pty>,
    model: Terminal,
    images: Vec<Arc<wezterm_term::image::ImageData>>,
    send: Outbox,
    status: String,
    dirty: bool,
}
impl Session {
    fn new(pty: Pty, size: Size) -> Self {
        let send = Outbox::default();
        let model = Terminal::new(
            dimensions(size),
            Arc::new(Config),
            "Eidolon",
            "1",
            Box::new(send.clone()),
        );
        Self {
            pty: Some(pty),
            model,
            images: Vec::new(),
            send,
            status: "opening".into(),
            dirty: true,
        }
    }
    fn drain(&mut self) -> bool {
        let Some(pty) = self.pty.as_ref() else {
            return false;
        };
        let mut p = self.send.0.lock().unwrap();
        if p.overflow {
            self.pty.take();
            self.status = "output_queue_full".into();
            self.dirty = true;
            return false;
        }
        if pty.input_closed() {
            p.bytes.clear();
            return true;
        }
        while !p.bytes.is_empty() {
            let n = p.bytes.len().min(4096);
            if !pty.write(&p.bytes[..n]) {
                return false;
            }
            p.bytes.drain(..n);
        }
        true
    }
    fn poll(&mut self) -> Option<String> {
        for _ in 0..4 {
            self.drain();
            let Some(pty) = self.pty.as_mut() else { break };
            // Continue reading while outbound writes wait for SSH window credits.
            match pty.read() {
                Ok(Some(Event::Output(bytes))) => self.model.advance_bytes(bytes),
                Ok(Some(Event::Ready)) => self.status = "ready".into(),
                Ok(Some(Event::Exit(code))) => self.status = format!("exit {code}"),
                Ok(Some(Event::Failed(reason))) => {
                    if !self.status.starts_with("exit ") {
                        self.status = reason.code().into();
                    }
                    self.pty.take();
                }
                Ok(None) => break,
                Err(_) => {
                    if !self.status.starts_with("exit ") {
                        self.status = Failure::TransportClosed.code().into();
                    }
                    self.pty.take();
                }
            }
            self.dirty = true;
        }
        if !std::mem::take(&mut self.dirty) {
            return None;
        }
        Some(frame_json(&self.model, &self.status, &mut self.images))
    }
    fn resize(&mut self, size: Size) -> bool {
        if !self.pty.as_ref().is_some_and(|p| p.resize(size)) {
            return false;
        }
        self.model.resize(dimensions(size));
        self.dirty = true;
        true
    }
    fn input_text(&mut self, text: &str, paste: bool) -> bool {
        // Reserve enough space for bracket markers and newline canonicalization.
        if self.status != "ready" || self.pty.is_none() || text.is_empty() || text.len() > 16384 {
            return false;
        }
        self.drain();
        if self.send.0.lock().unwrap().bytes.len() + text.len() * 2 + 12 > 65536 {
            return false;
        }
        let accepted = if paste {
            self.model.send_paste(text).is_ok()
        } else {
            self.send.write_all(text.as_bytes()).is_ok()
        };
        self.drain();
        accepted
    }

    fn key(&mut self, code: i32, mods: i32) -> bool {
        if self.status != "ready" || self.pty.is_none() {
            return false;
        }
        let key = match code {
            -1 => KeyCode::Enter,
            -2 => KeyCode::Backspace,
            -3 => KeyCode::Tab,
            -4 => KeyCode::Escape,
            -5 => KeyCode::UpArrow,
            -6 => KeyCode::DownArrow,
            -7 => KeyCode::LeftArrow,
            -8 => KeyCode::RightArrow,
            -9 => KeyCode::Home,
            -10 => KeyCode::End,
            -11 => KeyCode::PageUp,
            -12 => KeyCode::PageDown,
            -13 => KeyCode::Delete,
            -14 => KeyCode::Insert,
            -32..=-21 => KeyCode::Function((-code - 20) as u8),
            _ => match char::from_u32(code as u32) {
                Some(c) => KeyCode::Char(c),
                None => return false,
            },
        };
        let mut flags = KeyModifiers::empty();
        if mods & 1 != 0 {
            flags |= KeyModifiers::CTRL
        }
        if mods & 2 != 0 {
            flags |= KeyModifiers::ALT
        }
        if mods & 4 != 0 {
            flags |= KeyModifiers::SHIFT
        }
        let ok = self.model.key_down(key, flags).is_ok();
        self.drain();
        ok
    }
}

#[derive(Default)]
struct Slots {
    id: i64,
    current: Option<Session>,
}
fn slots() -> &'static Mutex<Slots> {
    static SLOTS: OnceLock<Mutex<Slots>> = OnceLock::new();
    SLOTS.get_or_init(Mutex::default)
}
pub(super) fn open(endpoint: Endpoint, s: Size) -> i64 {
    let mut slots = slots().lock().unwrap();
    if slots.current.is_some() {
        return 0;
    }
    let Some(pty) = endpoint.open(s) else {
        return 0;
    };
    slots.id = slots.id.checked_add(1).expect("terminal id exhausted");
    slots.current = Some(Session::new(pty, s));
    slots.id
}
fn with<T: Default>(id: i64, action: impl FnOnce(&mut Session) -> T) -> T {
    let mut slots = slots().lock().unwrap();
    if slots.id != id {
        return T::default();
    }
    slots.current.as_mut().map(action).unwrap_or_default()
}
pub(super) fn close(id: i64) {
    let mut slots = slots().lock().unwrap();
    if slots.id == id {
        slots.current.take();
    }
}
pub(super) fn poll(id: i64) -> Option<String> {
    with(id, Session::poll)
}
pub(super) fn key(id: i64, code: i32, mods: i32) -> bool {
    with(id, |s| s.key(code, mods))
}
pub(super) fn history(id: i64) -> Option<String> {
    with(id, |s| Some(history_text(&s.model)))
}
pub(super) fn input_text(id: i64, text: &str, paste: bool) -> bool {
    with(id, |s| s.input_text(text, paste))
}
pub(super) fn image_pixels(id: i64, index: i32) -> Option<Vec<u8>> {
    with(id, |session| {
        let image = session.images.get(usize::try_from(index).ok()?)?;
        let data = image.data();
        let wezterm_term::image::ImageDataType::Rgba8 {
            data,
            width,
            height,
            ..
        } = &*data
        else {
            return None;
        };
        let mut result = Vec::with_capacity(data.len() + 8);
        result.extend_from_slice(&width.to_le_bytes());
        result.extend_from_slice(&height.to_le_bytes());
        result.extend_from_slice(data);
        Some(result)
    })
}
pub(super) fn resize(id: i64, size: Size) -> bool {
    with(id, |s| s.resize(size))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn model_keeps_explicit_background_wide_cells_and_screen_contents_after_resize() {
        let size = Size {
            cols: 20,
            rows: 3,
            width: 200,
            height: 60,
        };
        let mut term = Terminal::new(
            dimensions(size),
            Arc::new(Config),
            "test",
            "1",
            Box::new(io::sink()),
        );
        term.advance_bytes("日".as_bytes());
        term.advance_bytes(b"\x1b[48;2;17;34;51mX\x1b[0mY");
        term.resize(dimensions(Size { cols: 25, ..size }));
        let frame = content(&term);
        assert_eq!(frame["cols"], 25);
        let cells = frame["cells"].as_array().unwrap();
        assert_eq!(cells[0][2], 2);
        assert_eq!(cells[0][3], "日");
        assert!(cells[0][5].is_null());
        assert_eq!(cells[1][0], 2);
        assert_eq!(cells[1][5], 0x112233);
        assert!(cells[2][5].is_null());
    }

    #[test]
    fn history_joins_soft_wraps_keeps_invisible_cells_private_and_isolates_the_alternate_screen() {
        let size = TerminalSize {
            cols: 5,
            rows: 2,
            ..TerminalSize::default()
        };
        let mut model = Terminal::new(size, Arc::new(Config), "test", "1", Box::new(io::sink()));
        model.advance_bytes("1234日本\r\nline2\r\nend".as_bytes());
        let primary = history_text(&model);
        assert!(primary.contains("日本"));
        assert!(primary.contains("line2\nend"), "{primary:?}");
        model.advance_bytes(b"\x1b[?1049h\x1b[2J\x1b[HALT\x1b[8mX");
        let alt = history_text(&model);
        assert!(alt.contains("ALT") && !alt.contains('X') && !alt.contains("line2"));
        model.advance_bytes(b"\x1b[?1049l");
        assert_eq!(primary, history_text(&model));
    }

    #[test]
    fn fragmented_sixel_attaches_pixels_while_osc_and_apc_remain_disabled() {
        let send = Outbox::default();
        let mut term = Terminal::new(
            TerminalSize {
                cols: 20,
                rows: 8,
                pixel_width: 200,
                pixel_height: 128,
                dpi: 96,
            },
            Arc::new(Config),
            "test",
            "1",
            Box::new(send.clone()),
        );
        for piece in [
            b"\x1bPq#1;2;100;0;0#1".as_slice(),
            b"~\x1b",
            b"\\\r\nA\x1b]1337;File=:",
            b"QQ==\x07B\x1b_G",
            b"unused\x1b\\C\x1b[c",
        ] {
            term.advance_bytes(piece);
        }
        let frame = content(&term);
        let chars: String = frame["cells"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| c[3].as_str().unwrap())
            .collect();
        assert_eq!(chars, "ABC");
        assert_eq!(frame["tiles"].as_array().unwrap().len(), 1);
        let mut images = Vec::new();
        frame_json(&term, "ready", &mut images);
        assert_eq!(images.len(), 1);
        {
            let image = images[0].data();
            let wezterm_term::image::ImageDataType::Rgba8 {
                width,
                height,
                data,
                ..
            } = &*image
            else {
                panic!("expected RGBA")
            };
            assert_eq!((*width, *height), (1, 6));
            assert_eq!(data.as_slice(), [255, 0, 0, 255].repeat(6));
        }
        assert_eq!(&send.0.lock().unwrap().bytes, b"\x1b[?65;4;6;18;22c");
        term.advance_bytes(b"\x1b[2J\x1b[H\x1bPq!999999999~\x1b\\");
        assert!(content(&term)["tiles"].as_array().unwrap().is_empty());
    }
}

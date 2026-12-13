// Run as an example of the pinned wezterm-term crate, outside the product APK.
use std::sync::Arc;
use wezterm_term::{color::ColorPalette, Terminal, TerminalConfiguration, TerminalSize};

#[derive(Debug)]
struct Config;

impl TerminalConfiguration for Config {
    fn color_palette(&self) -> ColorPalette {
        ColorPalette::default()
    }
}

fn main() {
    let size = TerminalSize { rows: 4, cols: 20, pixel_width: 160, pixel_height: 64, dpi: 96 };
    let mut model = Terminal::new(size, Arc::new(Config), "eidolon-probe", "1", Box::new(std::io::sink()));
    model.advance_bytes("Eidolon 日本語\r\n".as_bytes());
    model.advance_bytes(b"\x1bPq#1;2;100;0;0#1~\x1b\\");
    let lines = model.screen().lines_in_phys_range(0..4);
    assert!(lines[0].as_str().starts_with("Eidolon 日本語"));
    assert!(lines.iter().any(|line| line.visible_cells().any(|cell|
        cell.attrs().images().is_some_and(|images| !images.is_empty())
    )));
    println!("VT text and Sixel cell OK");
}

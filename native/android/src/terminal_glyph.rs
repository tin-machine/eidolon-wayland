//! FreeType coverage and inner-border masks for the native terminal. Faces belong to the drawing thread.
use freetype::{
    BitmapGlyph, Face, Library, RenderMode, Stroker, StrokerLineCap, StrokerLineJoin,
    face::LoadFlag,
};
use std::cell::RefCell;

const REGULAR: &[u8] = include_bytes!("../fonts/Utatane-Regular.ttf");
const BOLD: &[u8] = include_bytes!("../fonts/Utatane-Bold.ttf");
const SYMBOLS: &[u8] = include_bytes!("../fonts/SymbolsNerdFontMono-Regular.ttf");

struct Fonts {
    faces: Vec<Face<&'static [u8]>>,
    stroker: Stroker,
    system: Option<Face>,
    custom: [Option<Face>; 2],
    library: Library,
}
impl Fonts {
    fn new() -> Option<Self> {
        let lib = Library::init().ok()?;
        let faces = [REGULAR, BOLD, SYMBOLS]
            .into_iter()
            .map(|data| lib.new_memory_face2(data, 0))
            .collect::<Result<Vec<_>, _>>()
            .ok()?;
        Some(Self {
            faces,
            stroker: lib.new_stroker().ok()?,
            system: lib.new_face("/system/fonts/DroidSansMono.ttf", 0).ok(),
            custom: [None, None],
            library: lib,
        })
    }
    fn glyph(&self, slot: usize, code: u32, size: u32) -> Option<Vec<u8>> {
        if !(8..=96).contains(&size) {
            return None;
        }
        fn load<T>(face: &Face<T>, code: u32, size: u32) -> Option<freetype::Glyph> {
            let index = face.get_char_index(code as usize)?;
            face.set_pixel_sizes(0, size).ok()?;
            face.load_glyph(index, LoadFlag::NO_BITMAP).ok()?;
            face.glyph().get_glyph().ok()
        }
        let glyph = match slot {
            0..=2 => load(self.faces.get(slot)?, code, size),
            3 => load(self.system.as_ref()?, code, size),
            4 | 5 => load(self.custom[slot - 4].as_ref()?, code, size),
            _ => None,
        }?;
        self.stroker.set(
            (size * 64 / 40).max(36) as _,
            StrokerLineCap::Round,
            StrokerLineJoin::Round,
            0,
        );
        let outer = glyph.to_bitmap(RenderMode::Normal, None).ok()?;
        let inner = glyph
            .stroke_border(&self.stroker, true)
            .ok()?
            .to_bitmap(RenderMode::Normal, None)
            .ok()?;
        encode(&outer, &inner)
    }
}
fn coverage(g: &BitmapGlyph, x: i32, y: i32) -> u8 {
    let b = g.bitmap();
    let x = x - g.left();
    let y = y + g.top();
    if x < 0 || x >= b.width() || y < 0 || y >= b.rows() {
        return 0;
    }
    let row = if b.pitch() < 0 { b.rows() - 1 - y } else { y };
    b.buffer()
        .get((row * b.pitch().abs() + x) as usize)
        .copied()
        .unwrap_or(0)
}
fn encode(outer: &BitmapGlyph, inner: &BitmapGlyph) -> Option<Vec<u8>> {
    let b = outer.bitmap();
    let (w, h) = (b.width(), b.rows());
    if !(1..=192).contains(&w) || !(1..=192).contains(&h) {
        return None;
    }
    let mut bytes = Vec::with_capacity(8 + (w * h * 2) as usize);
    for n in [outer.left(), outer.top(), w, h] {
        bytes.extend_from_slice(&(n as i16).to_le_bytes())
    }
    // Distance to a stroke edge, truncated beyond the protected portion. Local
    // maxima on opposing sides locate the centre of thin strokes and joins.
    let stride = (w + 2) as usize;
    let mut dist = vec![0f32; stride * (h + 2) as usize];
    for y in 0..h {
        for x in 0..w {
            let (gx, gy) = (x + outer.left(), y - outer.top());
            let a = coverage(outer, gx, gy) as f32 / 255.;
            if a == 0. {
                continue;
            }
            let mut d = 3f32;
            for dy in -2i32..=2 {
                for dx in -2i32..=2 {
                    let neighbor = coverage(outer, gx + dx, gy + dy) as f32 / 255.;
                    if neighbor < 1. {
                        d = d.min(((dx * dx + dy * dy) as f32).sqrt() + neighbor)
                    }
                }
            }
            dist[(y + 1) as usize * stride + (x + 1) as usize] = d;
        }
    }
    for y in 0..h {
        for x in 0..w {
            let (gx, gy) = (x + outer.left(), y - outer.top());
            let a = coverage(outer, gx, gy);
            let i = (y + 1) as usize * stride + (x + 1) as usize;
            let ridge = [1, stride, stride - 1, stride + 1]
                .map(|step| dist[i] - dist[i - step].max(dist[i + step]))
                .into_iter()
                .fold(0., f32::max)
                .min(1.);
            bytes.push(a);
            bytes.push(
                coverage(inner, gx, gy)
                    .min(a)
                    .max((ridge * f32::from(a)) as u8),
            );
        }
    }
    Some(bytes)
}
thread_local! { static FONTS:RefCell<Option<Fonts>>=const {RefCell::new(None)}; }
pub(super) fn glyph(slot: i32, code: i32, size: i32) -> Option<Vec<u8>> {
    FONTS.with(|cache| {
        let mut cache = cache.borrow_mut();
        if cache.is_none() {
            *cache = Fonts::new();
        }
        cache
            .as_ref()?
            .glyph(slot as usize, code as u32, size as u32)
    })
}

pub(super) fn set_font(slot: i32, path: &str) -> bool {
    if !(4..=5).contains(&slot) {
        return false;
    }
    FONTS.with(|cache| {
        let mut cache = cache.borrow_mut();
        if cache.is_none() {
            *cache = Fonts::new();
        }
        let Some(fonts) = cache.as_mut() else {
            return false;
        };
        let Ok(face) = fonts.library.new_face(path, 0) else {
            return false;
        };
        if !face.is_scalable() {
            return false;
        }
        fonts.custom[(slot - 4) as usize] = Some(face);
        true
    })
}

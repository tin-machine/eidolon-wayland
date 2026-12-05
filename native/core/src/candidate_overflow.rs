use eidolon_model::{
    ids::WindowId,
    window::{LogicalPoint, LogicalRect, LogicalSize, SurfaceLayer},
};
use std::sync::Arc;

pub(crate) fn below_caret(
    canvas: LogicalSize,
    popup: LogicalSize,
    x: i64,
    caret_bottom: i64,
) -> (LogicalPoint, Option<LogicalRect>) {
    let max_x = (i64::from(canvas.width) - i64::from(popup.width)).max(0);
    let point = LogicalPoint {
        x: x.clamp(0, max_x) as i32,
        y: caret_bottom.clamp(0, i64::from(canvas.height)) as i32,
    };
    let overflow = (point.y as u32 + popup.height).saturating_sub(canvas.height);
    let rect = LogicalRect::new(
        point.x,
        canvas.height as i32,
        popup.width.min(canvas.width),
        overflow,
    )
    .ok();
    (point, rect)
}

/// Only the part below the app canvas. The pixel buffers stay owned by the
/// Wayland snapshot budget and are never included in diagnostics.
pub struct CandidateOverflow {
    pub window: WindowId,
    pub content: LogicalSize,
    pub rect: LogicalRect,
    layers: Vec<SurfaceLayer>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn growing_candidates_do_not_flip_at_the_bottom_edge() {
        let size = |w, h| LogicalSize::new(w, h).unwrap();
        let canvas = size(800, 600);
        let (short, overflow) = below_caret(canvas, size(175, 30), 25, 560);
        assert!(overflow.is_none());
        let (long, overflow) = below_caret(canvas, size(175, 274), 25, 560);
        assert_eq!(short, long);
        assert_eq!(long.y, 560);
        assert_eq!(overflow, LogicalRect::new(25, 600, 175, 234).ok());
        let (last_line, overflow) = below_caret(canvas, size(175, 274), 799, 600);
        assert_eq!(last_line.y, 600);
        assert_eq!(overflow, LogicalRect::new(625, 600, 175, 274).ok());
    }
}

impl CandidateOverflow {
    pub(crate) fn updated(
        old: Option<&Arc<Self>>,
        window: WindowId,
        content: LogicalSize,
        rect: LogicalRect,
        layers: Vec<SurfaceLayer>,
    ) -> Option<Arc<Self>> {
        // Bound the independent panel's bitmap and the work done on a UI read.
        let projected_pixels: u64 = layers
            .iter()
            .map(|layer| layer.clip_logical.size)
            .map(|size| u64::from(size.width) * u64::from(size.height))
            .sum();
        if layers.is_empty()
            || rect.size.width > 1024
            || rect.size.height > 1024
            || projected_pixels > 2 * 1024 * 1024
        {
            return None;
        }
        if let Some(old) = old.filter(|old| {
            old.window == window
                && old.content == content
                && old.rect == rect
                && old.layers.len() == layers.len()
                && old.layers.iter().zip(&layers).all(|(a, b)| {
                    a.surface_id == b.surface_id
                        && a.content_seq == b.content_seq
                        && a.offset_logical == b.offset_logical
                        && a.clip_logical == b.clip_logical
                        && a.transform == b.transform
                        && a.scale == b.scale
                })
        }) {
            return Some(old.clone());
        }
        Some(Arc::new(Self {
            window,
            content,
            rect,
            layers,
        }))
    }

    pub fn rgba(&self) -> Vec<u8> {
        let width = self.rect.size.width;
        let height = self.rect.size.height;
        let mut pixels = vec![0; (width * height * 4) as usize];
        for layer in &self.layers {
            let Some(clip) = layer.clip_logical.intersection(self.rect) else {
                continue;
            };
            let x0 = clip.origin.x - self.rect.origin.x;
            let y0 = clip.origin.y - self.rect.origin.y;
            let x1 = x0 + clip.size.width as i32;
            let y1 = y0 + clip.size.height as i32;
            for y in y0..y1 {
                for x in x0..x1 {
                    let Some([u, v]) = layer.buffer_uv_at(
                        f64::from(self.rect.origin.x + x) + 0.5,
                        f64::from(self.rect.origin.y + y) + 0.5,
                    ) else {
                        continue;
                    };
                    let w = layer.size_px.width;
                    let h = layer.size_px.height;
                    let px = ((u * f64::from(w)) as u32).min(w - 1);
                    let py = ((v * f64::from(h)) as u32).min(h - 1);
                    let offset = ((py * w + px) * 4) as usize;
                    let rgba = &layer.pixels.pixels()[offset..offset + 4];
                    let dest = ((y as u32 * width + x as u32) * 4) as usize;
                    for (out, source) in pixels[dest..dest + 4].iter_mut().zip(rgba) {
                        let background = (u32::from(*out) * (255 - u32::from(rgba[3])) + 127) / 255;
                        *out = (u32::from(*source) + background).min(255) as u8;
                    }
                }
            }
        }
        pixels
    }
}

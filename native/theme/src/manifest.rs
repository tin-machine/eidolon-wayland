//! format v1/v2の入口。schemaの検証前にasset I/OやGPU allocationを開始しない。
use serde::Deserialize;
use std::collections::{BTreeMap, BTreeSet};

pub const MAX_PARTS: usize = 16;
pub const MAX_MANIFEST_BYTES: usize = 64 * 1024;

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Manifest {
    pub format_version: u32,
    pub id: String,
    pub name: String,
    pub style: String,
    pub parts: BTreeMap<String, Part>,
    #[serde(default)]
    pub bindings: Vec<Binding>,
    #[serde(default)]
    pub rotations: Vec<RotationBinding>,
    #[serde(default)]
    pub controls: Option<eidolon_model::window_controls::WindowControls>,
    pub hud: Option<crate::hud::Profile>,
    pub sakura: Option<Sakura>,
    #[serde(default)]
    pub motion: BTreeMap<String, MotionPreset>,
}

/// Declarative geometry and wall-clock bounds for the Sakura transition.
#[derive(Clone, Copy, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(default, deny_unknown_fields)]
pub struct Sakura {
    pub direction: MotionDirection,
    pub count: u16,
    pub size_scale: f32,
    pub duration_ms: u16,
    pub field_width_scale: f32,
    pub field_height_scale: f32,
}

impl Default for Sakura {
    fn default() -> Self {
        Self {
            direction: MotionDirection::Right,
            count: 48,
            size_scale: 1.0,
            duration_ms: 1200,
            field_width_scale: 1.0,
            field_height_scale: 1.0,
        }
    }
}

#[derive(Clone, Copy, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum MotionDirection {
    Right,
    DownRight,
    Down,
    DownLeft,
    Left,
    UpLeft,
    Up,
    UpRight,
}

#[derive(Clone, Copy, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum MotionMotif {
    AutumnLeaves,
    Snow,
    Feathers,
    Clouds,
    Bubbles,
    Waves,
    LightRibbon,
    LightCurtain,
    WagaraRibbons,
}

#[derive(Clone, Copy, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum RevealStrategy {
    Sweep,
    StaggeredRibbons,
    BrushTrail,
}

#[derive(Clone, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct MotifPreset {
    pub name: String,
    pub motif: MotionMotif,
    pub strategy: RevealStrategy,
    pub direction: MotionDirection,
    pub duration_ms: u16,
}

#[derive(Clone, Copy, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum OpticalEffect {
    Fade,
    Line,
    Wireframe,
    Particles,
    Scanline,
}

#[derive(Clone, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct OpticalPreset {
    pub name: String,
    pub effect: OpticalEffect,
    pub duration_ms: u16,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub direction: Option<MotionDirection>,
}

#[derive(Clone, Debug, Deserialize, serde::Serialize, PartialEq)]
#[serde(untagged)]
pub enum MotionPreset {
    Motif(MotifPreset),
    Optical(OpticalPreset),
}

impl MotionPreset {
    fn valid(&self) -> bool {
        let name = match self {
            Self::Motif(p) if (150..=3000).contains(&p.duration_ms) => &p.name,
            Self::Optical(p)
                if (50..=1000).contains(&p.duration_ms)
                    && (p.direction.is_none() || p.effect == OpticalEffect::Scanline) =>
            {
                &p.name
            }
            _ => return false,
        };
        !name.trim().is_empty() && name.len() <= 64 && !name.chars().any(char::is_control)
    }
}

#[derive(Clone, Debug, PartialEq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct RotationBinding {
    pub part: String,
    pub metric: String,
    pub input_max: f64,
    pub degrees_per_second: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Kind {
    SvgMask,
    Svg,
    Meter,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Slot {
    WindowBackdrop,
    WindowFrame,
    TitlebarEnd,
    TitlebarBottom,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Part {
    pub kind: Kind,
    pub slot: Slot,
    pub src: Option<String>,
    pub size: Option<[f64; 2]>,
    #[serde(default)]
    pub order: i32,
}

#[derive(Clone, Debug, PartialEq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Binding {
    pub part: String,
    pub property: String,
    pub metric: String,
    pub input: [f64; 2],
    pub output: [f64; 2],
    pub clamp: bool,
    pub missing: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Error(pub String);

pub fn identifier(value: &str) -> bool {
    (1..=64).contains(&value.len())
        && value.as_bytes()[0].is_ascii_alphabetic()
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
}

/// archiveとUnix双方で同じ相対path契約。symlink/TOCTOUの検査はloader側でも必要。
pub fn relative_file(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 256
        && !value.contains(['\\', ':', '\0'])
        && value
            .split('/')
            .all(|s| !s.is_empty() && s != "." && s != ".." && !s.chars().any(char::is_control))
}

impl Manifest {
    pub fn parse(source: &str) -> Result<Self, Error> {
        if source.len() > MAX_MANIFEST_BYTES {
            return Err(Error("manifest byte limit".into()));
        }
        let value: Self = toml::from_str(source).map_err(|e| Error(format!("theme.toml: {e}")))?;
        value.validate()?;
        Ok(value)
    }

    pub fn validate(&self) -> Result<(), Error> {
        let fail = |reason: &str| Err(Error(reason.into()));
        if !matches!(self.format_version, 1 | 2)
            || self.format_version == 1 && !self.rotations.is_empty()
        {
            return fail("unsupported format_version");
        }
        if self.sakura.is_some_and(|s| {
            self.format_version != 2
                || !(1..=96).contains(&s.count)
                || !(0.5..=2.0).contains(&s.size_scale)
                || !(150..=3000).contains(&s.duration_ms)
                || !(0.5..=3.0).contains(&s.field_width_scale)
                || !(0.5..=3.0).contains(&s.field_height_scale)
        }) {
            return fail("invalid sakura parameters or format_version");
        }
        if self.motion.len() > 16
            || self
                .motion
                .iter()
                .any(|(id, preset)| self.format_version != 2 || !identifier(id) || !preset.valid())
        {
            return fail("invalid motion preset or format_version");
        }
        if self
            .controls
            .as_ref()
            .is_some_and(|c| self.format_version != 2 || !c.valid())
        {
            return fail("invalid controls layout or format_version");
        }
        if self
            .hud
            .as_ref()
            .is_some_and(|h| self.format_version != 2 || !h.valid())
        {
            return fail("invalid HUD profile or format_version");
        }
        if !identifier(&self.id)
            || self.name.trim().is_empty()
            || self.name.len() > 128
            || self.name.chars().any(char::is_control)
        {
            return fail("invalid theme id/name");
        }
        if !relative_file(&self.style) || !self.style.ends_with(".css") {
            return fail("invalid style path");
        }
        if self.parts.is_empty() || self.parts.len() > MAX_PARTS || self.bindings.len() > MAX_PARTS
        {
            return fail("part/binding limit");
        }
        for (id, part) in &self.parts {
            if !identifier(id) {
                return fail("invalid part id");
            }
            match (part.kind, &part.src) {
                (Kind::Meter, None) => (),
                (Kind::Svg | Kind::SvgMask, Some(src))
                    if relative_file(src) && src.ends_with(".svg") => {}
                _ => return fail("invalid part source"),
            }
            if part
                .size
                .is_some_and(|s| s.iter().any(|v| !v.is_finite() || *v <= 0. || *v > 2048.))
            {
                return fail("invalid part size");
            }
        }
        let mut bound = BTreeSet::new();
        for b in &self.bindings {
            if !self
                .parts
                .get(&b.part)
                .is_some_and(|p| p.kind == Kind::Meter)
                || b.property != "-eidolon-value"
                || b.metric != "workload.cpu.cores"
                || b.missing != "hold-last"
                || !b.clamp
                || !bound.insert(&b.part)
                || b.input.iter().any(|v| !v.is_finite())
                || b.input[0] >= b.input[1]
                || !(b.input[1] - b.input[0]).is_finite()
                || b.output
                    .iter()
                    .any(|v| !v.is_finite() || !(0. ..=1.).contains(v))
            {
                return fail("invalid or duplicate binding");
            }
        }
        let mut rotated = BTreeSet::new();
        if self.rotations.len() > MAX_PARTS {
            return fail("rotation limit");
        }
        for r in &self.rotations {
            if !self
                .parts
                .get(&r.part)
                .is_some_and(|p| p.kind != Kind::Meter)
                || !matches!(
                    r.metric.as_str(),
                    "workload.cpu.cores"
                        | "workload.memory.rss_bytes"
                        | "workload.io.bytes_per_second"
                )
                || !r.input_max.is_finite()
                || r.input_max <= 0.
                || !r.degrees_per_second.is_finite()
                || r.degrees_per_second.abs() > 360.
                || !rotated.insert(&r.part)
            {
                return fail("invalid or duplicate rotation binding");
            }
        }
        Ok(())
    }

    pub fn ordered_parts(&self) -> Vec<(&str, &Part)> {
        let mut parts: Vec<_> = self.parts.iter().map(|(id, p)| (id.as_str(), p)).collect();
        parts.sort_by_key(|(id, p)| (p.slot, p.order, *id));
        parts
    }
}

impl Binding {
    /// 欠測はNoneのまま。hold-lastとstaleはcallerの状態機械が所有する。
    pub fn map(&self, sample: Option<f64>) -> Option<f64> {
        let sample = sample.filter(|v| v.is_finite())?;
        let t = ((sample.clamp(self.input[0], self.input[1]) - self.input[0])
            / (self.input[1] - self.input[0]))
            .clamp(0., 1.);
        let value = self.output[0] * (1. - t) + self.output[1] * t;
        value.is_finite().then_some(value)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const SOURCE: &str = r#"
format_version = 1
id = "cyan-orbit"
name = "Cyan Orbit"
style = "style.css"
[parts.ring]
kind = "svg-mask"
slot = "window-backdrop"
src = "assets/ring.svg"
size = [1200.0, 1200.0]
[parts.cpu-meter]
kind = "meter"
slot = "titlebar-bottom"
[[bindings]]
part = "cpu-meter"
property = "-eidolon-value"
metric = "workload.cpu.cores"
input = [0.0, 4.0]
output = [0.0, 1.0]
clamp = true
missing = "hold-last"
"#;
    #[test]
    fn sakura_settings_are_bounded_and_optional() {
        let base = include_str!("../assets/cyan-orbit/theme.toml");
        assert!(Manifest::parse(base).unwrap().sakura.is_none());
        let valid = format!("{base}\n[sakura]\ncount=12\nsize_scale=0.7\nduration_ms=650");
        assert_eq!(Manifest::parse(&valid).unwrap().sakura.unwrap().count, 12);
        let wide = format!("{valid}\nfield_width_scale=1.8\nfield_height_scale=1.3");
        let field = Manifest::parse(&wide).unwrap().sakura.unwrap();
        assert_eq!(
            (field.field_width_scale, field.field_height_scale),
            (1.8, 1.3)
        );
        for invalid in [
            "count=0",
            "count=97",
            "field_height_scale=0.1",
            "field_width_scale=3.1",
            "size_scale=nan",
            "size_scale=2.01",
            "duration_ms=3001",
            "duration_ms=-1",
            "script='x'",
        ] {
            assert!(
                Manifest::parse(&format!("{base}\n[sakura]\n{invalid}")).is_err(),
                "{invalid}"
            );
        }
    }

    #[test]
    fn motion_presets_are_named_bounded_and_available_in_format_two() {
        let base = include_str!("../assets/cyan-orbit/theme.toml");
        let snow = r#"
[motion.blizzard]
name = "雪"
motif = "snow"
strategy = "staggered_ribbons"
direction = "down_right"
duration_ms = 950
[motion.thaw]
name = "解ける雪"
motif = "snow"
strategy = "brush_trail"
direction = "up"
duration_ms = 1200
"#;
        let manifest = Manifest::parse(&format!("{base}{snow}")).unwrap();
        assert_eq!(manifest.motion.len(), 2);
        assert!(matches!(
            &manifest.motion["blizzard"],
            MotionPreset::Motif(MotifPreset {
                direction: MotionDirection::DownRight,
                ..
            })
        ));
        assert!(matches!(
            &manifest.motion["thaw"],
            MotionPreset::Motif(MotifPreset {
                strategy: RevealStrategy::BrushTrail,
                ..
            })
        ));
        for (from, to) in [
            ("950", "3001"),
            ("down_right", "towards_head"),
            ("brush_trail", "script"),
            ("name = \"雪\"", "name = \"\""),
            ("[motion.blizzard]", "[motion.'bad:id']"),
        ] {
            assert!(Manifest::parse(&format!("{base}{}", snow.replace(from, to))).is_err());
        }
        let v1 = base
            .split("[[rotations]]")
            .next()
            .unwrap()
            .replace("format_version = 2", "format_version = 1");
        assert!(Manifest::parse(&v1).is_ok());
        assert!(Manifest::parse(&format!("{v1}{snow}")).is_err());
    }

    #[test]
    fn optical_presets_use_the_short_duration_and_only_scanline_has_direction() {
        let base = include_str!("../assets/cyan-orbit/theme.toml");
        let effect = r#"
[motion.preview]
name = "Scan"
effect = "scanline"
duration_ms = 120
direction = "up"
"#;
        let manifest = Manifest::parse(&format!("{base}{effect}")).unwrap();
        assert!(matches!(
            &manifest.motion["preview"],
            MotionPreset::Optical(OpticalPreset {
                effect: OpticalEffect::Scanline,
                duration_ms: 120,
                ..
            })
        ));
        for (from, to) in [
            ("120", "49"),
            ("120", "1001"),
            ("scanline", "fade"),
            ("scanline", "code"),
            ("direction", "motif"),
        ] {
            assert!(Manifest::parse(&format!("{base}{}", effect.replace(from, to))).is_err());
        }
        let fade = effect
            .replace("scanline", "fade")
            .replace("direction = \"up\"", "");
        assert!(Manifest::parse(&format!("{base}{fade}")).is_ok());
    }

    #[test]
    fn hud_is_optional_and_validated_as_version_two_configuration() {
        assert!(Manifest::parse(SOURCE).unwrap().hud.is_none());
        let v2 = SOURCE.replace("format_version = 1", "format_version = 2");
        let config = r##"
[hud]
layout = "alerts"
ring_layout = "stacked"
stack_width_dp = 128
stack_height_dp = 40
stack_stroke_dp = 6.0
offset_m = [0.85, -1.81, 1.4]
metrics = ["fps", "battery"]
[hud.rules.fps]
comparison = "below"
threshold = 60.0
motion_ms = 1000
color = "#FFD75A"
"##;
        let hud = Manifest::parse(&format!("{v2}{config}"))
            .unwrap()
            .hud
            .unwrap();
        assert!(matches!(hud.layout, crate::hud::Layout::Alerts));
        assert!(matches!(
            hud.ring_layout,
            Some(crate::hud::RingLayout::Stacked)
        ));
        assert_eq!(hud.stack_width_dp, Some(128.0));
        assert_eq!(hud.stack_height_dp, Some(40.0));
        assert_eq!(hud.stack_stroke_dp, Some(6.0));
        assert_eq!(
            hud.metrics.unwrap(),
            [crate::hud::Metric::Fps, crate::hud::Metric::Battery]
        );
        assert_eq!(hud.rules.unwrap()[&crate::hud::Metric::Fps].motion_ms, 1000);
        for invalid in [
            config.replace("1000", "9000"),
            config.replace("battery", "fps"),
            config.replace("FFD75A", "FFF"),
            config.replace("60.0", "nan"),
            config.replace("128", "300"),
            config.replace("-1.81", "-2.01"),
            config.replace("stacked", "other"),
            config.replace("below", "unknown"),
        ] {
            assert!(Manifest::parse(&format!("{v2}{invalid}")).is_err());
        }
        assert!(Manifest::parse(&format!("{SOURCE}{config}")).is_err());
    }

    #[test]
    fn rotations_require_v2_and_one_bounded_writer_per_existing_part() {
        let source = include_str!("../assets/cyan-orbit/theme.toml");
        assert!(Manifest::parse(source).is_ok());
        for (before, after) in [
            ("format_version = 2", "format_version = 1"),
            ("input_max = 4.0", "input_max = 0.0"),
            ("degrees_per_second = 60.0", "degrees_per_second = inf"),
            ("degrees_per_second = 60.0", "degrees_per_second = 361.0"),
            ("part = \"ring-middle\"", "part = \"ring-outer\""),
            ("workload.memory.rss_bytes", "workload.disk.bytes"),
        ] {
            assert!(
                Manifest::parse(&source.replace(before, after)).is_err(),
                "{before}"
            );
        }
    }
    #[test]
    fn optional_controls_are_v2_only_and_old_themes_keep_defaults() {
        assert!(Manifest::parse(SOURCE).unwrap().controls.is_none());
        let source = include_str!("../assets/cyan-orbit/theme.toml");
        assert_eq!(
            Manifest::parse(source)
                .unwrap()
                .controls
                .unwrap()
                .diameter_m,
            0.16
        );
        let configured = source.replace(
            "diameter_m = 0.16",
            "anchor='bottom-left'\ndiameter_m=0.1\ngap_m=0.03\noffset_m=[0.1,0.0]",
        );
        let controls = Manifest::parse(&configured).unwrap().controls.unwrap();
        assert_eq!(
            controls.anchor,
            eidolon_model::window_controls::ControlAnchor::BottomLeft
        );
        for (from, to) in [
            ("diameter_m=0.1", "diameter_m=0.01"),
            ("offset_m=[0.1,0.0]", "offset_m=[nan,0.0]"),
            ("[controls]", "[controls]\nscript='run'"),
        ] {
            assert!(Manifest::parse(&configured.replace(from, to)).is_err());
        }
        assert!(Manifest::parse(&format!("{SOURCE}\n[controls]\nanchor='top-left'\n")).is_err());
    }
    #[test]
    fn manifest_and_binding_keep_missing_distinct_from_zero() {
        let m = Manifest::parse(SOURCE).unwrap();
        assert_eq!(m.ordered_parts()[0].0, "ring");
        assert_eq!(m.bindings[0].map(Some(2.)), Some(0.5));
        assert_eq!(m.bindings[0].map(Some(10.)), Some(1.));
        assert_eq!(m.bindings[0].map(Some(0.)), Some(0.));
        assert_eq!(m.bindings[0].map(None), None);
        assert_eq!(m.bindings[0].map(Some(f64::NAN)), None);
    }
    #[test]
    fn reject_schema_drift_escape_nonfinite_and_ambiguous_binding() {
        for (old, new) in [
            ("format_version = 1", "format_version = 3"),
            ("name =", "unknown ="),
            ("window-backdrop", "window-unknown"),
            ("assets/ring.svg", "../ring.svg"),
            ("1200.0, 1200.0", "nan, 1200.0"),
            ("0.0, 4.0", "4.0, 4.0"),
            ("clamp = true", "clamp = false"),
            ("part = \"cpu-meter\"", "part = \"ring\""),
        ] {
            assert!(Manifest::parse(&SOURCE.replace(old, new)).is_err(), "{new}");
        }
        assert!(Manifest::parse(&(SOURCE.to_string() + "\n[parts.ring]\nkind='svg'\n")).is_err());
        for path in [
            "/a.svg",
            "a/../b.svg",
            "a//b.svg",
            "a\\b.svg",
            "https://host/a.svg",
            "a/./b.svg",
        ] {
            assert!(!relative_file(path));
        }
    }
}

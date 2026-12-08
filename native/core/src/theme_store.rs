//! テーマ素材を先に発行し、独立した設定レコードで参照する。
//! fsync/8MiBのI/Oは専用worker。最新一件だけを待機させ、core/UIのlockでは実行しない。
use eidolon_model::{commands::ThemeSelection, window_controls::WindowControls};
use eidolon_theme::hud;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fmt::Write as _,
    fs::{File, OpenOptions},
    io::Write,
    os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    thread::{self, JoinHandle},
};
#[derive(Clone, Default)]
pub struct Value {
    pub selection: ThemeSelection,
    pub reduced_motion: bool,
    pub imported: Option<Arc<[u8]>>,
    pub imported_hud: Option<hud::Profile>,
    pub window_controls: WindowControls,
    pub hud_preferences: HudPreferences,
}

const SETTINGS: &str = "preferences.json";
const LEGACY: &str = "state.bin";
static TEMPORARY: AtomicU64 = AtomicU64::new(1);

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Preferences {
    schema: u32,
    selection: ThemeSelection,
    reduced_motion: bool,
    imported_package: Option<String>,
    #[serde(default)]
    window_controls: WindowControls,
    #[serde(default)]
    hud: HudPreferences,
}
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub struct HudPreferences {
    anchor: hud::Anchor,
    offset_m: Option<[f64; 3]>,
    scale: Option<f64>,
    face_viewer: Option<bool>,
    metrics: Option<Vec<hud::Metric>>,
    rules: Option<std::collections::BTreeMap<hud::Metric, HudThreshold>>,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct HudThreshold {
    comparison: hud::Comparison,
    threshold: f64,
}

impl HudPreferences {
    fn from_legacy(source: &hud::Profile) -> Self {
        Self {
            anchor: source.anchor,
            offset_m: source.offset_m,
            scale: source.scale,
            face_viewer: source.face_viewer,
            metrics: source.metrics.clone(),
            rules: source.rules.as_ref().map(|rules| {
                rules
                    .iter()
                    .map(|(metric, rule)| {
                        (
                            *metric,
                            HudThreshold {
                                comparison: rule.comparison,
                                threshold: rule.threshold,
                            },
                        )
                    })
                    .collect()
            }),
        }
    }

    pub fn with_appearance(&self, mut appearance: hud::Profile) -> hud::Profile {
        let styling = appearance.rules.take().unwrap_or_default();
        appearance.anchor = self.anchor;
        appearance.offset_m = self.offset_m;
        appearance.scale = self.scale;
        appearance.face_viewer = self.face_viewer;
        appearance.metrics = self.metrics.clone();
        appearance.rules = self.rules.as_ref().map(|rules| {
            rules
                .iter()
                .map(|(metric, threshold)| {
                    let style = styling.get(metric);
                    (
                        *metric,
                        hud::Rule {
                            comparison: threshold.comparison,
                            threshold: threshold.threshold,
                            color: style.and_then(|rule| rule.color.clone()),
                            motion_ms: style.map_or(0, |rule| rule.motion_ms),
                        },
                    )
                })
                .collect()
        });
        appearance
    }
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct Report {
    pub persistent: bool,
    pub loaded: bool,
    pub saved: u64,
    pub pending: bool,
    pub error: Option<&'static str>,
}
#[derive(Default)]
struct State {
    pending: Option<Value>,
    stop: bool,
    report: Report,
}
pub struct Store {
    pub root: Option<PathBuf>,
    shared: Arc<(Mutex<State>, Condvar)>,
    worker: Option<JoinHandle<()>>,
}
fn check_directory(path: &Path, parent: bool) -> Result<(), &'static str> {
    let m = std::fs::symlink_metadata(path).map_err(|_| "THEME_STORAGE_PATH")?;
    let permissions = if parent {
        m.mode() & 0o002 == 0 && (m.mode() & 0o020 == 0 || m.gid() == unsafe { libc::getgid() })
    } else {
        m.mode() & 0o777 == 0o700
    };
    if !path.is_absolute() || !m.is_dir() || m.uid() != unsafe { libc::getuid() } || !permissions {
        return Err("THEME_STORAGE_PATH");
    }
    Ok(())
}
fn open(parent: &Path) -> Result<PathBuf, &'static str> {
    check_directory(parent, true)?;
    let root = parent.join("themes");
    match std::fs::DirBuilder::new().mode(0o700).create(&root) {
        Ok(()) => File::open(parent)
            .and_then(|f| f.sync_all())
            .map_err(|_| "THEME_STORAGE_IO")?,
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
        Err(_) => return Err("THEME_STORAGE_PATH"),
    }
    check_directory(&root, false)?;
    Ok(root)
}
fn package_name(digest: &str) -> String {
    format!("package-{digest}.bundle")
}
fn package_digest(bytes: &[u8]) -> String {
    let mut hex = String::with_capacity(64);
    for byte in Sha256::digest(bytes) {
        write!(&mut hex, "{byte:02x}").expect("writing to String");
    }
    hex
}
fn valid_digest(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn preferences(root: &Path) -> Result<Option<Preferences>, &'static str> {
    let path = root.join(SETTINGS);
    if matches!(std::fs::symlink_metadata(&path), Err(ref error) if error.kind() == std::io::ErrorKind::NotFound)
    {
        return Ok(None);
    }
    let bytes = eidolon_theme::package::read_file(&path, unsafe { libc::getuid() })
        .map_err(|_| "THEME_STORAGE_READ")?;
    if bytes.len() > 4096 {
        return Err("THEME_STORAGE_INVALID");
    }
    let settings: Preferences =
        serde_json::from_slice(&bytes).map_err(|_| "THEME_STORAGE_INVALID")?;
    if !matches!(settings.schema, 1 | 2)
        || !settings.window_controls.valid()
        || !settings
            .hud
            .with_appearance(hud::Profile::default())
            .valid()
        || settings
            .imported_package
            .as_deref()
            .is_some_and(|digest| !valid_digest(digest))
        || settings.selection == ThemeSelection::Imported && settings.imported_package.is_none()
    {
        return Err("THEME_STORAGE_INVALID");
    }
    Ok(Some(settings))
}

type Load = (Value, bool, bool, Option<&'static str>);

fn read_package(
    root: &Path,
    digest: &str,
) -> Result<(Arc<[u8]>, eidolon_theme::manifest::Manifest), &'static str> {
    let bytes = eidolon_theme::package::read_file(&root.join(package_name(digest)), unsafe {
        libc::getuid()
    })
    .map_err(|_| "THEME_PACKAGE_READ")?;
    if package_digest(&bytes) != digest {
        return Err("THEME_PACKAGE_INVALID");
    }
    let bundle = eidolon_theme::package::decode(&bytes).map_err(|_| "THEME_PACKAGE_INVALID")?;
    let manifest = bundle.manifest().map_err(|_| "THEME_PACKAGE_INVALID")?;
    Ok((Arc::from(bytes), manifest))
}

fn load(root: &Path) -> Result<Load, &'static str> {
    if let Some(prefs) = preferences(root)? {
        let mut value = Value {
            selection: prefs.selection,
            reduced_motion: prefs.reduced_motion,
            window_controls: prefs.window_controls,
            hud_preferences: prefs.hud,
            ..Value::default()
        };
        // Schema 1 serialized the effective 8 cm factory layout even without a user override.
        let old_default = WindowControls {
            diameter_m: 0.08,
            ..Default::default()
        };
        let mut upgrade_controls = prefs.schema == 1 && value.window_controls == old_default;
        let mut error = None;
        if let Some(digest) = prefs.imported_package {
            match read_package(root, &digest) {
                Ok((bytes, manifest)) => {
                    if manifest.controls.as_ref() == Some(&old_default) {
                        upgrade_controls = false;
                    }
                    value.imported = Some(bytes);
                    value.imported_hud = manifest
                        .hud
                        .map(|profile| value.hud_preferences.with_appearance(profile));
                }
                Err(reason) => {
                    upgrade_controls = false;
                    error = Some(reason);
                    if value.selection == ThemeSelection::Imported {
                        value.selection = ThemeSelection::Off;
                    }
                }
            }
        }
        if upgrade_controls {
            value.window_controls = WindowControls::default();
        }
        return Ok((value, true, upgrade_controls, error));
    }
    let legacy = root.join(LEGACY);
    if !legacy.try_exists().map_err(|_| "THEME_STORAGE_IO")? {
        return Ok((Value::default(), false, false, None));
    }
    let bytes = eidolon_theme::package::read_file(&legacy, unsafe { libc::getuid() })
        .map_err(|_| "THEME_STORAGE_READ")?;
    Ok((decode_legacy(&bytes)?, true, true, None))
}

fn decode_legacy(bytes: &[u8]) -> Result<Value, &'static str> {
    if bytes.len() < 14 || &bytes[..8] != b"EIDPREF1" || bytes[9] > 1 {
        return Err("THEME_STORAGE_INVALID");
    }
    let selection = match bytes[8] {
        0 => ThemeSelection::Off,
        1 => ThemeSelection::Builtin,
        2 => ThemeSelection::Imported,
        _ => return Err("THEME_STORAGE_INVALID"),
    };
    if u32::from_le_bytes(bytes[10..14].try_into().unwrap()) as usize != bytes.len() - 14 {
        return Err("THEME_STORAGE_INVALID");
    }
    let (imported, manifest) = if bytes.len() > 14 {
        let bundle =
            eidolon_theme::package::decode(&bytes[14..]).map_err(|_| "THEME_STORAGE_INVALID")?;
        (Some(Arc::from(&bytes[14..])), bundle.manifest().ok())
    } else {
        (None, None)
    };
    if selection == ThemeSelection::Imported && imported.is_none() {
        return Err("THEME_STORAGE_INVALID");
    }
    let window_controls = (selection == ThemeSelection::Imported)
        .then(|| manifest.as_ref().and_then(|theme| theme.controls.clone()))
        .flatten()
        .unwrap_or_default();
    let imported_hud = manifest.and_then(|theme| theme.hud);
    let hud_preferences = imported_hud
        .as_ref()
        .map(HudPreferences::from_legacy)
        .unwrap_or_default();
    Ok(Value {
        selection,
        reduced_motion: bytes[9] == 1,
        imported,
        imported_hud,
        window_controls,
        hud_preferences,
    })
}
fn publish(root: &Path, name: &str, bytes: &[u8]) -> std::io::Result<()> {
    let serial = TEMPORARY.fetch_add(1, Ordering::Relaxed);
    let temporary = root.join(format!(".state-{}-{serial}", std::process::id()));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&temporary)?;
    let result = (|| {
        file.write_all(bytes)?;
        file.sync_all()?;
        std::fs::rename(&temporary, root.join(name))?;
        File::open(root)?.sync_all()
    })();
    let _ = std::fs::remove_file(temporary);
    result
}

fn save(root: &Path, value: &Value) -> Result<(), &'static str> {
    check_directory(root, false)?;
    let previous = preferences(root).ok().flatten();
    let imported_package = if let Some(bytes) = &value.imported {
        let digest = package_digest(bytes);
        let name = package_name(&digest);
        let same = eidolon_theme::package::read_file(&root.join(&name), unsafe { libc::getuid() })
            .is_ok_and(|published| published.as_slice() == bytes.as_ref());
        if !same {
            publish(root, &name, bytes).map_err(|_| "THEME_PACKAGE_WRITE")?;
        }
        Some(digest)
    } else {
        None
    };
    let prefs = Preferences {
        schema: 2,
        selection: value.selection,
        reduced_motion: value.reduced_motion,
        imported_package,
        window_controls: value.window_controls.clone(),
        hud: value.hud_preferences.clone(),
    };
    let bytes = serde_json::to_vec(&prefs).map_err(|_| "THEME_STORAGE_INVALID")?;
    publish(root, SETTINGS, &bytes).map_err(|_| "THEME_STORAGE_IO")?;
    // The previous preferences remain usable until the new reference is durable.
    if let Some(old) = previous.and_then(|value| value.imported_package)
        && Some(&old) != prefs.imported_package.as_ref()
    {
        let _ = std::fs::remove_file(root.join(package_name(&old)));
    }
    let _ = std::fs::remove_file(root.join(LEGACY));
    Ok(())
}
impl Store {
    pub fn start(parent: Option<&Path>) -> std::io::Result<(Self, Value)> {
        let mut report = Report::default();
        let mut value = Value::default();
        let mut migrate = false;
        let root = parent.and_then(|parent| match open(parent) {
            Ok(root) => {
                match load(&root) {
                    Ok((loaded, exists, legacy, warning)) => {
                        value = loaded;
                        report.loaded = exists;
                        report.error = warning;
                        migrate = legacy;
                    }
                    Err(error) => report.error = Some(error),
                }
                report.persistent = true;
                Some(root)
            }
            Err(error) => {
                report.error = Some(error);
                None
            }
        });
        report.pending = migrate;
        let shared = Arc::new((
            Mutex::new(State {
                report,
                pending: migrate.then(|| value.clone()),
                ..Default::default()
            }),
            Condvar::new(),
        ));
        let owned = shared.clone();
        let directory = root.clone();
        let worker = thread::Builder::new()
            .name("eidolon-theme-store".into())
            .spawn(move || {
                loop {
                    let value = {
                        let mut state = owned.0.lock().unwrap_or_else(|e| e.into_inner());
                        while state.pending.is_none() && !state.stop {
                            state = owned.1.wait(state).unwrap_or_else(|e| e.into_inner());
                        }
                        if state.pending.is_none() && state.stop {
                            break;
                        }
                        state.pending.take().unwrap()
                    };
                    let result = directory.as_ref().map_or(Ok(()), |root| save(root, &value));
                    let mut state = owned.0.lock().unwrap_or_else(|e| e.into_inner());
                    if directory.is_some() {
                        state.report.error = result.err();
                        state.report.saved += u64::from(result.is_ok());
                    }
                    state.report.pending = state.pending.is_some();
                }
            })?;
        Ok((
            Self {
                root,
                shared,
                worker: Some(worker),
            },
            value,
        ))
    }
    pub fn save(&self, value: Value) {
        let mut state = self.shared.0.lock().unwrap_or_else(|e| e.into_inner());
        if !state.stop {
            state.pending = Some(value);
            state.report.pending = true;
            self.shared.1.notify_one();
        }
    }
    pub fn report(&self) -> Report {
        self.shared
            .0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .report
            .clone()
    }
    pub fn stop(&self) {
        self.shared.0.lock().unwrap_or_else(|e| e.into_inner()).stop = true;
        self.shared.1.notify_one();
    }
    pub fn finished(&self) -> bool {
        self.worker.as_ref().is_none_or(|w| w.is_finished())
    }
}
impl Drop for Store {
    fn drop(&mut self) {
        self.stop();
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn private_parent() -> PathBuf {
        let root = std::env::temp_dir().join(format!(
            "eidolon-theme-store-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::DirBuilder::new()
            .mode(0o700)
            .create(&root)
            .unwrap();
        root
    }

    #[test]
    fn old_implicit_diameter_upgrades_once_and_explicit_layouts_survive() {
        let parent = private_parent();
        let root = open(&parent).unwrap();
        let saved = WindowControls {
            diameter_m: 0.08,
            ..Default::default()
        };
        let mut prefs = Preferences {
            schema: 1,
            selection: ThemeSelection::Builtin,
            imported_package: None,
            reduced_motion: true,
            window_controls: saved.clone(),
            hud: Default::default(),
        };
        let seed = |prefs: &Preferences| {
            publish(&root, SETTINGS, &serde_json::to_vec(prefs).unwrap()).unwrap()
        };
        seed(&prefs);
        let (store, loaded) = Store::start(Some(&parent)).unwrap();
        assert_eq!(loaded.window_controls.diameter_m, 0.16);
        assert!(loaded.reduced_motion);
        drop(store);
        assert_eq!(preferences(&root).unwrap().unwrap().schema, 2);
        assert!(!load(&root).unwrap().2);

        prefs.window_controls.diameter_m = 0.10;
        seed(&prefs);
        assert_eq!(load(&root).unwrap().0.window_controls.diameter_m, 0.10);
        prefs.window_controls = saved.clone();
        prefs.schema = 2;
        seed(&prefs);
        assert_eq!(load(&root).unwrap().0.window_controls, saved);

        let source = include_str!("../../theme/assets/cyan-orbit/theme.toml");
        let manifest = format!("{source}\n[controls]\ndiameter_m=0.08\n");
        let bundle =
            eidolon_theme::raster::Bundle::new([("theme.toml".into(), manifest.into_bytes())])
                .unwrap();
        let bytes = eidolon_theme::package::encode(&bundle);
        let digest = package_digest(&bytes);
        publish(&root, &package_name(&digest), &bytes).unwrap();
        prefs.schema = 1;
        prefs.imported_package = Some(digest);
        seed(&prefs);
        let (loaded, _, migrate, error) = load(&root).unwrap();
        assert!(error.is_none() && !migrate);
        assert_eq!(loaded.window_controls, saved);
        std::fs::remove_dir_all(parent).unwrap();
    }

    #[test]
    fn record_is_atomic_complete_and_corrupt_contents_can_be_replaced() {
        let root = private_parent();
        let (store, _) = Store::start(Some(&root)).unwrap();
        let value = Value {
            selection: ThemeSelection::Imported,
            reduced_motion: true,
            imported: Some(Arc::from(eidolon_theme::package::encode(
                &eidolon_theme::cyan_orbit(),
            ))),
            ..Value::default()
        };
        let mut bytes = b"EIDPREF1".to_vec();
        bytes.extend_from_slice(&[2, 1]);
        let imported = value.imported.as_ref().unwrap();
        bytes.extend_from_slice(&(imported.len() as u32).to_le_bytes());
        bytes.extend_from_slice(imported);
        for size in 0..bytes.len() {
            assert!(decode_legacy(&bytes[..size]).is_err());
        }
        // Seed the legacy configuration and let the store perform the upgrade.
        let dir = store.root.as_ref().unwrap().clone();
        drop(store);
        publish(&dir, LEGACY, &bytes).unwrap();
        let (store, migrated) = Store::start(Some(&root)).unwrap();
        assert_eq!(migrated.selection, ThemeSelection::Imported);
        assert!(migrated.reduced_motion);
        drop(store); // stop drains final pending write before join.
        let (store, value) = Store::start(Some(&root)).unwrap();
        assert!(store.report().loaded);
        assert_eq!(value.selection, ThemeSelection::Imported);
        assert!(value.reduced_motion);
        let file = dir.join(SETTINGS);
        let prefs = preferences(&dir).unwrap().unwrap();
        let file_name = package_name(&prefs.imported_package.unwrap());
        assert_eq!(
            std::fs::read(dir.join(&file_name)).unwrap().as_slice(),
            imported.as_ref()
        );
        assert!(std::fs::metadata(&file).unwrap().len() < 512);
        assert!(!dir.join(LEGACY).exists());
        drop(store);
        std::fs::remove_file(dir.join(file_name)).unwrap();
        let (selection, _, migrate, warning) = load(&dir).unwrap();
        assert_eq!(selection.selection, ThemeSelection::Off);
        assert!(selection.reduced_motion);
        assert!(!migrate);
        assert_eq!(warning, Some("THEME_PACKAGE_READ"));
        std::fs::write(&file, b"interrupted invalid settings").unwrap();
        let (store, value) = Store::start(Some(&root)).unwrap();
        assert!(store.report().error.is_some() && store.report().persistent);
        assert_eq!(value.selection, ThemeSelection::Off);
        store.save(Value::default());
        drop(store);
        let (store, value) = Store::start(Some(&root)).unwrap();
        assert!(store.report().loaded && store.report().error.is_none());
        assert!(value.imported.is_none());
        drop(store);
        std::fs::remove_dir_all(root).unwrap();
    }
}

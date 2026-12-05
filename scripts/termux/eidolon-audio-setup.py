#!/data/data/com.termux/files/usr/bin/python3
"""Install the Eidolon audio bridge and a separate CAVA launcher in Termux."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import runpy
import subprocess
import tempfile


PREFIX = Path("/data/data/com.termux/files/usr")
HOME = PREFIX.parent / "home"
BIN = PREFIX / "bin"
SERVICE = PREFIX / "var/service/eidolon-audio"
LOG = PREFIX / "var/log/sv/eidolon-audio"
RUNTIME = PREFIX / "var/run/eidolon-audio"
STATE = HOME / ".local/state/eidolon-audio"
HELPER = BIN / "eidolon-audio"


def install(path, content, mode=0o600, *, preserve=False):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if path.is_symlink():
        raise RuntimeError(f"Unexpected symlink: {path}")
    if path.is_file() and (preserve or path.read_bytes() == content):
        return
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        temporary = Path(out.name)
        try:
            out.write(content)
            out.flush()
            temporary.chmod(mode)
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def add_launcher(path):
    session = HOME / ".local/lib/eidolon/eidolon-session.py"
    definitions = runpy.run_path(str(session))
    catalog = definitions["LauncherCatalog"](HOME)
    if path.is_file():
        catalog.reload(str(path))
        if any(app["id"] == "eidolon-cava" for app in catalog.apps):
            return
        old = definitions["catalog_read"](path)
        digest = hashlib.sha256(old).hexdigest()
        if digest != catalog.revision:
            raise RuntimeError("Launcher catalog changed during setup")
        install(STATE / f"catalog-before-{digest}.toml", old, preserve=True)
    else:
        # Creating a custom catalog should keep both default launcher entries.
        for app in list(catalog.apps):
            catalog.save(str(path), catalog.revision if catalog.path else None, app)
    catalog.save(str(path), catalog.revision if catalog.path else None,
                 {"id": "eidolon-cava", "label": "CAVA", "mode": "terminal",
                  "executable": str(HELPER), "args": ["cava"], "icon": "builtin:terminal"})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, default=HOME / ".config/eidolon/launcher.toml")
    args = parser.parse_args()
    os.umask(0o077)
    os.environ.update(PREFIX=str(PREFIX), HOME=str(HOME), PATH=f"{BIN}:/system/bin",
                      TMPDIR=str(PREFIX / "tmp"), SVDIR=str(SERVICE.parent))
    os.chdir(HOME)
    # Termux's pipewire package ships both pipewire-pulse and WirePlumber.
    subprocess.run([BIN / "apt-get", "install", "-y", "-o", "Dpkg::Options::=--force-confold",
                    "termux-services", "pulseaudio", "pipewire", "cava"], check=True)

    helper = Path(__file__).with_name("eidolon-audio")
    install(HELPER, helper.read_bytes(), 0o700)
    install(STATE / "android-sles.pa",
            (f"load-module module-sles-sink sink_name=eidolon_android rate=48000\n"
             f"load-module module-native-protocol-unix socket={RUNTIME}/android/native\n"
             "set-default-sink eidolon_android\n").encode())
    install(HOME / ".config/eidolon/cava.conf",
            b"[general]\nframerate = 30\n\n[input]\nmethod = pulse\nsource = eidolon_quest.monitor\n",
            preserve=True)

    client = HOME / ".config/pulse/client.conf"
    old = client.read_text() if client.is_file() else ""
    server = f"default-server = unix:{RUNTIME}/client/native"
    if not re.search(r"(?m)^\s*default-server\s*=", old):
        install(client, (old.rstrip() + "\n" + server + "\nautospawn = no\n").lstrip("\n").encode())
    elif server not in old.splitlines():
        print(f"既存の PulseAudio 接続先を使用します。Eidolon 音声を使う場合は {server} を設定してください。")

    LOG.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not SERVICE.exists():
        install(SERVICE / "down", b"")
    install(SERVICE / "run",
            f"#!{BIN}/sh\nexec 2>&1\nexec {HELPER} run\n".encode(), 0o700)
    install(SERVICE / "log/run",
            f"#!{BIN}/sh\nexec {BIN}/svlogd -tt {LOG}\n".encode(), 0o700)
    install(SERVICE / "check",
            (f"#!{BIN}/sh\ncase \"$({HELPER} status)\" in\n"
             "  'eidolon-audio-v1 idle'|'eidolon-audio-v1 playing') exit 0 ;;\n"
             "  *) exit 1 ;;\nesac\n").encode(), 0o700)
    subprocess.run([BIN / "bash", "-c",
                    '. "$PREFIX/etc/profile.d/start-services.sh"; '
                    'for i in {1..15}; do [[ -p "$SVDIR/eidolon-audio/supervise/control" ]] && break; sleep 1; done; '
                    'sv-enable eidolon-audio && sv -w 35 start "$SVDIR/eidolon-audio"'], check=True)
    add_launcher(args.catalog.expanduser())
    subprocess.run([HELPER, "status"], check=True)


if __name__ == "__main__":
    main()

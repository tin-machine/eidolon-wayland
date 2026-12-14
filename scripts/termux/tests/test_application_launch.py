"""NX10: 任意argvの実PTY実行、起動失敗の分離、leaseに属する一時定義の回収。"""
import errno
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import pty
import select
import socket
import subprocess
import sys
import tempfile
import termios
import threading
import time
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / 'eidolon-session.py'
spec = importlib.util.spec_from_file_location('application_launcher', SCRIPT)
launcher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(launcher)


class ApplicationLaunchTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='eidolon-app-')
        self.addCleanup(self.temp.cleanup)
        self.home, self.nonce = Path(self.temp.name), 'a' * 16
        self.script = self.home / '日本語 app; name.py'
        self.script.write_text('import json,os,sys\nprint(json.dumps(dict(args=sys.argv[1:], cwd=os.getcwd(), tty=os.isatty(0), pid=os.getpid(), terminal=os.environ.get("EIDOLON_TERMINAL_ID"))))\nsys.exit(7)\n')
        self.app = dict(id='custom', label='Custom', mode='terminal', executable=self.script.name,
                        interpreter=sys.executable, args=['space arg', '日本語', '', '$(touch sentinel)', ';touch sentinel'], cwd='.')
        self.catalog = launcher.LauncherCatalog(self.home)

    def prepare(self):
        return Path(launcher.prepare(self.home, self.nonce)['socket']).parent

    def test_selected_target_checks_revision_and_temporary_keeps_argv(self):
        selected = self.catalog.launch_definition(dict(kind='temporary', definition=self.app))
        self.assertEqual(selected['args'], self.app['args'])
        self.assertIsNone(self.catalog.path)
        self.catalog.save('launcher.toml', None, self.app)
        self.assertEqual(self.catalog.launch_definition(dict(kind='registered', revision=self.catalog.revision, id='custom')), selected)
        (self.home / 'launcher.toml').write_text('schema = 1\napps = []\n')
        with self.assertRaisesRegex(launcher.CatalogError, 'CATALOG_CHANGED'):
            self.catalog.launch_definition(dict(kind='registered', revision=self.catalog.revision, id='custom'))
        with self.assertRaisesRegex(launcher.CatalogError, 'GUI_NOT_VERIFIED'):
            self.catalog.launch_definition(dict(kind='temporary', definition={**self.app, 'mode': 'gui'}))

    def test_registered_multicall_name_is_preserved_for_executable_and_interpreter(self):
        directory = self.prepare()
        alias = self.home / 'env'
        binary = Path(sys.executable).resolve()
        alias.symlink_to(binary)
        for interpreted in (False, True):
            with self.subTest(interpreted=interpreted):
                app = {**self.app, 'args': ['arg']}
                if interpreted:
                    app['interpreter'] = alias.name
                    expected = [str(alias), str(self.script), 'arg']
                else:
                    del app['interpreter']
                    app['executable'] = alias.name
                    expected = [str(alias), 'arg']
                launcher.terminal_application_write(directory, '1', app)
                with patch.object(launcher.os, 'execve') as execute, patch.object(launcher.os, 'chdir'):
                    launcher.terminal_shell(self.home, self.nonce, '1', 'application')
                path, argv, _ = execute.call_args.args
                self.assertEqual(path, str(binary))
                self.assertEqual(argv, expected)

    def test_stage_is_private_exclusive_and_creator_cleanup_removes_it(self):
        directory = self.prepare()
        launcher.terminal_application_write(directory, '1', self.app)
        path = directory / 'a-1.json'
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        with self.assertRaises(FileExistsError):
            launcher.terminal_application_write(directory, '1', self.app)
        self.assertEqual(launcher.terminal_application_read(directory, '1')['args'], self.app['args'])
        self.assertFalse(launcher.cleanup(self.home, self.nonce)['cleaned'])
        self.assertTrue(launcher.cleanup(self.home, self.nonce, creator=True)['cleaned'])
        self.assertFalse(directory.exists())

    def test_stage_symlink_and_mismatched_nonce_are_never_consumed(self):
        directory = self.prepare()
        path = directory / 'a-1.json'
        path.symlink_to(self.script)
        with self.assertRaises(OSError): launcher.terminal_application_read(directory, '1', consume=True)
        self.assertTrue(self.script.exists())
        path.unlink()
        launcher.terminal_application_write(directory, '1', self.app)
        value = json.loads(path.read_bytes())
        value['nonce'] = 'b' * 16
        path.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, 'TERMINAL_INVALID'):
            launcher.cleanup(self.home, self.nonce, creator=True)
        self.assertTrue(path.exists())
        self.assertTrue((directory / 'owner.json').exists())

    def test_registered_app_failure_preserves_pty_and_reports_status_and_usage(self):
        directory = self.prepare()
        launcher.terminal_application_write(directory, '12', self.app)
        channel = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
        channel.settimeout(3)
        channel.bind(str(directory / 'm'))
        master, slave = pty.openpty()
        source = (f'import importlib.util,pathlib,sys; s=importlib.util.spec_from_file_location("launcher",{str(SCRIPT)!r});'
                  'm=importlib.util.module_from_spec(s);s.loader.exec_module(m);'
                  f'm.TERMUX_HOME=pathlib.Path({str(self.home)!r});m._direct_exec_supported=True;'
                  f'sys.exit(m.supervised_terminal_application(pathlib.Path({str(self.home)!r}),{self.nonce!r},"12"))')
        def terminal():
            os.setsid()
            fcntl.ioctl(0, termios.TIOCSCTTY, 0)
        child = subprocess.Popen([sys.executable, '-c', source], stdin=slave, stdout=slave, stderr=slave,
                                 preexec_fn=terminal, close_fds=True)
        os.close(slave)
        output = bytearray()
        try:
            registration = json.loads(channel.recv(2048))
            self.assertNotEqual(registration['pid'], child.pid)
            self.assertEqual(registration['terminal_id'], '12')
            deadline = time.monotonic() + 4
            while True:
                self.assertLess(time.monotonic(), deadline)
                if select.select([master], [], [], .05)[0]:
                    try: data = os.read(master, 8192)
                    except OSError as error:
                        if error.errno == errno.EIO: break
                        raise
                    if not data: break
                    output.extend(data)
            self.assertEqual(child.wait(timeout=2), 7)
            lines = output.decode().strip().splitlines()
            self.assertIn('終了コード 7', lines[-2])
            self.assertIn('最大RSS', lines[-1])
            self.assertIn('累積CPU', lines[-1])
            result = json.loads(lines[0])
            self.assertEqual(result, dict(args=self.app['args'], cwd=str(self.home), tty=True, pid=registration['pid'], terminal='12'))
            self.assertFalse((directory / 'a-12.json').exists())
            self.assertFalse((self.home / 'sentinel').exists())
            command = launcher.terminal_command(directory, 'foot', '12', application=True)
            self.assertIn('--hold', command)
            self.assertIn('--no-wait', command)
            self.assertIn('terminal-app', command)
            self.assertNotIn('space arg', command)
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=2)
            os.close(master)
            channel.close()
        self.assertTrue(launcher.cleanup(self.home, self.nonce, creator=True)['cleaned'])

    def supervise(self, *, stop_pending=False, spawn_fails=False, compression=None):
        read, write = os.pipe()
        events, threads = [], []
        directory = self.home / '.eidolon' / ('s-' + self.nonce)
        def send(kind, **fields):
            os.write(write, (json.dumps(dict(type=kind, nonce=self.nonce, **fields), ensure_ascii=False) + '\n').encode())
        def application(terminal, request, definition):
            send('open_terminal_v2', schema=1, session='1', terminal_id=terminal, request_id=request,
                 target=dict(kind='temporary', definition=definition))
        def emit(value):
            events.append(value)
            if value['type'] == 'prepared': send('inspect_tools', mode='foot')
            elif value['type'] == 'tools':
                if compression is None:
                    send('start_terminal_v1', schema=1, session='1', terminal_id='1', mode='foot')
                else:
                    send('start_application_v1', schema=1, session='1', terminal_id='1', mode='foot',
                         target=dict(kind='temporary', definition={**self.app, 'waypipe_compression': compression}))
            elif value['type'] == 'terminal_opened':
                if value['request_id'] is None:
                    if stop_pending:
                        application('2', '100', self.app)
                        def stop():
                            deadline = time.monotonic() + 2
                            while not (self.home / 'client-pid').exists() and time.monotonic() < deadline: time.sleep(.005)
                            send('stop')
                        thread = threading.Thread(target=stop)
                        threads.append(thread)
                        thread.start()
                    else:
                        invalid = ({**self.app, 'executable': 'absent'} if compression is None
                                   else {**self.app, 'waypipe_compression': 'none'})
                        application('2', '100', invalid)
                elif value['request_id'] == '100':
                    self.assertEqual(value['error'], 'PATH_MISSING' if compression is None else 'TRANSFER_MODE_MISMATCH')
                    self.assertEqual(value['ordinal'], 1)
                    leader = next(event['child']['pid'] for event in events if event['type'] == 'child_started')
                    os.kill(leader, 0)
                    application('3', '101', self.app)
                else: send('stop')
        def factory(mode, nonce, **options):
            self.assertEqual(options, {} if compression is None else {'compression': compression})
            return [sys.executable, '-c', f'import socket,time;s=socket.socket(socket.AF_UNIX);s.bind({str(directory / "f")!r});time.sleep(30)']
        def command(directory, mode, terminal, **options):
            if options.get('application') and spawn_fails: return ['/nonexistent/eidolon-test-footclient']
            source = (f'import os,time;open({str(self.home / "client-pid")!r},"w").write(str(os.getpid()));time.sleep(30)'
                      if options.get('application') and stop_pending else 'pass')
            return [sys.executable, '-c', source]
        try:
            with patch.object(launcher, 'inspect_tools', return_value={'mode': 'foot'}), patch.object(launcher, 'terminal_command', side_effect=command):
                result = launcher.supervise(self.home, self.nonce, read, emit, lease_seconds=3, grace_seconds=.1, factory=factory)
            for thread in threads:
                thread.join(timeout=3)
                self.assertFalse(thread.is_alive())
            self.assertEqual(result['reason'], 'Stop')
            self.assertTrue(result['cleaned'], result)
            self.assertFalse(result['group_alive'])
            self.assertFalse(directory.exists())
            if stop_pending:
                client_pid = int((self.home / 'client-pid').read_text())
                with self.assertRaises(ProcessLookupError): os.kill(client_pid, 0)
            self.assertNotIn('space arg', json.dumps(events))
            return [event for event in events if event['type'] == 'terminal_opened']
        finally:
            os.close(read)
            os.close(write)

    def test_bad_definition_does_not_stop_existing_terminal_then_valid_request_is_accepted(self):
        results = self.supervise()
        self.assertEqual([result['success'] for result in results], [True, False, True])
        self.assertEqual([result['ordinal'] for result in results], [1, 1, 2])
        self.assertIsNone(results[-1]['error'])

    def test_initial_selection_sets_waypipe_compression_without_mutating_a_live_pipe(self):
        results = self.supervise(compression='lz4')
        self.assertEqual([result['success'] for result in results], [True, False, True])
        with patch.object(launcher, 'checked'):
            command = launcher.child_command('foot', self.nonce, compression='zstd')
        self.assertEqual(command[command.index('--compress') + 1], 'zstd')
        with self.assertRaises(ValueError):
            launcher.child_command('foot', self.nonce, compression='unsupported')

    def test_foot_user_config_layers_over_font_default_before_fixed_options(self):
        self.prepare()
        default_font = '--font=DejaVu Sans Mono:size=14'
        with patch.object(launcher, 'TERMUX_HOME', self.home), patch.dict(os.environ, XDG_CONFIG_HOME=''):
            args = launcher.child_command('foot', self.nonce)
            self.assertIn(default_font, args)
            self.assertNotIn('--config=/dev/null', args)
            for config_home in (self.home / '.config', self.home / 'custom settings'):
                config = config_home / 'foot/foot.ini'
                config.parent.mkdir(parents=True)
                config.write_text('[main]\ninclude=~/theme.ini\n')
                if config_home != self.home / '.config':
                    os.environ['XDG_CONFIG_HOME'] = str(config_home)
                for mode in ('foot', 'foot_fixture'):
                    args = launcher.child_command(mode, self.nonce)
                    include = '--override=include=' + str(config)
                    base = self.home / '.eidolon' / ('s-' + self.nonce) / 'foot-base.ini'
                    self.assertIn('--config=' + str(base), args)
                    self.assertEqual(base.read_bytes(), b'')
                    self.assertEqual(base.stat().st_mode & 0o777, 0o600)
                    self.assertEqual(args.count(include), 1)
                    self.assertLess(args.index(default_font), args.index(include))
                    self.assertLess(args.index(include), args.index('--override=resize-by-cells=no'))
                    self.assertLess(args.index(include), args.index('--override=tweak.max-shm-pool-size-mb=0'))

        self.assertTrue(launcher.cleanup(self.home, self.nonce, creator=True)['cleaned'])

    def test_foot_background_is_a_typed_per_client_override_for_both_palettes(self):
        directory = self.home / ('s-' + self.nonce)
        for preset, (alpha, mode) in launcher.FOOT_BACKGROUNDS.items():
            args = launcher.terminal_command(directory, 'foot', '1', background=preset)
            for section in ('dark', 'light'):
                self.assertIn(f'--override=colors-{section}.alpha={alpha}', args)
                self.assertIn(f'--override=colors-{section}.alpha-mode={mode}', args)
        self.assertFalse(any('.alpha' in arg for arg in launcher.terminal_command(directory, 'foot', '1')))
        with self.assertRaises(launcher.CatalogError):
            self.catalog.launch_definition(dict(kind='registered', revision=self.catalog.revision,
                                               id='terminal', foot_background='execute'))

    def test_footclient_spawn_failure_is_nonfatal_and_reclaims_definition(self):
        results = self.supervise(spawn_fails=True)
        self.assertFalse(results[-1]['success'])
        self.assertEqual(results[-1]['error'], 'PATH_UNAVAILABLE')

    def test_stop_during_pending_start_reaps_child_and_stage_but_not_unrelated_process(self):
        unrelated = subprocess.Popen([sys.executable, '-c', 'import time;time.sleep(30)'])
        try:
            self.supervise(stop_pending=True)
            self.assertIsNone(unrelated.poll())
        finally:
            unrelated.terminate()
            unrelated.wait(timeout=2)


if __name__ == '__main__':
    unittest.main()

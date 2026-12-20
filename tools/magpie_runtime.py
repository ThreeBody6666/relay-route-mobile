#!/usr/bin/env python3
"""Run the pinned upstream Linux engines in an isolated project HOME."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / 'runtime/linux-state'
PID_FILE = STATE / 'process.json'
PORTS = (3474, 3475)


def engines():
    manifest = json.loads((ROOT / 'runtime/linux-manifest.json').read_text())
    found = {}
    for item in manifest['files']:
        path = (ROOT / 'runtime' / item['path']).resolve(strict=True)
        if not path.is_relative_to((ROOT / 'runtime/bin').resolve()):
            raise ValueError('Runtime path escapes bin directory')
        with path.open('rb') as stream:
            actual = hashlib.file_digest(stream, 'sha256').hexdigest()
        if actual != item['sha256']:
            raise ValueError('Runtime checksum mismatch: ' + path.name)
        found[item['name']] = path
    return found['magpie'], found['bun']


def identity(pid):
    # Field 22 (starttime) prevents a recycled PID from being signalled.
    text = Path(f'/proc/{pid}/stat').read_text()
    return text[text.rindex(')') + 2:].split()[19]


def current():
    try:
        record = json.loads(PID_FILE.read_text())
        pid = int(record['pid'])
        if identity(pid) != record['starttime']:
            return None
        expected = (ROOT / 'runtime/bin/magpie-0.1.6858').resolve()
        # proot may expose its ELF loader as /proc/PID/exe. Verify the exact
        # intended engine argv and start time instead of rejecting that loader.
        argv = Path(f'/proc/{pid}/cmdline').read_bytes().split(b'\0')
        if os.fsencode(expected) not in argv or b'web' not in argv:
            return None
        return record
    except (OSError, ValueError, KeyError, TypeError):
        return None


def environment(bun):
    home = STATE / 'home'
    temp = STATE / 'tmp'
    for directory in (home, temp): directory.mkdir(parents=True, mode=0o700, exist_ok=True)
    settings = home / '.config/magpie/settings.json'
    settings.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    if not settings.exists():
        with open(settings, 'x', opener=lambda name, flags: os.open(name, flags, 0o600)) as stream:
            json.dump({'gatewayMode': 'off', 'signInLinkOnly': True,
                       'noAutoUpdate': True, 'noAutoDownload': True}, stream)
    # Do not inherit CODEX_HOME, agent credentials, library paths or host tokens.
    return {'HOME': str(home), 'PATH': '/usr/local/bin:/usr/bin:/bin',
            'XDG_CONFIG_HOME': str(home / '.config'), 'XDG_CACHE_HOME': str(home / '.cache'),
            'XDG_DATA_HOME': str(home / '.local/share'), 'XDG_STATE_HOME': str(home / '.local/state'),
            'TMPDIR': str(temp), 'MAGPIE_BUN': str(bun), 'MAGPIE_NO_KEYCHAIN': '1',
            'MAGPIE_NO_ACCOUNTS': '0', 'DO_NOT_TRACK': '1', 'NO_COLOR': '1', 'MAGPIE_DRAIN': '3s'}


def key():
    STATE.mkdir(parents=True, mode=0o700, exist_ok=True)
    path = STATE / 'web-key'
    try:
        value = path.read_text().strip()
    except FileNotFoundError:
        value = secrets.token_hex(32)
        with open(path, 'x', opener=lambda name, flags: os.open(name, flags, 0o600)) as stream:
            stream.write(value + '\n')
    if len(value) != 64 or any(c not in '0123456789abcdef' for c in value):
        raise ValueError('Invalid saved management key; retained without replacement')
    return value


def stop():
    record = current()
    if record is None:
        print('No matching Magpie process is running.')
        return
    os.kill(record['pid'], signal.SIGTERM)
    print('Stop requested for the verified Magpie process.')


def start():
    engine, bun = engines()
    if current() is not None: raise ValueError('This project runtime is already running')
    for port in PORTS:
        with socket.socket() as sock: sock.bind(('127.0.0.1', port))
    env = environment(bun)
    for setting in ('noAutoUpdate', 'noAutoDownload'):
        subprocess.run([str(engine), 'settings', 'set', setting, 'true'], env=env,
                       cwd=env['HOME'], check=True, timeout=20, stdout=subprocess.DEVNULL)
    probe = subprocess.run([str(bun), '-e', "console.log('MAGPIE_JS_READY')"], env=env,
                           cwd=env['HOME'], capture_output=True, text=True, timeout=10)
    if probe.returncode or 'MAGPIE_JS_READY' not in probe.stdout:
        raise ValueError('Bun JavaScript self-check failed; provider plugins are unavailable')
    env.update(MAGPIE_WEB_KEY=key(), MAGPIE_ADDR=f'127.0.0.1:{PORTS[1]}')
    child = subprocess.Popen([str(engine), 'web', '--addr', f'127.0.0.1:{PORTS[0]}', '--no-open'],
                             env=env, cwd=env['HOME'], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, start_new_session=True)
    def request_stop(signum, frame):
        if child.poll() is None: child.terminate()
    previous = {s: signal.signal(s, request_stop) for s in (signal.SIGINT, signal.SIGTERM)}
    PID_FILE.write_text(json.dumps({'pid': child.pid, 'starttime': identity(child.pid)}))
    PID_FILE.chmod(0o600)
    try:
        print('Magpie foreground runtime; close with Ctrl-C or the stop command.', flush=True)
        for line in child.stdout:
            if 'magpie web on' in line and f'127.0.0.1:{PORTS[0]}/?k=' in line:
                print(f'Management http://127.0.0.1:{PORTS[0]}/ ; gateway http://127.0.0.1:{PORTS[1]}/v1', flush=True)
                print('To obtain the private sign-in link, run: python3 tools/magpie_runtime.py login-url', flush=True)
        code = child.wait()
        return 0 if code in (-signal.SIGTERM, 128 + signal.SIGTERM,
                             -signal.SIGINT, 128 + signal.SIGINT) else code
    finally:
        if child.poll() is None:
            child.terminate()
            try: child.wait(timeout=10)
            except subprocess.TimeoutExpired: child.kill(); child.wait(timeout=5)
        # Remove only this supervisor's verified process record.
        try:
            if json.loads(PID_FILE.read_text()).get('pid') == child.pid: PID_FILE.unlink()
        except (OSError, ValueError): pass
        child.stdout.close()
        for signum, handler in previous.items(): signal.signal(signum, handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('start', 'status', 'stop', 'check', 'login-url'))
    action = parser.parse_args().action
    if action == 'start': return start()
    if action == 'stop': stop()
    elif action == 'status': print('Running' if current() else 'Stopped')
    elif action == 'check':
        engine, bun = engines()
        print('Pinned engines verified:', engine.name, bun.name)
    elif action == 'login-url':
        if current() is None: raise ValueError('Start the runtime first')
        print(f'http://127.0.0.1:{PORTS[0]}/?k={key()}')
    return 0


if __name__ == '__main__':
    try: sys.exit(main())
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print('Magpie runtime:', error, file=sys.stderr)
        sys.exit(1)

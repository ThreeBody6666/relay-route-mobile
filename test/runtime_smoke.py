#!/usr/bin/env python3
"""Exercise the actual upstream engine and provider host without real accounts."""
import argparse
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]


def free_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--android', action='store_true')
    args = parser.parse_args()
    if args.android:
        engine = ROOT / 'runtime/android/lib/arm64-v8a/libmagpie.so'
        bun = ROOT / 'runtime/android/lib/arm64-v8a/libbun.so'
    else:
        engine = ROOT / 'runtime/bin/magpie-0.1.6858'
        bun = ROOT / 'runtime/bin/bun-1.4.2'
    with tempfile.TemporaryDirectory(prefix='magpie-smoke-') as folder:
        home = Path(folder)
        config = home / '.config/magpie'
        config.mkdir(parents=True)
        temp = home / 'tmp'
        temp.mkdir()
        env = {'PATH': '/usr/local/bin:/usr/bin:/bin', 'HOME': folder, 'XDG_CONFIG_HOME': str(home / '.config'),
               'XDG_CACHE_HOME': str(home / '.cache'), 'TMPDIR': str(temp),
               'MAGPIE_NO_ACCOUNTS': '0', 'MAGPIE_NO_KEYCHAIN': '1',
               'DO_NOT_TRACK': '1', 'MAGPIE_BUN': str(bun), 'NO_COLOR': '1',
               'NO_PROXY': 'localhost,127.0.0.1', 'no_proxy': 'localhost,127.0.0.1'}

        def command(*command_args, timeout=35):
            result = subprocess.run([str(engine), *command_args], env=env, cwd=home,
                                    capture_output=True, text=True, timeout=timeout)
            if result.returncode:
                raise AssertionError(f'CLI {command_args}: {result.returncode}: '
                                     + (result.stdout + result.stderr)[-3000:])
            return result.stdout

        command('settings', 'set', 'noAutoUpdate', 'true')
        command('settings', 'set', 'noAutoDownload', 'true')
        js = subprocess.run([str(bun), '-e', "console.log('MAGPIE_JS_READY')"], env=env,
                            cwd=home, capture_output=True, text=True, timeout=10)
        js_ok = js.returncode == 0 and 'MAGPIE_JS_READY' in js.stdout
        print('Bun script self-check:', 'PASS' if js_ok else f'FAILED ({js.returncode})', flush=True)
        if js_ok:
            command('plugin', 'add', str(ROOT / 'test/provider-fixture.mjs'), timeout=60)
            (config / 'plugin-auth.json').write_text(json.dumps({
                'mobile-fixture': {'type': 'api', 'key': 'TEST_ONLY'}
            }))
            print('PASS real upstream plugin add', flush=True)
        web_port, proxy_port = free_port(), free_port()
        while proxy_port == web_port:
            proxy_port = free_port()
        key = secrets.token_hex(32)
        env.update(MAGPIE_ADDR=f'127.0.0.1:{proxy_port}', MAGPIE_WEB_KEY=key)
        base = f'http://127.0.0.1:{web_port}'
        child = subprocess.Popen([str(engine), 'web', '--addr', f'127.0.0.1:{web_port}', '--no-open'],
                                 env=env, cwd=home, stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, text=True)
        announced = threading.Event()

        def drain():
            # Never persist or print the management credential.
            for line in child.stdout:
                if 'magpie web on' in line and f'{base}/?k={key}' in line:
                    announced.set()

        reader = threading.Thread(target=drain, daemon=True)
        reader.start()
        try:
            assert announced.wait(25), 'Child did not announce its own management address'
            assert child.poll() is None
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
            try:
                opener.open(base + '/api/providers', timeout=10)
            except urllib.error.HTTPError as error:
                assert error.code == 401, error.code
            else:
                raise AssertionError('Unauthenticated management API was accepted')
            with opener.open(base + '/?k=' + key, timeout=10) as response:
                assert response.status == 200
                assert len(response.read()) > 10000
            print('PASS management key exchange, cookie and real upstream UI', flush=True)
            responses = {}
            for path in ('/api/providers', '/api/plugins'):
                with opener.open(base + path, timeout=25) as response:
                    assert response.status == 200
                    responses[path] = json.loads(response.read())
                print('PASS management endpoint', path, flush=True)
            if js_ok:
                for attempt in range(30):
                    providers = json.dumps(responses['/api/providers'])
                    if 'mobile-fixture' in providers and 'fixture-model' in providers:
                        break
                    time.sleep(0.3)
                    with opener.open(base + '/api/providers', timeout=10) as response:
                        responses['/api/providers'] = json.loads(response.read())
                else:
                    raise AssertionError('Provider not discovered: ' + json.dumps(responses['/api/plugins'])[:6000])
                print('PASS provider and model discovered from running JavaScript plugin', flush=True)
                body = json.dumps({'model': 'mobile-fixture/fixture-model', 'stream': False,
                                   'messages': [{'role': 'user', 'content': 'fixture only'}]}).encode()
                request = urllib.request.Request(f'http://127.0.0.1:{proxy_port}/v1/chat/completions',
                    data=body, headers={'Content-Type': 'application/json', 'Authorization': 'Bearer magpie'})
                with opener.open(request, timeout=25) as response:
                    reply = json.loads(response.read())
                assert reply['choices'][0]['message']['content'] == 'MAGPIE_PROVIDER_PLUGIN_OK', reply
                print('PASS gateway -> provider JS fetch hook -> completion', flush=True)
                print('No real account, model request or quota was used.', flush=True)
            else:
                print('Android core HTTP verified; provider JavaScript NOT verified.', flush=True)
        finally:
            child.terminate()
            try:
                child.wait(timeout=10)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait(timeout=5)
            reader.join(timeout=2)
            child.stdout.close()
            print('PASS temporary engine stopped', flush=True)


if __name__ == '__main__':
    main()

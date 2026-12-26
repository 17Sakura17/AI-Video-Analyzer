"""Isolated HTTP/fragment restart probes. No platform credentials, brokers or external media."""
import hashlib
import json
import os
import runpy
import sys
import shutil
import signal
import subprocess
import tempfile
import threading
import time
import uuid
from urllib.request import urlopen
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / 'server/target'
TOOL = shutil.which(os.getenv('IT_YTDLP', 'yt-dlp'))
TOTAL = 25 * 65536
CUT = TOTAL * 4 // 5


def fixtures():
    data = (ROOT / 'client/public/lessons/once.mp4').read_bytes()
    # Pad the bundled MP4 with a valid free-space box for an exact 80% block boundary.
    n = TOTAL - len(data)
    assert n >= 8
    (media / 'test.mp4').write_bytes(data + n.to_bytes(4, 'big') + b'free' + bytes(n - 8))
    encode = ['ffmpeg', '-loglevel', 'error', '-i', 'test.mp4', '-t', '6', '-vf', 'scale=160:-2',
              '-r', '10', '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p',
              '-g', '10', '-keyint_min', '10', '-sc_threshold', '0']
    subprocess.run(encode + ['-c:a', 'aac', '-f', 'hls', '-hls_list_size', '0', '-hls_time', '1', 'index.m3u8'],
                   cwd=media, check=True)
    subprocess.run(encode + ['-an', '-f', 'dash', '-seg_duration', '1', 'index.mpd'], cwd=media, check=True)


class Origin(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_HEAD(self):
        self.serve(False)

    def do_GET(self):
        self.serve(True)

    def serve(self, body):
        name = self.path.removeprefix('/')
        if '/' in name or not (media / name).is_file():
            return self.send_error(404)
        data = (media / name).read_bytes()
        start = self.headers.get('Range')
        if body:
            requests.append((name, start, self.headers.get('If-Range')))
        if pause == name and name != 'test.mp4':
            waiting.set()
            release.wait(50)
            return
        offset = int(start[6:].split('-')[0]) if start and allow_range else 0
        self.send_response(206 if offset else 200)
        if offset:
            self.send_header('Content-Range', f'bytes {offset}-{len(data)-1}/{len(data)}')
        self.send_header('Content-Length', str(len(data) - offset))
        self.send_header('ETag', '"' + hashlib.sha256(data).hexdigest() + '"')
        self.send_header('Content-Type', {'.mp4': 'video/mp4', '.m3u8': 'application/vnd.apple.mpegurl',
                         '.mpd': 'application/dash+xml'}.get(Path(name).suffix, 'application/octet-stream'))
        self.end_headers()
        if body:
            try:
                if pause == name and name == 'test.mp4':
                    self.wfile.write(data[:CUT])
                    waiting.set()
                    release.wait(50)
                else:
                    self.wfile.write(data[offset:])
            except (BrokenPipeError, ConnectionResetError):
                pass


def run(task, url, attempt, limit=10_000_000):
    fmt = 'bv' if url.endswith('.mpd') else 'b'
    return subprocess.Popen(['java', '-cp', classpath, 'com.example.server.utils.DownloadRestartProbe',
                             str(root), TOOL, address + url, fmt], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            env=dict(os.environ, TEST_ID=task.name, TEST_ATTEMPT=str(attempt), TEST_LIMIT=str(limit)),
                            text=True)


def finish(task, url, attempt, limit=10_000_000):
    p = run(task, url, attempt, limit)
    log = p.communicate(timeout=40)[0]
    assert p.returncode == 0, log
    count = int(log.split('finished=')[1].splitlines()[0])
    return count, (task / (task.name + '.mp4')).read_bytes()


def interrupt(task, url, at, crash=False):
    global pause
    pause = at
    waiting.clear()
    release.clear()
    p = run(task, url, 1)
    try:
        for _ in range(600):
            if p.poll() is not None:
                raise AssertionError(p.communicate()[0])
            if waiting.is_set() and (task / 'resume.json').exists():
                parts = json.loads((task / 'resume.json').read_text())['files']
                if parts and (url != 'test.mp4' or next(iter(parts.values()))[0] == CUT):
                    break
            time.sleep(.05)
        else:
            sizes = {f.name: f.stat().st_size for f in task.glob('*')}
            raise AssertionError((at, requests[-10:], sizes, (task / 'resume.json').read_text()))
        child = int((task / '.writer').read_text().split()[0])
        if crash:
            p.kill()
            p.wait()
            duplicate = run(task, url, 2)
            duplicate.communicate(timeout=20)
            assert duplicate.returncode == 4  # orphan still holds the workspace
        os.kill(child, signal.SIGKILL)
        assert p.wait(timeout=10) != 0
    finally:
        pause = None
        release.set()
        if p.poll() is None:
            p.kill()
            p.wait()
    requests.clear()
    return int((task / 'bytes-1').read_text())


def cases():
    global allow_range
    direct = 'test.mp4'
    data = (media / direct).read_bytes()
    for mode in ('range', 'no-range', 'changed', 'corrupt', 'jvm'):
        task = root / str(uuid.uuid4())
        (media / direct).write_bytes(data)
        allow_range = True
        assert interrupt(task, direct, direct, mode == 'jvm') == CUT
        allow_range = mode != 'no-range'
        if mode == 'changed':
            (media / direct).write_bytes(data[:-1] + b'X')
        if mode == 'corrupt':
            with next(task.glob('*.part')).open('r+b') as part:
                part.write(b'BAD')
        delta = TOTAL - CUT if mode in ('range', 'jvm') else TOTAL
        count, result = finish(task, direct, 2, delta)
        assert count == delta and result == (media / direct).read_bytes(), (mode, count, requests)
        ranges = [r for r in requests if r[1]]
        if mode in ('range', 'no-range', 'jvm'):
            assert ranges and ranges[0][1] == f'bytes={CUT}-' and ranges[0][2], requests
        else:
            assert not ranges, requests
        print(mode, 'first', CUT, 'retry', count, 'same content', flush=True)
        if mode == 'range':
            requests.clear()
            assert finish(task, direct, 3) == (0, result) and not requests

    for url, at, suffix in [('index.m3u8', 'index4.ts', '.ts'), ('index.mpd', 'chunk-stream0-00005.m4s', '.m4s')]:
        total, whole = finish(root / str(uuid.uuid4()), url, 1)
        task = root / str(uuid.uuid4())
        first = interrupt(task, url, at)
        assert list(task.glob('*.ytdl'))
        count, result = finish(task, url, 2)
        segments = [f for f, *_ in requests if f.endswith(suffix)]
        assert segments[0] == at and len(segments) == 2, requests
        assert 0 < first < total and count + first == total and result == whole, (first, count, total)
        print(url, 'first', first, 'retry', count, 'remaining', segments, 'same content', flush=True)


def backend():
    """Full application crash. Only the test executable maps the TEST-NET URL to our fixture."""
    global pause
    api = runpy.run_path(str(ROOT / 'scripts/download-integration.py'))
    tool = root / 'local-yt'
    tool.write_text(f"""#!/usr/bin/env python3
import os, sys
args = sys.argv[1:]
if args[-1] != 'https://192.0.2.10/restart':
    sys.exit(2)
args[-1] = {address + 'test.mp4'!r}
args[args.index('-f')+1] = 'b'
os.execv({TOOL!r}, [{TOOL!r}, '--proxy', '', '--force-generic-extractor',
                   '--no-resize-buffer', '--buffer-size', '256K', *args])
""")
    tool.chmod(0o700)
    env = api['backend_env'](str(root), tool)
    env['DOWNLOAD_DAILY_BYTES'] = str(TOTAL)
    pause = 'test.mp4'
    with (TARGET / 'resume-backend.log').open('wb') as log:
        app = api['start'](env, str(root), log)
        try:
            token = api['login']()
            task = str(uuid.UUID(api['submit'](token, 'restart')['importTaskId']))
            folder = root / 'downloads' / task
            for _ in range(600):
                state = folder / 'resume.json'
                if state.exists() and any(p[0] == CUT for p in json.loads(state.read_text())['files'].values()):
                    break
                time.sleep(.1)
            else:
                raise AssertionError(api['request']('/media/imports/' + task, token)['event'])
            time.sleep(.6)
            assert int((folder / 'bytes-1').read_text()) == CUT
            child = int((folder / '.writer').read_text().split()[0])
            app.kill()
            app.wait()
            os.kill(child, signal.SIGKILL)
            pause = None
            release.set()
            requests.clear()
            then = time.monotonic()
            app = api['start'](env, str(root), log)
            assert api['submit'](token, 'restart')['importTaskId'] == task
            saved = api['wait'](token, task, {'COMPLETED', 'FAILED'}, 210)
            assert saved.get('mediaId'), saved['event']
            playback = api['request']('/media/playback?id=' + str(saved['mediaId']), token)
            assert playback.startswith('http://127.0.0.1:29000/')
            with urlopen(playback, timeout=10) as stream:
                assert stream.read() == (media / 'test.mp4').read_bytes()
            assert any(h == f'bytes={CUT}-' for _, h, _ in requests), requests
            for _ in range(50):
                if not folder.exists():
                    break
                time.sleep(.1)
            assert not folder.exists()
            # Read the disposable test ledger across midnight as well.
            sql = (f"SELECT t.attempts, t.download_observed, SUM(d.used_bytes) FROM video_tasks t "
                   f"JOIN download_daily d USING(user_id) WHERE task_id='{task}' GROUP BY t.task_id")
            result = subprocess.check_output(['docker', 'compose', '-f', 'scripts/compose.integration.yml', 'exec',
                                              '-T', 'mysql', 'mysql', '-utest', '-ptest-only', '-NB',
                                              'ai_video_analyzer_it', '-e', sql], text=True)
            assert list(map(int, result.split())) == [2, TOTAL - CUT, TOTAL], result
            print(f'Spring Boot restarted, recovered original task in {time.monotonic()-then:.1f}s. '
                  f'Attempts=2, resumed={TOTAL-CUT}, billed={TOTAL}, MinIO identical, directory removed.')
        finally:
            release.set()
            if app.poll() is None:
                app.terminate()
                try:
                    app.wait(timeout=35)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait()


if __name__ == '__main__':
    assert TOOL and os.name == 'posix' and __debug__
    classpath = os.pathsep.join([str(TARGET / 'test-classes'), str(TARGET / 'classes'),
                                 (TARGET / 'test-classpath.txt').read_text().strip()])
    requests, pause, allow_range = [], None, True
    waiting, release = threading.Event(), threading.Event()
    with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(('127.0.0.1', 0), Origin) as server:
        root = Path(directory)
        media = root / 'media'
        media.mkdir()
        fixtures()
        address = f'http://127.0.0.1:{server.server_port}/'
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            subprocess.run([TOOL, '--version'], check=True)
            if '--backend' in sys.argv:
                backend()
            else:
                cases()
        finally:
            server.shutdown()

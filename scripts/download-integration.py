"""Linux/macOS, disposable compose.integration services only. Uses a local fake yt-dlp, no platform calls."""
import json
import os
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

BASE = 'http://127.0.0.1:29090'
AUTH = '/media/imports/'
DAILY = '今日下载流量额度不足'


def request(route, token=None, method='GET', body=None, status=200):
    headers = {'Authorization': 'Bearer ' + token} if token else {}
    if body:
        headers['Content-Type'] = 'application/json'
    data = json.dumps(body).encode() if body else None
    try:
        response = urlopen(Request(BASE + route, data, headers, method=method), timeout=10)
    except HTTPError as error:
        response = error
    with response:
        payload = json.load(response)
        assert response.status == status, (route, response.status, payload)
        return payload['data'] if status == 200 else payload['message']


def login():
    body = {'username': 'it' + uuid.uuid4().hex[:8], 'password': 'Test' + uuid.uuid4().hex[:12] + '!'}
    request('/user/register', method='POST', body=body)
    return request('/user/login', method='POST', body=body)['token']


def submit(token, name, status=200):
    # TEST-NET-1. The injected downloader below never opens a network connection.
    route = '/media/upload-url?' + urlencode({'url': 'https://192.0.2.10/' + name})
    return request(route, token, 'POST', status=status)


def wait(token, task, stages, seconds=50):
    for _ in range(seconds * 4):
        receipt = request(AUTH + task, token)
        if receipt['event']['stage'] in stages:
            return receipt
        time.sleep(.25)
    raise AssertionError(receipt)


def verify():
    user, other = login(), login()
    first = submit(user, 'slow')['importTaskId']
    assert submit(user, 'slow')['importTaskId'] == first
    wait(user, first, {'CONSUMING'})
    queued = submit(user, 'small')['importTaskId']
    wait(user, queued, {'WAITING_DOWNLOAD'})
    third = submit(user, 'third')['importTaskId']
    assert submit(user, 'new', 429) == '当前用户待处理下载任务已达上限'
    request(AUTH + third, other, 'DELETE', status=404)
    request(AUTH + third, user, 'DELETE')
    assert submit(user, 'new', 429) == '下载请求过于频繁，请稍后重试'
    with urlopen(Request(BASE + AUTH + first + '/events',
                         headers={'Authorization': 'Bearer ' + user}), timeout=10) as stream:
        assert stream.headers.get_content_type() == 'text/event-stream'
        request(AUTH + first, user, 'DELETE')
        assert '下载已取消' in stream.read().decode()
    assert wait(user, first, {'FAILED'})['event']['message'] == '下载已取消'
    saved = wait(user, queued, {'COMPLETED'})
    assert saved['mediaId'] and submit(user, 'small')['mediaId'] == saved['mediaId']
    over = submit(other, 'oversized')['importTaskId']
    assert wait(other, over, {'FAILED'})['event']['message'] == DAILY
    assert submit(other, 'again', 429) == DAILY
    print('HTTP/SSE passed: duplicate, deferred, pending, rate, cancellation, ownership, save, reuse, overrun')


def start(env, directory, log):
    app = subprocess.Popen(['java', '-Xmx512m', '-Djava.io.tmpdir=' + directory, '-jar',
                            'server/target/AI-Video-Analyzer.jar'], stdout=log, stderr=log, env=env)
    try:
        for _ in range(180):
            if app.poll() is not None:
                raise RuntimeError('Startup failed. See server/target/download-integration.log')
            try:
                request('/health')
                return app
            except OSError:
                time.sleep(.5)
        raise TimeoutError('startup')
    except BaseException:
        app.kill()
        app.wait()
        raise


def backend_env(directory, tool):
    env = {k: os.environ[k] for k in ('PATH', 'HOME', 'JAVA_HOME') if k in os.environ}
    env.update(DB_URL='jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?useSSL=false&allowPublicKeyRetrieval=true',
               DB_USERNAME='test', DB_PASSWORD='test-only', REDIS_HOST='127.0.0.1', REDIS_PORT='26379',
               REDIS_PASSWORD='test-only', MINIO_ENDPOINT='http://127.0.0.1:29000', MINIO_ACCESS_KEY='test-user',
               MINIO_SECRET_KEY='test-only', ROCKETMQ_NAME_SERVER='127.0.0.1:29876', SERVER_PORT='29090',
               SILICONFLOW_API_KEY='test-only', SILICONFLOW_BASE_URL='http://127.0.0.1:29091/v1',
               YTDLP_PATH=str(tool), DOWNLOAD_DIR=str(Path(directory) / 'downloads'), DOWNLOAD_DAILY_BYTES='100', DOWNLOAD_DEFER_SECONDS='1',
               TASK_RESEND_MS='500', DOWNLOAD_REFILL_PER_MINUTE='1', QDRANT_ENABLED='false')
    return env


def main():
    with tempfile.TemporaryDirectory() as directory:
        tool = Path(directory) / 'fake-yt-dlp'
        tool.write_text("""#!/usr/bin/env python3
import os, sys, time
from pathlib import Path
out = Path(sys.argv[sys.argv.index('-o')+1])
name = sys.argv[-1].split('/')[-1]
marker = Path(__file__).with_name('attempt')
if name == 'small' or (name == 'restart' and marker.exists()):
    out.write_bytes(bytes(50))
elif name == 'tail':
    out.write_bytes(bytes(40))
else:
    parent = os.getppid()
    Path(str(out)+'.part').write_bytes(bytes(102 if name == 'oversized' else 20))
    if name == 'restart':
        marker.touch()
    for _ in range(450):
        if parent != os.getppid():
            break
        time.sleep(.1)
""")
        tool.chmod(0o700)
        env = backend_env(directory, tool)
        with open('server/target/download-integration.log', 'wb') as log:
            app = start(env, directory, log)
            try:
                verify()
                if '--restart' in sys.argv:
                    token = login()
                    task = submit(token, 'restart')['importTaskId']
                    for _ in range(300):
                        if (Path(directory) / 'attempt').exists():
                            break
                        time.sleep(.1)
                    else:
                        raise TimeoutError('first attempt')
                    time.sleep(1)  # allow the 20-byte observation to commit
                    app.kill()
                    app.wait()
                    then = time.monotonic()
                    print('Killed test worker after 20 bytes. Waiting for durable recovery.')
                    app = start(env, directory, log)
                    assert submit(token, 'restart')['importTaskId'] == task
                    assert wait(token, task, {'COMPLETED'}, 180)['mediaId']
                    elapsed = time.monotonic() - then
                    # 20 bytes persisted before the crash + 50 after it. 40 more cannot fit.
                    last = submit(token, 'tail')['importTaskId']
                    assert wait(token, last, {'FAILED'})['event']['message'] == DAILY
                    print(f'Recovered same task in {elapsed:.1f}s. Daily balance survived restart.')
            finally:
                app.terminate()
                try:
                    app.wait(timeout=35)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait()


if __name__ == '__main__':
    main()

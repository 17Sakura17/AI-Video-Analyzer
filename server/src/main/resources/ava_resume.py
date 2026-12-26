"""Private before_dl hook. yt-dlp still owns requests, byte ranges, fragment indices and merging."""
import hashlib
import json
import os
import threading
from pathlib import Path

from yt_dlp.networking import HEADRequest, Request
from yt_dlp.postprocessor.common import PostProcessor


def _atomic(path, data):
    tmp = path.with_name(path.name + '.tmp')
    tmp.write_text(data, encoding='ascii')
    tmp.replace(path)


def _digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def _representation(ydl, fmt):
    """Validate the selected representation again on every attempt. Never persist a URL or headers."""
    protocol = fmt.get('protocol')
    headers = fmt.get('http_headers') or {}
    url = fmt.get('url')
    identity = [protocol, fmt.get('format_id'), fmt.get('vcodec'), fmt.get('acodec')]
    if fmt.get('is_live') or not url:
        return None
    if protocol in ('http', 'https'):
        with ydl.urlopen(HEADRequest(url, headers=headers)) as r:
            size = r.headers.get('Content-Length')
            validator = r.headers.get('ETag', '')
            if not validator or validator.startswith('W/'):
                validator = r.headers.get('Last-Modified')
            if not validator or not size or not size.isdigit() or int(size) == 0:
                return None
            fmt['_ava_length'] = int(size)
            fmt['http_headers'] = {**headers, 'If-Range': validator}
            return identity + [validator, size]
    if protocol in ('m3u8', 'm3u8_native'):
        playlist = fmt.get('hls_media_playlist_data')
        if not playlist:
            with ydl.urlopen(Request(url, headers=headers)) as r:
                if r.url != url:
                    return None
                playlist = r.read().decode('utf-8')
            fmt['hls_media_playlist_data'] = playlist
        # Resume only immutable, independently downloadable VOD segments.
        if '#EXT-X-ENDLIST' in playlist and not any(
                tag in playlist for tag in ('#EXT-X-MAP', '#EXT-X-KEY', '#EXT-X-BYTERANGE')):
            return identity + [url, playlist]
    if protocol == 'http_dash_segments' and isinstance(fmt.get('fragments'), list):
        return identity + [fmt.get('fragment_base_url'), fmt['fragments']]
    return None


class AvaResumePP(PostProcessor):
    def run(self, info):
        self.out = Path(os.environ['AVA_OUTPUT'])
        self.counter = self.out.parent / ('bytes-' + os.environ['AVA_ATTEMPT'])
        self.lock = threading.RLock()
        self.total = 0
        self.hashes = {}
        self.parts = {}
        self.state = self.out.parent / 'resume.json'
        formats = info.get('requested_formats') or [info]
        self.source = None
        try:
            keys = [_representation(self._downloader, f) for f in formats]
            if all(keys) and not info.get('is_live'):
                self.source = _digest([info.get('extractor_key'), info.get('id'), keys])
        except Exception:
            # Some CDNs reject HEAD. Do not inhibit a normal, fresh yt-dlp download.
            self.write_debug('No stable source validator; starting clean')
        self._prepare()
        self._downloader.add_progress_hook(self._progress)
        # Scope the byte counter to this one CLI instance, after extraction and manifest checks.
        self.open_response = self._downloader.urlopen
        self._downloader.urlopen = self._open
        return [], info

    def _prepare(self):
        try:
            saved = json.loads(self.state.read_text(encoding='ascii'))
            if self.source and saved['source'] == self.source and isinstance(saved['files'], dict):
                self.parts = saved['files']
        except (OSError, ValueError, KeyError, TypeError):
            pass
        for path in self.out.parent.glob(self.out.stem + '.*'):
            if path.name.endswith('.ytdl'):
                continue
            # A fragment in flight has no committed .ytdl index. Request that fragment again.
            expected = self.parts.get(path.name)
            if (path != self.out and '.part-Frag' not in path.name and expected
                    and self._stamp(path) == expected):
                continue
            path.unlink()
            self.parts.pop(path.name, None)
            self.hashes.pop(path, None)
        for cursor in self.out.parent.glob(self.out.stem + '.*.ytdl'):
            if not cursor.with_suffix('.part').exists():
                cursor.unlink()
        self._save()

    def _stamp(self, path):
        cursor = path.with_suffix('.ytdl')
        index = None
        if path.suffix == '.part' and cursor.exists():
            index = hashlib.sha256(cursor.read_bytes()).hexdigest()
        length = path.stat().st_size
        offset, digest = self.hashes.get(path, (0, hashlib.sha256()))
        if length < offset:
            offset, digest = 0, hashlib.sha256()
        with path.open('rb') as stream:
            stream.seek(offset)
            while offset < length:
                block = stream.read(min(1024 * 1024, length - offset))
                if not block:
                    raise OSError('Short download checkpoint')
                digest.update(block)
                offset += len(block)
        self.hashes[path] = offset, digest
        return [length, digest.hexdigest(), index]

    def _save(self):
        _atomic(self.state, json.dumps({'source': self.source, 'files': self.parts}))

    def _progress(self, event):
        if not self.source:
            return
        expected = event['info_dict'].get('_ava_length')
        if expected and event['status'] == 'finished' and event.get('downloaded_bytes', event.get('total_bytes')) != expected:
            # HttpFD can treat a 416 response within 100 bytes of EOF as complete.
            self.state.unlink(missing_ok=True)
            raise OSError('Inconsistent HTTP representation length')
        path = Path(event.get('tmpfilename') or event['filename'])
        with self.lock:
            if event['status'] == 'finished':
                path = Path(event['filename'])
            elif event.get('fragment_index') is not None:
                return  # The native .ytdl cursor advances after this hook, not before it.
            if path.is_file() and path != self.out:
                self.parts[path.name] = self._stamp(path)
                self._save()

    def _open(self, request):
        # At the next request the previous fragment and cursor have both been flushed.
        with self.lock:
            if self.source:
                for cursor in self.out.parent.glob(self.out.stem + '.*.ytdl'):
                    part = cursor.with_suffix('.part')
                    if part.is_file() and part.stat().st_size and not any(part.parent.glob(part.name + '-Frag*')):
                        self.parts[part.name] = self._stamp(part)
                        self._save()
        response = self.open_response(request)
        read = response.read

        def counted(amt=None):
            block = read(amt)
            # Native HttpFD reads sized blocks. Metadata, manifests and key reads use read().
            if block and amt is not None:
                with self.lock:
                    self.total += len(block)
                    _atomic(self.counter, str(self.total))
            return block

        response.read = counted
        return response

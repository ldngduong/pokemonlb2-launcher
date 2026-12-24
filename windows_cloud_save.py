"""Windows launcher Google sign-in and durable melonDS battery save sync."""

from binascii import crc_hqx
from contextlib import closing, contextmanager
import ctypes
from ctypes import wintypes
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import ssl
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
from urllib.request import build_opener, HTTPSHandler, HTTPRedirectHandler, Request
import webbrowser

import certifi

from launcher_language import tr


ORIGIN = 'https://save.duongle.dev'
SIZE = 512 * 1024
REVISION = re.compile(r'[0-9a-f]{32}\Z')
DIGEST = re.compile(r'[0-9a-f]{64}\Z')


class CloudError(OSError):
    def __init__(self, status, code):
        self.status = status
        text = {
            'oauth_unconfigured': tr("Máy chủ đang chờ cấu hình Google."),
            'sign_in_required': tr("Phiên đã hết hạn. Hãy đăng nhập lại bằng Google."),
            'save_has_changed': tr("Tiến trình cloud vừa thay đổi. Hãy kiểm tra và chọn lại save."),
        }.get(code, tr("Cloud save tạm thời không khả dụng (HTTP {}).", status))
        super().__init__(text)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def valid_save(data):
    if len(data) != SIZE:
        return False
    for base in (0, 0x26000):
        blocks = ((0x25F00, 0x94, 0x25FA2), (0x18400, 0x9EC, 0x18DEE))
        if all(crc_hqx(data[base + start:base + start + size], 0xFFFF) ==
               int.from_bytes(data[base + check:base + check + 2], 'little') for start, size, check in blocks):
            return True
    return False


def game_save(rom):
    if not rom:
        raise OSError(tr("Hãy tải ROM trước khi phục hồi hoặc tải save."))
    rom = Path(rom)
    with rom.open('rb') as file:
        header = file.read(16)
    if header[:12].rstrip(b'\0 ') != b'LEGEND B2' or not header[12:].startswith(b'IRE'):
        raise OSError(tr("Cloud save chỉ dùng với ROM Pokémon Legend Black 2."))
    return rom.with_suffix('.sav')


def snapshot(path, require_valid=True):
    if not path.exists():
        return None
    with path.open('rb') as file:
        before = os.fstat(file.fileno())
        maximum = SIZE if require_valid else 2 * SIZE
        data = file.read(maximum + 1)
        after = os.fstat(file.fileno())
    named = path.stat()
    if (before.st_size, before.st_mtime_ns, before.st_ino) != (after.st_size, after.st_mtime_ns, after.st_ino) or (
            after.st_size, after.st_mtime_ns, after.st_ino) != (named.st_size, named.st_mtime_ns, named.st_ino):
        raise OSError(tr("Save đang được ghi. Hãy thử lại sau khi game lưu xong."))
    if len(data) > maximum or (require_valid and not valid_save(data)):
        raise OSError(tr("Tệp chưa phải save hợp lệ của Pokémon Black 2."))
    return data


def write_save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(prefix='save-', suffix='.tmp', dir=path.parent, delete=False) as stream:
        temp = Path(stream.name)
        try:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        except BaseException:
            stream.close()
            temp.unlink(missing_ok=True)
            raise
    try:
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


class Blob(ctypes.Structure):
    _fields_ = [('size', wintypes.DWORD), ('data', ctypes.POINTER(ctypes.c_ubyte))]


def dpapi(value, protect):
    crypt = ctypes.WinDLL('crypt32', use_last_error=True)
    free = ctypes.WinDLL('kernel32', use_last_error=True).LocalFree
    free.argtypes, free.restype = [wintypes.HLOCAL], wintypes.HLOCAL
    function = crypt.CryptProtectData if protect else crypt.CryptUnprotectData
    function.argtypes = [ctypes.POINTER(Blob), ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                         ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(Blob)]
    function.restype = wintypes.BOOL
    buffer = ctypes.create_string_buffer(value)
    source = Blob(len(value), ctypes.cast(buffer, ctypes.POINTER(ctypes.c_ubyte)))
    output = Blob()
    if not function(ctypes.byref(source), None, None, None, None, 1, ctypes.byref(output)):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        return ctypes.string_at(output.data, output.size)
    finally:
        free(ctypes.cast(output.data, wintypes.HLOCAL))


class OAuthReceiver(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        path = urlsplit(self.path)
        if path.path != '/oauth/finish' or self.headers.get('Host') != f'127.0.0.1:{self.server.server_port}':
            self.send_error(404)
            return
        query = parse_qs(path.query)
        claim = query.get('claim', [''])[0]
        error = query.get('error', [''])[0]
        if not re.fullmatch(r'[A-Za-z0-9_-]{43}', claim) and error not in {'google', 'cancelled'}:
            self.send_error(400)
            return
        self.server.claim = claim
        body = b'''<!doctype html><html lang="vi"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Pok&eacute;mon Legend Black 2</title><style>
body{margin:0;min-height:100vh;background:#101010;color:#fff;display:grid;place-items:center;font:16px system-ui}
main{padding:32px;margin:24px;border-radius:18px;border:1px solid #414141;background:#181818}
p{color:#d0d0d0;line-height:1.5}h1{margin:0;font-size:26px}
</style><main><h1>Pok&eacute;mon Legend Black 2</h1>
<p>&#272;&atilde; quay v&#7873; launcher. B&#7841;n c&oacute; th&#7875; &#273;&oacute;ng tab n&agrave;y.</p></main></html>'''
        self.send_response(200)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Referrer-Policy', 'no-referrer')
        self.send_header('Content-Security-Policy', "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class WindowsCloudSave:
    def __init__(self, install_dir):
        folder = sha256(os.path.normcase(os.path.abspath(install_dir)).encode()).hexdigest()[:24]
        root = Path(os.environ['LOCALAPPDATA']) / 'PokemonLegendBlack2' / 'cloud' / folder
        root.mkdir(parents=True, exist_ok=True)
        self.database = root / 'state.sqlite3'
        self.opener = build_opener(NoRedirect(), HTTPSHandler(context=ssl.create_default_context(cafile=certifi.where())))
        with self.db() as db:
            db.execute('PRAGMA journal_mode=WAL')
            db.executescript('''
                CREATE TABLE IF NOT EXISTS auth (slot INTEGER PRIMARY KEY, sealed BLOB NOT NULL);
                CREATE TABLE IF NOT EXISTS saves (
                    account TEXT PRIMARY KEY, revision TEXT DEFAULT '0', digest TEXT DEFAULT '',
                    status TEXT DEFAULT '', pending BLOB
                );
                CREATE TABLE IF NOT EXISTS watch (
                    slot INTEGER PRIMARY KEY, generation TEXT NOT NULL, account TEXT NOT NULL,
                    path TEXT NOT NULL, pid INTEGER NOT NULL, digest TEXT NOT NULL, follows INTEGER NOT NULL
                );
            ''')

    @contextmanager
    def db(self):
        with closing(sqlite3.connect(self.database, timeout=20)) as db, db:
            db.row_factory = sqlite3.Row
            yield db

    def _request(self, method, path, token=None, data=None, base=None):
        headers = {'User-Agent': 'LegendBlack2-Windows/1.0', 'Accept': 'application/json, application/octet-stream'}
        if isinstance(data, dict):
            data = json.dumps(data).encode()
            headers['Content-Type'] = 'application/json'
        elif data is not None:
            headers['Content-Type'] = 'application/octet-stream'
        if token:
            headers['Authorization'] = 'Bearer ' + token
        if base is not None:
            headers['If-Match'] = '"' + base + '"'
        try:
            with self.opener.open(Request(ORIGIN + path, data, headers, method=method), timeout=12) as response:
                return response.headers, response.read(SIZE + 1)
        except HTTPError as failure:
            with failure:
                try:
                    code = json.loads(failure.read(4096)).get('error')
                except (ValueError, AttributeError):
                    code = None
            raise CloudError(failure.code, code) from None

    @staticmethod
    def _account(db):
        row = db.execute('SELECT sealed FROM auth WHERE slot=1').fetchone()
        if row:
            try:
                return json.loads(dpapi(row['sealed'], False))
            except (OSError, ValueError):
                return None

    def account(self):
        with self.db() as db:
            return self._account(db)

    def sign_in(self):
        with HTTPServer(('127.0.0.1', 0), OAuthReceiver) as server:
            server.timeout = 1
            response = json.loads(self._request('POST', '/v1/oauth/start', data={
                'app': 'com.legendblack2.app.windows', 'redirectPort': server.server_port})[1])
            address = response['authorizationUrl']
            url = urlsplit(address)
            if url.scheme != 'https' or url.netloc != 'accounts.google.com':
                raise OSError(tr("Địa chỉ đăng nhập Google không hợp lệ."))
            server.claim = None
            if not webbrowser.open(address):
                raise OSError(tr("Không mở được trình duyệt để đăng nhập Google."))
            until = time.monotonic() + min(response['expiresIn'], 600)
            while server.claim is None and time.monotonic() < until:
                server.handle_request()
            if not server.claim:
                raise OSError(tr("Chưa hoàn thành đăng nhập Google. Hãy thử lại."))
            account = json.loads(self._request('POST', '/v1/oauth/claim', data={
                'claim': server.claim, 'proof': response['proof']})[1])
            if not DIGEST.fullmatch(account['account']):
                raise OSError(tr("Tài khoản cloud không hợp lệ."))
        with self.db() as db:
            db.execute('INSERT OR REPLACE INTO auth VALUES (1, ?)', (dpapi(json.dumps(account).encode(), True),))
            db.execute("UPDATE saves SET status='' WHERE account=? AND status='expired'", (account['account'],))

    def sign_out(self):
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            account = self._account(db)
            db.execute('DELETE FROM auth WHERE slot=1')
        if not account:
            return True
        try:
            self._request('POST', '/v1/logout', account['token'], {})
            return True
        except CloudError as failure:
            return failure.status == 401
        except OSError:
            return False

    @staticmethod
    def _state(db, account):
        return db.execute('SELECT * FROM saves WHERE account=?', (account,)).fetchone()

    def status(self, account):
        with self.db() as db:
            state = self._state(db, account['account'])
        if not state:
            return tr("Sẵn sàng tự đồng bộ khi bạn lưu trong game.")
        return {
            'expired': tr("Phiên hết hạn. Hãy đăng nhập lại."),
            'conflict': tr("Có hai tiến trình khác nhau. Hãy chọn bản muốn giữ."),
            'invalid': tr("Save chờ đồng bộ không hợp lệ. Save trong máy vẫn còn."),
        }.get(state['status']) or (tr("Có save đang chờ đồng bộ.") if state['pending'] else tr("Save đã đồng bộ."))

    def track(self, path, pid, baseline, account):
        generation = secrets.token_hex(16)
        digest = sha256(baseline).hexdigest() if baseline else ''
        current = account['account']
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            state = self._state(db, current)
            follows = not state or state['revision'] == '0' or digest == state['digest'] or (
                state['pending'] is not None and digest == sha256(state['pending']).hexdigest())
            db.execute('INSERT OR REPLACE INTO watch VALUES (1, ?, ?, ?, ?, ?, ?)',
                       (generation, current, str(path), pid, digest, int(follows)))
        return generation

    def tracked(self):
        with self.db() as db:
            return db.execute('SELECT * FROM watch WHERE slot=1').fetchone()

    def _observe(self, track, data):
        digest = sha256(data).hexdigest()
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            latest = db.execute('SELECT * FROM watch WHERE generation=?', (track['generation'],)).fetchone()
            account = self._account(db)
            if not latest or not account or latest['account'] != account['account'] or latest['digest'] == digest:
                return
            db.execute('INSERT OR IGNORE INTO saves(account) VALUES (?)', (track['account'],))
            db.execute("UPDATE saves SET pending=?, status=CASE WHEN ? THEN status ELSE 'conflict' END WHERE account=?",
                       (data, track['follows'], track['account']))
            db.execute('UPDATE watch SET digest=? WHERE generation=?', (digest, track['generation']))

    def watch_game(self, generation):
        track = self.tracked()
        if not track or track['generation'] != generation:
            return
        path = Path(track['path'])
        candidate = stable = None
        try:
            while process_running(track['pid']):
                time.sleep(2)
                try:
                    info = path.stat()
                    signature = (info.st_size, info.st_mtime_ns, info.st_ino)
                    if signature != stable:
                        data = snapshot(path)
                        if data is not None and data == candidate:
                            self._observe(track, data)
                            stable = signature
                        candidate = data
                except OSError:
                    candidate = None
            data = snapshot(path)
            if data is not None:
                self._observe(track, data)
        except OSError:
            pass  # Leave a malformed file untouched. The previous queued save remains available.
        finally:
            with self.db() as db:
                db.execute('DELETE FROM watch WHERE generation=?', (generation,))

    def _upload(self, account, data, base):
        result = json.loads(self._request('PUT', '/v1/save', account['token'], data, base)[1])
        if not REVISION.fullmatch(result['revision']) or sha256(data).hexdigest() != result['digest']:
            raise OSError(tr("Phản hồi đồng bộ save không hợp lệ."))
        return result['revision']

    def push(self):
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            account = self._account(db)
            state = self._state(db, account['account']) if account else None
            if not state or not state['pending'] or state['status']:
                return
            try:
                revision = self._upload(account, state['pending'], state['revision'])
            except CloudError as failure:
                reason = {401: 'expired', 409: 'conflict', 422: 'invalid'}.get(failure.status)
                if not reason:
                    raise
                db.execute('UPDATE saves SET status=? WHERE account=?', (reason, account['account']))
            else:
                self._record(db, account, revision, state['pending'])

    def _record(self, db, account, revision, data):
        db.execute('INSERT OR REPLACE INTO saves VALUES (?, ?, ?, ?, NULL)',
                   (account['account'], revision, sha256(data).hexdigest(), ''))

    def latest(self):
        account = self.account()
        if not account:
            raise OSError(tr("Chưa kết nối tài khoản Google."))
        try:
            headers, data = self._request('GET', '/v1/save', account['token'])
        except CloudError as failure:
            if failure.status == 404:
                return None
            raise
        revision = headers.get('ETag', '').strip('"')
        if not REVISION.fullmatch(revision) or not valid_save(data) or sha256(data).hexdigest() != headers.get('X-Save-SHA256'):
            raise OSError(tr("Mã kiểm tra save cloud không khớp."))
        return revision, data

    def choose(self, account_id, path, local, remote, backup_dir, restore):
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            account = self._account(db)
            if not account or account['account'] != account_id or snapshot(path, require_valid=not restore) != local:
                raise OSError(tr("Tài khoản hoặc save trong máy vừa thay đổi. Hãy kiểm tra lại."))
            if restore:
                current = self.latest()
                if current is None or remote is None or current[0] != remote[0]:
                    raise OSError(tr("Cloud vừa thay đổi. Hãy kiểm tra lại save."))
                revision, data = current
                if local is not None and local != data:
                    backup = Path(backup_dir) / f'before-cloud-{sha256(local).hexdigest()[:16]}.sav'
                    if not backup.exists():
                        write_save(backup, local)
                write_save(path, data)
            else:
                if local is None:
                    raise OSError(tr("Máy này chưa có tệp save hợp lệ."))
                data = local
                revision = self._upload(account, data, remote[0] if remote else '0')
            self._record(db, account, revision, data)


def process_running(pid):
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel.OpenProcess.restype = wintypes.HANDLE
    kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    kernel.WaitForSingleObject.restype = wintypes.DWORD
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    handle = kernel.OpenProcess(0x100000, False, pid)  # SYNCHRONIZE
    if not handle:
        return False
    try:
        return kernel.WaitForSingleObject(handle, 0) == 258  # WAIT_TIMEOUT
    finally:
        kernel.CloseHandle(handle)


def run_cloud_watch(install_dir, generation):
    if not REVISION.fullmatch(generation):
        return
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
    kernel.CreateMutexW.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    handle = kernel.CreateMutexW(None, False, 'Local\\LegendBlack2Cloud-' + generation)
    if not handle:
        return
    try:
        if ctypes.get_last_error() == 183:  # ERROR_ALREADY_EXISTS
            return
        cloud = WindowsCloudSave(install_dir)
        finished = threading.Event()

        def watch():
            try:
                cloud.watch_game(generation)
            finally:
                finished.set()

        threading.Thread(target=watch, daemon=True).start()
        delay = 4
        while not finished.is_set():
            try:
                cloud.push()
                delay = 4
            except (OSError, sqlite3.Error, ValueError):
                delay = min(60, delay * 2)
            finished.wait(delay)
        try:
            cloud.push()
        except (OSError, sqlite3.Error, ValueError):
            pass  # The durable queue is retried by the launcher when it starts again.
    finally:
        kernel.CloseHandle(handle)

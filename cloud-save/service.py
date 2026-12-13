"""Private Legend Black 2 battery saves. Run behind the HTTPS tunnel with Gunicorn."""

from binascii import crc_hqx
from contextlib import closing, contextmanager
from hashlib import sha256
import base64
import html
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import time
from urllib.error import URLError
from urllib.parse import parse_qs, urlencode, urlparse
from urllib.request import Request, urlopen


SAVE_SIZE = 512 * 1024
FLOW_TTL = 600
SESSION_TTL = 30 * 86400
APPS = {'com.legendblack2.app', 'com.legendblack2.app.qa'}
WINDOWS_APP = 'com.legendblack2.app.windows'
TOKEN = re.compile(r'[A-Za-z0-9_-]{43}\Z')
REVISION = re.compile(r'[0-9a-f]{32}\Z')
GOOGLE_AUTH = 'https://accounts.google.com/o/oauth2/v2/auth'
GOOGLE_TOKEN = 'https://oauth2.googleapis.com/token'
GOOGLE_USERINFO = 'https://openidconnect.googleapis.com/v1/userinfo'
OAUTH_STYLE = '''
:root { color-scheme: dark; font-family: system-ui, sans-serif; }
* { box-sizing: border-box; }
body { margin: 0; min-height: 100vh; min-height: 100svh; display: grid; place-items: center;
       padding: 24px; color: #fafafa; background: #0a0a0a; }
body.wallpaper { background: linear-gradient(125deg, #080808b3, #080808d9),
                  url('/assets/launcher-background.jpg') center / cover; }
main { width: min(100%, 432px); padding: clamp(26px, 6vw, 38px); border: 1px solid #414141;
       border-radius: 22px; background: #121212f2; box-shadow: 0 20px 65px #0009; }
.mark { width: 48px; height: 48px; display: grid; place-items: center; border-radius: 50%;
        border: 1px solid #595959; font-size: 24px; background: #202020; }
.game { color: #bbb; margin: 23px 0 8px; font-size: .88rem; font-weight: 600; }
h1 { margin: 0; font-size: clamp(1.55rem, 5vw, 2rem); letter-spacing: -.035em; line-height: 1.15; }
p { margin: 12px 0 23px; color: #d0d0d0; line-height: 1.55; }
a { display: flex; justify-content: space-between; gap: 12px; text-decoration: none;
    padding: 14px 18px; border-radius: 12px; color: #101010; background: #f5f5f5; font-weight: 700; }
a:hover { background: #dedede; }
a:focus-visible { outline: 2px solid #fafafa; outline-offset: 4px; }
'''.encode()


class Failure(Exception):
    def __init__(self, status, reason):
        self.status, self.reason = status, reason


class R2:
    def __init__(self, account, access, secret, bucket):
        import boto3
        from botocore.config import Config

        if not re.fullmatch(r'[0-9a-f]{32}', account) or not access or not secret or not bucket:
            raise ValueError('Incomplete R2 configuration')
        self.bucket = bucket
        self.client = boto3.client('s3', endpoint_url=f'https://{account}.r2.cloudflarestorage.com',
                                   aws_access_key_id=access, aws_secret_access_key=secret, region_name='auto',
                                   config=Config(connect_timeout=3, read_timeout=5, retries={'total_max_attempts': 1},
                                                 request_checksum_calculation='when_required',
                                                 response_checksum_validation='when_required'))

    def put(self, key, data):
        self.client.put_object(Bucket=self.bucket, Key=key, Body=data, ContentType='application/octet-stream',
                               CacheControl='private, no-store')

    def get(self, key):
        with closing(self.client.get_object(Bucket=self.bucket, Key=key)['Body']) as body:
            return body.read(SAVE_SIZE + 1)

    def delete(self, key):
        self.client.delete_object(Bucket=self.bucket, Key=key)


def token_hash(value):
    if not isinstance(value, str) or not TOKEN.fullmatch(value):
        raise Failure('400 Bad Request', 'invalid_token')
    return sha256(value.encode('ascii')).hexdigest()


def save_is_valid(data):
    if len(data) != SAVE_SIZE:
        return False
    for base in (0, 0x26000):
        blocks = ((0x25F00, 0x94, 0x25FA2), (0x18400, 0x9EC, 0x18DEE))
        if all(crc_hqx(data[base + start:base + start + size], 0xFFFF) ==
               int.from_bytes(data[base + check:base + check + 2], 'little') for start, size, check in blocks):
            return True
    return False


class Service:
    def __init__(self, root, base_url, client_id, client_secret, storage, exchange=None):
        origin = urlparse(base_url)
        if origin.scheme != 'https' or not origin.hostname or origin.path not in ('', '/') or any(
            (origin.username, origin.password, origin.query, origin.fragment, origin.params)
        ):
            raise ValueError('PUBLIC_BASE_URL must be an HTTPS origin')
        self.callback = base_url.rstrip('/') + '/oauth/google/callback'
        self.client_id, self.client_secret = client_id, client_secret
        self.storage = storage
        self.exchange = exchange or self.google_identity
        local_background = Path(__file__).with_name('launcher-background.jpg')
        self.wallpaper = local_background if local_background.is_file() else Path(__file__).resolve().parents[1] / 'assets/wallpaper.jpg'
        root = Path(root)
        root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.db_path = root / 'saves.sqlite3'
        with self.db() as db:
            db.execute('PRAGMA journal_mode=WAL')
            db.executescript('''
                CREATE TABLE IF NOT EXISTS flows (
                    state TEXT PRIMARY KEY, proof TEXT UNIQUE NOT NULL, app TEXT NOT NULL,
                    verifier TEXT NOT NULL, created INTEGER NOT NULL, claim TEXT,
                    subject TEXT, email TEXT, name TEXT
                );
                CREATE INDEX IF NOT EXISTS flows_created ON flows(created);
                CREATE TABLE IF NOT EXISTS sessions (
                    token TEXT PRIMARY KEY, subject TEXT NOT NULL, email TEXT NOT NULL, expires INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS saves (
                    subject TEXT NOT NULL, revision TEXT PRIMARY KEY, digest TEXT NOT NULL,
                    object_key TEXT NOT NULL, created INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS save_history ON saves(subject);
                CREATE TABLE IF NOT EXISTS pending_delete (object_key TEXT PRIMARY KEY);
            ''')
            if 'name' not in {column['name'] for column in db.execute('PRAGMA table_info(flows)')}:
                db.execute('ALTER TABLE flows ADD COLUMN name TEXT')

    @contextmanager
    def db(self):
        with closing(sqlite3.connect(self.db_path, timeout=5)) as db, db:
            db.row_factory = sqlite3.Row
            yield db

    def google_identity(self, code, verifier):
        fields = urlencode(dict(code=code, code_verifier=verifier, client_id=self.client_id,
                                client_secret=self.client_secret, redirect_uri=self.callback,
                                grant_type='authorization_code')).encode()
        with urlopen(Request(GOOGLE_TOKEN, fields, headers={'Accept': 'application/json'}), timeout=8) as result:
            access = json.load(result)['access_token']
        with urlopen(Request(GOOGLE_USERINFO, headers={'Authorization': 'Bearer ' + access}), timeout=8) as result:
            user = json.load(result)
        subject, email = user.get('sub'), user.get('email')
        if not isinstance(subject, str) or not subject or not isinstance(email, str) or user.get('email_verified') is not True:
            raise ValueError('Google account has no verified email')
        name = user.get('name')
        return subject, email, name.strip()[:120] if isinstance(name, str) else ''

    def start(self, app, port=None):
        if app == WINDOWS_APP and type(port) is int and 1024 <= port <= 65535:
            destination = f'http://127.0.0.1:{port}/oauth/finish'
        elif app in APPS and port is None:
            destination = app + '://cloud/finish'
        else:
            raise Failure('400 Bad Request', 'invalid_app')
        if not self.client_id or not self.client_secret:
            raise Failure('503 Service Unavailable', 'oauth_unconfigured')
        state, proof, verifier = (secrets.token_urlsafe(32) for _ in range(3))
        now = int(time.time())
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            db.execute('DELETE FROM flows WHERE created <= ?', (now - FLOW_TTL,))
            if db.execute('SELECT COUNT(*) FROM flows WHERE created > ?', (now - 60,)).fetchone()[0] >= 120:
                raise Failure('429 Too Many Requests', 'try_later')
            db.execute('INSERT INTO flows(state, proof, app, verifier, created) VALUES (?, ?, ?, ?, ?)',
                       (token_hash(state), token_hash(proof), destination, verifier, now))
        challenge = base64.urlsafe_b64encode(sha256(verifier.encode('ascii')).digest()).rstrip(b'=').decode()
        query = urlencode(dict(client_id=self.client_id, redirect_uri=self.callback, response_type='code',
                               scope='openid email profile', state=state, prompt='select_account',
                               code_challenge=challenge, code_challenge_method='S256'))
        return {'authorizationUrl': GOOGLE_AUTH + '?' + query, 'proof': proof, 'expiresIn': FLOW_TTL}

    def finish_google(self, query):
        state = token_hash(query.get('state', [''])[0])
        now = int(time.time())
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            flow = db.execute('SELECT * FROM flows WHERE state=? AND created>? AND verifier<>?',
                              (state, now - FLOW_TTL, '')).fetchone()
            if not flow:
                raise Failure('400 Bad Request', 'expired_oauth_flow')
            db.execute('UPDATE flows SET verifier=? WHERE state=?', ('', state))
        code = query.get('code', [''])[0]
        destination = flow['app']
        if destination in APPS:  # Flows created just before a running service was upgraded.
            destination += '://cloud/finish'
        if query.get('error') or not code or len(code) > 4096:
            return destination + '?error=cancelled'
        try:
            subject, email, name = self.exchange(code, flow['verifier'])
        except (URLError, ValueError, KeyError, OSError):
            return destination + '?error=google'
        claim = secrets.token_urlsafe(32)
        with self.db() as db:
            db.execute('UPDATE flows SET claim=?, subject=?, email=?, name=? WHERE state=?',
                       (token_hash(claim), subject, email, name, state))
        return destination + '?' + urlencode({'claim': claim})

    def claim(self, proof, claim):
        now = int(time.time())
        token = secrets.token_urlsafe(32)
        with self.db() as db:
            db.execute('BEGIN IMMEDIATE')
            flow = db.execute('SELECT * FROM flows WHERE proof=? AND claim=? AND created>?',
                              (token_hash(proof), token_hash(claim), now - FLOW_TTL)).fetchone()
            if not flow:
                raise Failure('400 Bad Request', 'invalid_oauth_claim')
            db.execute('DELETE FROM flows WHERE state=?', (flow['state'],))
            db.execute('DELETE FROM sessions WHERE expires<=?', (now,))
            db.execute('INSERT INTO sessions VALUES (?, ?, ?, ?)',
                       (token_hash(token), flow['subject'], flow['email'], now + SESSION_TTL))
        return {'token': token, 'account': sha256(flow['subject'].encode()).hexdigest(),
                'email': flow['email'], 'name': flow['name'] or ''}

    def session(self, db, authorization):
        try:
            token = token_hash(authorization.removeprefix('Bearer ')) if authorization.startswith('Bearer ') else ''
        except Failure:
            token = ''
        session = db.execute('SELECT * FROM sessions WHERE token=? AND expires>?', (token, int(time.time()))).fetchone()
        if not session:
            raise Failure('401 Unauthorized', 'sign_in_required')
        return session

    @staticmethod
    def latest(db, subject):
        return db.execute('SELECT revision, digest, object_key, created FROM saves WHERE subject=? ORDER BY rowid DESC LIMIT 1',
                          (subject,)).fetchone()

    def object_call(self, method, *args):
        try:
            return getattr(self.storage, method)(*args)
        except Exception as error:
            # Provider errors can include signed request details. Keep them out of responses and logs.
            raise Failure('503 Service Unavailable', 'storage_unavailable') from error

    def upload(self, db, subject, base, data):
        if base != '0' and not REVISION.fullmatch(base):
            raise Failure('428 Precondition Required', 'save_revision_required')
        if not save_is_valid(data):
            raise Failure('422 Unprocessable Content', 'invalid_save')
        digest = sha256(data).hexdigest()
        latest = self.latest(db, subject)
        if latest and latest['digest'] == digest:
            return latest['revision'], digest
        expected = latest['revision'] if latest else '0'
        if base != expected:
            raise Failure('409 Conflict', 'save_has_changed')
        revision = secrets.token_hex(16)
        key = f'cloud-save/v1/{sha256(subject.encode()).hexdigest()}/{revision}.sav'
        self.object_call('put', key, data)
        db.execute('INSERT INTO saves VALUES (?, ?, ?, ?, ?)', (subject, revision, digest, key, int(time.time())))
        expired = db.execute('SELECT object_key FROM saves WHERE subject=? ORDER BY rowid DESC LIMIT -1 OFFSET 5',
                             (subject,)).fetchall()
        db.executemany('INSERT OR IGNORE INTO pending_delete VALUES (?)', expired)
        db.executemany('DELETE FROM saves WHERE object_key=?', expired)
        return revision, digest

    def prune(self):
        with self.db() as db:
            expired = db.execute('SELECT object_key FROM pending_delete LIMIT 1').fetchone()
        if expired:
            try:
                self.object_call('delete', expired['object_key'])
            except Failure:
                return
            with self.db() as db:
                db.execute('DELETE FROM pending_delete WHERE object_key=?', (expired['object_key'],))

    @staticmethod
    def body(env, maximum):
        size = env.get('CONTENT_LENGTH', '')
        if not size.isdigit() or len(size) > 8 or int(size) > maximum:
            raise Failure('413 Content Too Large', 'invalid_body_size')
        body = env['wsgi.input'].read(int(size))
        if len(body) != int(size):
            raise Failure('400 Bad Request', 'incomplete_body')
        return body

    def json_body(self, env):
        try:
            body = json.loads(self.body(env, 4096))
            if isinstance(body, dict):
                return body
        except (ValueError, UnicodeError):
            pass
        raise Failure('400 Bad Request', 'invalid_json')

    @staticmethod
    def login_page(result):
        error = parse_qs(urlparse(result).query).get('error', [''])[0]
        if error == 'cancelled':
            mark, title, message = '×', 'Đã hủy đăng nhập', 'Quay về launcher để tiếp tục chơi hoặc thử đăng nhập lại.'
        elif error:
            mark, title, message = '!', 'Chưa đăng nhập được', 'Quay về launcher và thử kết nối tài khoản Google lại.'
        else:
            mark, title, message = '✓', 'Đăng nhập thành công', 'Quay về launcher để đồng bộ tiến trình của bạn.'
        link = html.escape(result, quote=True)
        page = f'''<!doctype html><html lang="vi"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{title} · Pokémon Legend Black 2</title><link rel="stylesheet" href="/assets/oauth.css"></head>
<body class="wallpaper"><main><div class="mark" aria-hidden="true">{mark}</div>
<p class="game">Pokémon Legend Black 2</p><h1>{title}</h1><p>{message}</p>
<a href="{link}">Quay về launcher <span aria-hidden="true">→</span></a></main></body></html>'''
        return '200 OK', 'text/html; charset=utf-8', page.encode(), []

    def dispatch(self, env):
        path, method = env['PATH_INFO'], env['REQUEST_METHOD']
        if (method, path) == ('GET', '/health'):
            return {'status': 'ok', 'oauthConfigured': bool(self.client_id and self.client_secret)}
        if (method, path) == ('GET', '/assets/oauth.css'):
            return '200 OK', 'text/css; charset=utf-8', OAUTH_STYLE, []
        if (method, path) == ('GET', '/assets/launcher-background.jpg') and self.wallpaper.is_file():
            return '200 OK', 'image/jpeg', self.wallpaper.read_bytes(), []
        if (method, path) == ('POST', '/v1/oauth/start'):
            body = self.json_body(env)
            app = body.get('app')
            return self.start(app if isinstance(app, str) else '', body.get('redirectPort'))
        if (method, path) == ('GET', '/oauth/google/callback'):
            query = parse_qs(env.get('QUERY_STRING', ''), max_num_fields=24)
            return self.login_page(self.finish_google(query))
        if (method, path) == ('POST', '/v1/oauth/claim'):
            body = self.json_body(env)
            return self.claim(body.get('proof'), body.get('claim'))
        if (method, path) not in {('POST', '/v1/logout'), ('GET', '/v1/save'), ('PUT', '/v1/save')}:
            raise Failure('404 Not Found', 'not_found')
        data = self.body(env, SAVE_SIZE) if method == 'PUT' else None
        with self.db() as db:
            if method != 'GET':
                db.execute('BEGIN IMMEDIATE')
            session = self.session(db, env.get('HTTP_AUTHORIZATION', ''))
            subject = session['subject']
            if path == '/v1/logout':
                db.execute('DELETE FROM sessions WHERE token=?', (session['token'],))
                return {'ok': True}
            if method == 'PUT':
                revision, digest = self.upload(db, subject, env.get('HTTP_IF_MATCH', '').strip('"'), data)
            else:
                latest = self.latest(db, subject)
        if method == 'PUT':
            self.prune()
            return {'revision': revision, 'digest': digest}
        if not latest:
            raise Failure('404 Not Found', 'no_save')
        data = self.object_call('get', latest['object_key'])
        if len(data) != SAVE_SIZE or sha256(data).hexdigest() != latest['digest']:
            raise Failure('503 Service Unavailable', 'invalid_stored_save')
        return '200 OK', 'application/octet-stream', data, [
            ('ETag', '"' + latest['revision'] + '"'), ('X-Save-SHA256', latest['digest']),
            ('X-Save-Updated', str(latest['created']))]

    def __call__(self, env, respond):
        try:
            result = self.dispatch(env)
            if isinstance(result, dict):
                result = '200 OK', 'application/json', json.dumps(result).encode(), []
        except Failure as error:
            result = error.status, 'application/json', json.dumps({'error': error.reason}).encode(), []
        except ValueError:
            result = '400 Bad Request', 'application/json', b'{"error":"invalid_request"}', []
        except sqlite3.OperationalError:
            result = '503 Service Unavailable', 'application/json', b'{"error":"try_later"}', []
        status, content_type, data, extra = result
        respond(status, [('Content-Type', content_type), ('Content-Length', str(len(data))),
                         ('Cache-Control', 'no-store'), ('X-Content-Type-Options', 'nosniff'),
                         ('Referrer-Policy', 'no-referrer'),
                         ('Content-Security-Policy', "default-src 'none'; style-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'")] + extra)
        return [data]


def create_app():
    storage = R2(os.environ['R2_ACCOUNT_ID'], os.environ['R2_ACCESS_KEY_ID'],
                 os.environ['R2_SECRET_ACCESS_KEY'], os.environ['R2_BUCKET'])
    return Service(os.environ['SAVE_DATA_DIR'], os.environ['PUBLIC_BASE_URL'],
                   os.getenv('GOOGLE_CLIENT_ID', ''), os.getenv('GOOGLE_CLIENT_SECRET', ''), storage)

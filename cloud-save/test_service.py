import io
import json
import tempfile
from concurrent.futures import ThreadPoolExecutor
from unittest import TestCase
from urllib.parse import parse_qs, urlsplit

from service import Service, SAVE_SIZE, crc_hqx


class MemoryBucket:
    def __init__(self):
        self.objects = {}
        self.unavailable = False

    def put(self, key, data):
        if self.unavailable:
            raise OSError('temporary storage outage')
        self.objects[key] = data

    def get(self, key):
        return self.objects[key]

    def delete(self, key):
        self.objects.pop(key, None)


def make_save(value):
    raw = bytearray(SAVE_SIZE)
    raw[0x18400] = value
    for start, size, check in ((0x25F00, 0x94, 0x25FA2), (0x18400, 0x9EC, 0x18DEE)):
        raw[check:check + 2] = crc_hqx(raw[start:start + size], 0xFFFF).to_bytes(2, 'little')
    return bytes(raw)


class CloudSaveTest(TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.bucket = MemoryBucket()
        self.app = Service(self.temp.name, 'https://save.example', 'client', 'secret', self.bucket,
                           lambda code, verifier: (code, 'same-email@example.com', 'Test Player'))

    def request(self, method, url, body=None, token='', base=''):
        path = urlsplit(url)
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        body = body or b''
        env = dict(REQUEST_METHOD=method, PATH_INFO=path.path, QUERY_STRING=path.query,
                   CONTENT_LENGTH=str(len(body)), HTTP_AUTHORIZATION='Bearer ' + token,
                   HTTP_IF_MATCH='"' + base + '"')
        env['wsgi.input'] = io.BytesIO(body)
        response = []
        data = b''.join(self.app(env, lambda status, headers: response.extend((int(status.split()[0]), dict(headers)))))
        status, headers = response
        if headers['Content-Type'] == 'application/json':
            data = json.loads(data)
        return status, headers, data

    def flow(self):
        status, _, started = self.request('POST', '/v1/oauth/start', {'app': 'com.legendblack2.app.qa'})
        self.assertEqual(status, 200)
        query = parse_qs(urlsplit(started['authorizationUrl']).query)
        self.assertEqual(query['code_challenge_method'], ['S256'])
        return started['proof'], query['state'][0]

    def google_claim(self, state, subject):
        status, headers, page = self.request('GET', '/oauth/google/callback?state=' + state + '&code=' + subject)
        self.assertEqual(status, 200)
        self.assertEqual(headers['Cache-Control'], 'no-store')
        return page.split(b'claim=')[1].split(b'"')[0].decode()

    def login(self, subject):
        proof, state = self.flow()
        claim = self.google_claim(state, subject)
        status, _, session = self.request('POST', '/v1/oauth/claim', {'claim': claim, 'proof': proof})
        self.assertEqual(status, 200)
        return session['token']

    def test_oauth_claim_needs_both_secrets_and_is_single_use(self):
        proof, state = self.flow()
        wrong_proof, _ = self.flow()
        claim = self.google_claim(state, 'account-a')
        self.assertEqual(self.request('POST', '/v1/oauth/claim', {'claim': claim, 'proof': wrong_proof})[0], 400)
        self.assertEqual(self.request('GET', '/oauth/google/callback?state=' + state + '&code=account-a')[0], 400)
        request = {'claim': claim, 'proof': proof}
        status, _, claimed = self.request('POST', '/v1/oauth/claim', request)
        self.assertEqual(status, 200)
        self.assertEqual(claimed['name'], 'Test Player')
        self.assertEqual(self.request('POST', '/v1/oauth/claim', request)[0], 400)

    def test_windows_oauth_returns_only_to_loopback(self):
        app = 'com.legendblack2.app.windows'
        for port in (80, 65536, '8080', 'other.example'):
            self.assertEqual(self.request('POST', '/v1/oauth/start', {'app': app, 'redirectPort': port})[0], 400)
        status, _, result = self.request('POST', '/v1/oauth/start', {'app': app, 'redirectPort': 45142})
        self.assertEqual(status, 200)
        state = parse_qs(urlsplit(result['authorizationUrl']).query)['state'][0]
        status, _, result = self.request('GET', '/oauth/google/callback?state=' + state + '&code=windows-qa')
        self.assertEqual(status, 200)
        self.assertIn(b'href="http://127.0.0.1:45142/oauth/finish?claim=', result)

    def test_invalid_save_and_no_implicit_overwrite(self):
        token = self.login('account-a')
        self.assertEqual(self.request('PUT', '/v1/save', b'truncated', token, '0')[0], 422)
        self.assertEqual(self.request('PUT', '/v1/save', bytes(SAVE_SIZE), token, '0')[0], 422)
        self.assertEqual(self.request('PUT', '/v1/save', make_save(1), token)[0], 428)
        status, _, first = self.request('PUT', '/v1/save', make_save(1), token, '0')
        self.assertEqual(status, 200)
        status, _, repeated = self.request('PUT', '/v1/save', make_save(1), token, '0')
        self.assertEqual((status, repeated), (200, first))
        self.assertEqual(self.request('PUT', '/v1/save', make_save(2), token, '0')[0], 409)
        self.assertEqual(self.request('GET', '/v1/save', token=token)[2], make_save(1))

    def test_separate_google_accounts_and_logout(self):
        token = self.login('account-a')
        other = self.login('account-b')
        self.assertEqual(self.request('PUT', '/v1/save', make_save(1), token, '0')[0], 200)
        self.assertEqual(self.request('GET', '/v1/save', token=other)[0], 404)
        self.assertEqual(self.request('GET', '/v1/save')[0], 401)
        self.assertEqual(self.request('POST', '/v1/logout', token=token)[0], 200)
        self.assertEqual(self.request('GET', '/v1/save', token=token)[0], 401)
        self.assertEqual(self.request('GET', '/v1/save', token=self.login('account-a'))[2], make_save(1))

    def test_two_devices_same_account_one_wins(self):
        first = self.login('account-a')
        second = self.login('account-a')
        base = self.request('PUT', '/v1/save', make_save(1), first, '0')[2]['revision']
        with ThreadPoolExecutor(2) as pool:
            futures = [pool.submit(self.request, 'PUT', '/v1/save', make_save(i), token, base)
                       for i, token in [(2, first), (3, second)]]
        self.assertEqual(sorted(f.result()[0] for f in futures), [200, 409])
        self.assertIn(self.request('GET', '/v1/save', token=second)[2], [make_save(2), make_save(3)])

    def test_outage_keeps_head_and_retries_then_prunes_history(self):
        token = self.login('account-a')
        base = self.request('PUT', '/v1/save', make_save(1), token, '0')[2]['revision']
        self.bucket.unavailable = True
        self.assertEqual(self.request('PUT', '/v1/save', make_save(2), token, base)[0], 503)
        self.assertEqual(self.request('GET', '/v1/save', token=token)[2], make_save(1))
        self.bucket.unavailable = False
        for i in range(2, 8):
            status, _, result = self.request('PUT', '/v1/save', make_save(i), token, base)
            self.assertEqual(status, 200)
            base = result['revision']
        self.assertEqual(len(self.bucket.objects), 5)
        self.assertEqual(self.request('GET', '/v1/save', token=token)[2], make_save(7))

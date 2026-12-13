import hashlib
import json
import os
from pathlib import Path
import tempfile
from unittest import TestCase, skipUnless
from unittest.mock import patch

from test_service import make_save


@skipUnless(os.name == 'nt', 'Uses Windows DPAPI and the Windows launcher store')
class WindowsQueueTest(TestCase):
    def setUp(self):
        from windows_cloud_save import WindowsCloudSave, dpapi

        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        env = patch.dict(os.environ, {'LOCALAPPDATA': directory.name})
        env.start()
        self.addCleanup(env.stop)
        self.cloud = WindowsCloudSave(self.root / 'install')
        self.account = {'account': 'a' * 64, 'email': 'qa@example.com', 'token': 'qa'}
        sealed = dpapi(json.dumps(self.account).encode(), True)
        self.assertNotIn(b'qa@example.com', sealed)
        with self.cloud.db() as db:
            db.execute('INSERT INTO auth VALUES (1, ?)', (sealed,))
        self.assertEqual(self.cloud.account(), self.account)
        self.path = self.root / 'legend.sav'

    def test_save_queue_survives_offline_and_launcher_restart(self):
        from windows_cloud_save import WindowsCloudSave, write_save

        generation = self.cloud.track(self.path, 0, None, self.account)
        save = make_save(1)
        write_save(self.path, save)
        self.cloud.watch_game(generation)
        with patch.object(self.cloud, '_upload', side_effect=OSError('offline')):
            with self.assertRaises(OSError):
                self.cloud.push()
        restart = WindowsCloudSave(self.root / 'install')
        with patch.object(restart, '_upload', return_value='1' * 32) as send:
            restart.push()
            send.assert_called_once_with(self.account, save, '0')
        with restart.db() as db:
            row = restart._state(db, self.account['account'])
            self.assertEqual(row['revision'], '1' * 32)
            self.assertIsNone(row['pending'])
        self.assertEqual(self.path.read_bytes(), save)

    def test_restoring_cloud_preserves_previous_local_and_rejects_stale_choice(self):
        from windows_cloud_save import write_save

        local, remote = make_save(1), make_save(2)
        write_save(self.path, local)
        backups = self.root / 'backups'
        choice = ('2' * 32, remote)
        with patch.object(self.cloud, 'latest', return_value=('3' * 32, make_save(3))):
            with self.assertRaises(OSError):
                self.cloud.choose(self.account['account'], self.path, local, choice, backups, True)
        self.assertEqual(self.path.read_bytes(), local)
        with patch.object(self.cloud, 'latest', return_value=choice):
            self.cloud.choose(self.account['account'], self.path, local, choice, backups, True)
        self.assertEqual(self.path.read_bytes(), remote)
        name = 'before-cloud-' + hashlib.sha256(local).hexdigest()[:16] + '.sav'
        self.assertEqual((backups / name).read_bytes(), local)

    def test_restoring_cloud_recovers_from_a_corrupt_local_save(self):
        local, remote = b'incomplete local save', make_save(1)
        self.path.write_bytes(local)
        backups = self.root / 'backups'
        choice = ('1' * 32, remote)
        with patch.object(self.cloud, 'latest', return_value=choice):
            self.cloud.choose(self.account['account'], self.path, local, choice, backups, True)
        self.assertEqual(self.path.read_bytes(), remote)
        self.assertEqual(next(backups.glob('before-cloud-*.sav')).read_bytes(), local)

"""Tests for self-healing app-UID ownership on /root and .agyapp in bridge.py."""
import importlib.machinery
import importlib.util
import os
import shutil
import tempfile
import types
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
BRIDGE_PATH = os.path.abspath(os.path.join(HERE, '..', '..', 'main', 'assets', 'bridge.py'))


def load_bridge(home):
    os.environ['HOME'] = home
    spec = importlib.util.spec_from_loader(
        'bridge_owner_under_test',
        importlib.machinery.SourceFileLoader('bridge_owner_under_test', BRIDGE_PATH),
    )
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class AppDirOwnerTest(unittest.TestCase):
    def setUp(self):
        self._old_home = os.environ.get('HOME')
        self.home = tempfile.mkdtemp(prefix='agy_owner_')
        self.b = load_bridge(self.home)
        os.makedirs(self.b.STATE_DIR, exist_ok=True)

    def tearDown(self):
        if self._old_home is None:
            os.environ.pop('HOME', None)
        else:
            os.environ['HOME'] = self._old_home
        shutil.rmtree(self.home, ignore_errors=True)

    def test_fixes_root_and_state_dir_when_drifted(self):
        self.b._APP_UID = 10340
        stats = {
            self.b.HOME: types.SimpleNamespace(st_uid=0, st_gid=10340),
            self.b.STATE_DIR: types.SimpleNamespace(st_uid=10340, st_gid=10340),
        }
        with mock.patch.object(os, 'geteuid', return_value=0), \
             mock.patch.object(os, 'stat', side_effect=lambda p: stats[p]), \
             mock.patch.object(os, 'chown') as chown_mock:
            self.b._ensure_app_dirs_owner()
        chown_mock.assert_called_once_with(self.b.HOME, 10340, 10340)

    def test_noop_when_already_owned_by_app_uid(self):
        self.b._APP_UID = 10340
        ok = types.SimpleNamespace(st_uid=10340, st_gid=10340)
        with mock.patch.object(os, 'geteuid', return_value=0), \
             mock.patch.object(os, 'stat', return_value=ok), \
             mock.patch.object(os, 'chown') as chown_mock:
            self.b._ensure_app_dirs_owner()
        chown_mock.assert_not_called()

    def test_noop_when_not_root_or_no_app_uid(self):
        self.b._APP_UID = None
        with mock.patch.object(os, 'geteuid', return_value=0), \
             mock.patch.object(os, 'chown') as chown_mock:
            self.b._ensure_app_dirs_owner()
        chown_mock.assert_not_called()

        self.b._APP_UID = 10340
        with mock.patch.object(os, 'geteuid', return_value=10340), \
             mock.patch.object(os, 'chown') as chown_mock:
            self.b._ensure_app_dirs_owner()
        chown_mock.assert_not_called()


if __name__ == '__main__':
    unittest.main()

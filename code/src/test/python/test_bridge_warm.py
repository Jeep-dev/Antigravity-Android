"""Tests for warm spare session pooling, saved session preloading, and voice warm backoff."""
import importlib.machinery
import importlib.util
import os
import shutil
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
BRIDGE_PATH = os.path.abspath(os.path.join(HERE, '..', '..', 'main', 'assets', 'bridge.py'))


def load_bridge(home):
    os.environ['HOME'] = home
    spec = importlib.util.spec_from_loader('bridge_warm_under_test', importlib.machinery.SourceFileLoader('bridge_warm_under_test', BRIDGE_PATH))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class BridgeWarmTest(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.mkdtemp(prefix='agy_warm_')
        self.work = os.path.join(self.home, 'work')
        self.work2 = os.path.join(self.home, 'work2')
        os.makedirs(self.work, exist_ok=True)
        os.makedirs(self.work2, exist_ok=True)
        self.b = load_bridge(self.home)
        os.makedirs(self.b.STATE_DIR, exist_ok=True)
        os.makedirs(self.b.HISTORY_DIR, exist_ok=True)
        os.makedirs(os.path.dirname(self.b.TOKEN_FILE), exist_ok=True)
        with open(self.b.TOKEN_FILE, 'w') as f:
            f.write('{"token":{"access_token":"t1"}}')
        self.orig_ensure = self.b.agy.ensure
        self.orig_alive = self.b.agy.alive
        self.orig_request = self.b.agy.request
        self.orig_agy_path = self.b.agy_path
        self.orig_exists = self.b.os.path.exists
        self.orig_session_row = self.b.session_row
        self.orig_save_history = self.b.save_history
        self.b.agy.gen = 1
        self.b.agy.ready = True
        self.b.agy.ensure = lambda timeout=90: None
        self.b.agy.alive = lambda: True
        self.b.agy_path = lambda: '/fake/agy'
        self.b.save_history = lambda sid, view, cwd: None
        self.calls = []
        self.seq = 0
        self.removed = []
        self.b.remove_session_files = lambda sid, remember=True: self.removed.append((sid, remember))
        self.b.os.path.exists = lambda p: True if p == '/fake/agy' else self.orig_exists(p)

        def fake_request(method, params, timeout=60):
            self.calls.append((method, params))
            if method == 'session/new':
                self.seq += 1
                sid = 's-%d' % self.seq
                self.b.agy.primed_gen = self.b.agy.gen
                with self.b.agy.lock:
                    self.b.agy.early.setdefault(sid, []).append({
                        'sessionUpdate': 'available_commands_update',
                        'availableCommands': [{'name': 'compact'}],
                    })
                return {
                    'sessionId': sid,
                    'models': {
                        'currentModelId': 'gemini-4-argon-medium',
                        'availableModels': [
                            {'modelId': 'gemini-4-argon-medium', 'name': 'Gemini 4 Argon (Medium)'},
                            {'modelId': 'gemini-4-hydrogen-high', 'name': 'Gemini 4 Hydrogen (High)'},
                            {'modelId': 'claude-opus-5-5-medium', 'name': 'Claude Opus 5.5 (Medium)'},
                        ],
                    },
                    'modes': {
                        'currentModeId': 'default',
                        'availableModes': [{'id': 'default'}, {'id': 'plan'}],
                    },
                }
            if method == 'session/load':
                self.b.agy.primed_gen = self.b.agy.gen
                return {
                    'models': {'currentModelId': 'gemini-4-argon-medium', 'availableModels': []},
                    'modes': {'currentModeId': 'default', 'availableModes': [{'id': 'default'}, {'id': 'plan'}]},
                }
            return {}

        self.b.agy.request = fake_request

    def tearDown(self):
        self.b.agy.ensure = self.orig_ensure
        self.b.agy.alive = self.orig_alive
        self.b.agy.request = self.orig_request
        self.b.agy_path = self.orig_agy_path
        self.b.os.path.exists = self.orig_exists
        self.b.session_row = self.orig_session_row
        self.b.save_history = self.orig_save_history
        shutil.rmtree(self.home, ignore_errors=True)

    def test_warm_pools_and_claims_matching_spare_session(self):
        self.b.warm({'cwd': self.work, 'model': 'gemini-4-hydrogen', 'effort': 'high', 'mode': 'plan'})
        self.assertEqual([c[0] for c in self.calls], ['session/new', 'session/set_model', 'session/set_mode'])
        self.calls.clear()

        chat = self.b.chat_for('chat-new')
        chat.cwd = self.work
        chat.model = 'gemini-4-hydrogen'
        chat.effort = 'high'
        chat.mode = 'plan'
        chat.ready_session()

        self.assertEqual(chat.session_id, 's-1')
        self.assertEqual(chat.agy_model, 'gemini-4-hydrogen-high')
        self.assertEqual(chat.agy_mode, 'plan')
        self.assertEqual(chat.commands, ['compact'])
        self.assertEqual(self.calls, [])

    def test_mismatched_spare_is_discarded_and_closed(self):
        self.b.warm({'cwd': self.work})
        self.calls.clear()

        chat = self.b.chat_for('chat-other')
        chat.cwd = self.work2
        chat.ready_session()

        self.assertEqual(chat.session_id, 's-2')
        deadline = time.time() + 1.0
        while time.time() < deadline and ('s-1', False) not in self.removed:
            time.sleep(0.01)
        self.assertIn(('session/close', {'sessionId': 's-1'}), self.calls)
        self.assertIn(('s-1', False), self.removed)

    def test_warm_preloads_saved_session_once(self):
        self.b.session_row = lambda sid: {'id': sid, 'cwd': self.work, 'title': 'Saved', 'preview': '', 'mtime': 1, 'stamp': '1', 'steps': 2}
        self.b.warm({
            'chat': 'chat-saved',
            'sessionId': 'saved-1',
            'cwd': self.work,
            'model': 'claude-opus-5-5',
            'effort': 'medium',
            'mode': 'plan',
        })
        self.assertEqual([c[0] for c in self.calls], ['session/load', 'session/set_model', 'session/set_mode'])
        self.calls.clear()

        chat = self.b.chat_for('chat-saved', 'saved-1')
        chat.model = 'claude-opus-5-5'
        chat.effort = 'medium'
        chat.mode = 'plan'
        chat.ready_session()

        self.assertEqual(self.calls, [])

    def test_voice_warm_backs_off_after_failure(self):
        vd = self.b.VoiceDictator()
        attempts = []

        def fail_ensure(timeout=20):
            attempts.append(timeout)
            raise self.b.AgyError('startup timeout')

        vd.ensure = fail_ensure
        self.b.agy.primed_gen = self.b.agy.gen
        vd.warm()
        vd.warm()
        self.assertEqual(len(attempts), 1)
        self.assertGreater(vd.warm_retry_at, time.time())


if __name__ == '__main__':
    unittest.main()

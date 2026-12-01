"""Tests for on-demand WakeLock activity detection and the /wake stream in bridge.py."""
import importlib.machinery
import importlib.util
import json
import os
import shutil
import socket
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
BRIDGE_PATH = os.path.abspath(os.path.join(HERE, '..', '..', 'main', 'assets', 'bridge.py'))


def load_bridge(home):
    os.environ['HOME'] = home
    spec = importlib.util.spec_from_loader('bridge_wake_under_test', importlib.machinery.SourceFileLoader('bridge_wake_under_test', BRIDGE_PATH))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class WakeStateTest(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.mkdtemp(prefix='agy_wake_')
        self.b = load_bridge(self.home)
        os.makedirs(self.b.STATE_DIR, exist_ok=True)
        os.makedirs(self.b.HISTORY_DIR, exist_ok=True)
        self.b.agy.respond = lambda rid, res: None
        self.b.agy.notify = lambda method, params: None

    def tearDown(self):
        with self.b.chats_lock:
            self.b.chats.clear()
            self.b.chats_by_session.clear()
        shutil.rmtree(self.home, ignore_errors=True)

    def test_wake_needed_follows_chat_and_permission_state(self):
        self.assertFalse(self.b.wake_needed())
        c = self.b.chat_for('c1', 's1')
        self.assertFalse(self.b.wake_needed())

        with c.lock:
            c.running = True
        self.assertTrue(self.b.wake_needed())

        c.permission(11, {
            'toolCall': {'toolCallId': 't1', 'title': 'Run ls'},
            'options': [{'kind': 'allow_once', 'optionId': 'ok'}],
        })
        self.assertFalse(self.b.wake_needed())

        req_id = next(iter(c.perms))
        self.assertTrue(c.answer(req_id, True))
        self.assertTrue(self.b.wake_needed())

        c.finish({'type': 'result', 'subtype': 'success', 'is_error': False})
        self.assertFalse(self.b.wake_needed())

    def test_wake_needed_tracks_non_prompt_rpc_and_autonomous_wakeup(self):
        self.assertFalse(self.b.wake_needed())

        with self.b.agy.lock:
            self.b.agy.pending[1] = {'method': 'session/new'}
        self.assertTrue(self.b.wake_needed())
        with self.b.agy.lock:
            self.b.agy.pending.clear()
        self.assertFalse(self.b.wake_needed())

        # session/prompt alone while chat is waiting on permission should not force wake
        with self.b.agy.lock:
            self.b.agy.pending[2] = {'method': 'session/prompt'}
        self.assertFalse(self.b.wake_needed())
        with self.b.agy.lock:
            self.b.agy.pending.clear()

        c = self.b.chat_for('c2', 's2')
        c.transcript = self.b.Transcript()
        c.update({'sessionUpdate': 'agent_thought_chunk', 'content': {'type': 'text', 'text': 'running'}})
        self.assertTrue(self.b.wake_needed())
        c.finish({'type': 'result', 'subtype': 'success', 'is_error': False})
        self.assertFalse(self.b.wake_needed())

    def test_wake_http_stream_pushes_transitions(self):
        sock_path = os.path.join(self.home, 'bridge.sock')
        srv = self.b.Server(sock_path, self.b.Handler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()

        cli = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        cli.settimeout(5.0)
        cli.connect(sock_path)
        cli.sendall(b'GET /wake HTTP/1.1\r\nHost: bridge\r\nConnection: close\r\n\r\n')
        f = cli.makefile('r', encoding='utf-8')
        try:
            status = f.readline()
            self.assertIn('200', status)
            while f.readline().strip():
                pass

            self.assertEqual(json.loads(f.readline()), {'busy': False})

            c = self.b.chat_for('c3', 's3')
            with c.lock:
                c.running = True
            self.b.wake_notify()
            self.assertEqual(json.loads(f.readline()), {'busy': True})

            c.finish({'type': 'result', 'subtype': 'success', 'is_error': False})
            self.assertEqual(json.loads(f.readline()), {'busy': False})
        finally:
            self.b._wake_closing = True
            self.b.wake_notify()
            f.close()
            cli.close()
            srv.shutdown()
            srv.server_close()


if __name__ == '__main__':
    unittest.main()

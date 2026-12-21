"""Run with python3 -B -m unittest discover -s monitor/deploy."""
import base64
import hashlib
import hmac
import importlib.util
import json
import socket
import threading
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace


def module(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


spool = module("gateway-spool")
mqtt = module("configure-mqtt")


class ReliabilityTest(unittest.TestCase):
    def test_ack_does_not_wait_for_sqlite(self):
        gateway = "0011223344556677"
        sockets = [socket.socket(socket.AF_INET, socket.SOCK_DGRAM) for _ in range(4)]
        for sock in sockets:
            self.addCleanup(sock.close)
            sock.bind(("127.0.0.1", 0))
        listener, upstream, forwarder, bridge = sockets
        upstream.connect(bridge.getsockname())
        forwarder.settimeout(2)
        bridge.settimeout(2)
        saving, release = threading.Event(), threading.Event()
        def stalled(*_):
            saving.set()
            release.wait(4)
            raise SystemExit()
        def wait_for_stop(*_):
            release.wait(4)
        with patch.object(spool, "database", return_value=None), patch.object(spool, "drain", wait_for_stop), \
                patch.object(spool, "save", stalled):
            # Queue the request before starting the relay, with no host state files.
            packet = bytes([2, 12, 34, 0]) + bytes.fromhex(gateway) + b'{}'
            forwarder.sendto(packet, listener.getsockname())
            thread = threading.Thread(target=lambda *args: self.assertRaises(RuntimeError, spool.serve, *args), args=(listener, upstream, gateway, "localhost", b""), daemon=True)
            thread.start()
            try:
                self.assertTrue(saving.wait(2))
                packet_seen, peer = bridge.recvfrom(256)
                self.assertEqual(packet_seen, packet)
                ack = bytes([2, 12, 34, 1])
                bridge.sendto(ack, peer)
                self.assertEqual(forwarder.recv(256), ack)
                self.assertFalse(release.is_set())
            finally:
                release.set()
                thread.join(2)

    def test_busy_retry_and_receipt(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(spool, "ROOT", Path(temp)):
            db = spool.database()
            lock = spool.database()
            lock.execute("BEGIN IMMEDIATE")
            with patch.object(spool.time, "sleep", side_effect=lambda _: lock.rollback()) as retry:
                spool.commit_batch(db, [{"time": 1}, {"time": 2}], [])
                retry.assert_called_once()
            done = threading.Event()
            spool.commit_batch(db, [], [([(1,)], done)])
            self.assertTrue(done.is_set())
            self.assertEqual(db.execute("SELECT received FROM frames").fetchall(), [(2,)])
            self.assertEqual(db.execute("SELECT sent FROM counters").fetchone(), (1,))
            db.close()
            lock.close()

    def test_filter_application_only(self):
        eui = "0011223344556677"
        def packet(tag, port, stat=1):
            frame = bytes([tag, 1, 2, 3, 4, 2, 1, 0, 0, 0, port, 1, 2, 3, 4, 5])
            body = dict(rxpk=[dict(stat=stat, data=base64.b64encode(frame).decode())])
            return bytes([2, 0, 0, 0]) + bytes.fromhex(eui) + json.dumps(body).encode()
        self.assertEqual(list(spool.frames(packet(0x40, 22), eui, 123))[0]["time"], 123)
        self.assertEqual(len(list(spool.frames(packet(0x80, 2), eui, 1))), 1)
        for bad in [packet(0, 22), packet(0x40, 0), packet(0x40, 20), packet(0x40, 5, -1)]:
            self.assertEqual(list(spool.frames(bad, eui, 1)), [])
        self.assertEqual(list(spool.frames(packet(0x40, 8), "0"*16, 1)), [])

    def test_restart_and_overflow_keep_oldest(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(spool, "ROOT", Path(temp)), patch.object(spool, "LIMIT", 2):
            db = spool.database()
            spool.save(db, [{"time": 10}, {"time": 12}, {"time": 15}])
            db.close()
            db = spool.database()
            self.assertEqual(db.execute("SELECT received FROM frames ORDER BY id").fetchall(), [(10,), (12,)])
            self.assertEqual(db.execute("SELECT dropped FROM counters").fetchone()[0], 1)
            with db:
                db.execute("DELETE FROM frames WHERE id=1")
            spool.save(db, [{"time": 16}])
            self.assertEqual(db.execute("SELECT n FROM depth").fetchone()[0], 2)
            self.assertEqual(db.execute("SELECT received FROM frames ORDER BY id").fetchall(), [(12,), (16,)])
            db.close()

    def test_only_matching_receipt_releases_batch(self):
        key = bytes(range(32))
        rows = [(1, '{"time":12}')]
        tag = hmac.new(key, b'[{"time":12}]', hashlib.sha256).hexdigest()
        ack = hmac.new(key, ("ack:" + tag).encode(), hashlib.sha256).hexdigest().encode()
        with patch.object(spool.time, "sleep"), patch.object(spool.subprocess, "run") as run:
            run.return_value = SimpleNamespace(returncode=0, stdout=ack)
            self.assertTrue(spool.send("localhost", "test", key, rows))
            self.assertFalse(spool.send("localhost", "test", key, [(2, '{"time":13}')]))
            run.return_value = SimpleNamespace(returncode=1)
            self.assertFalse(spool.send("localhost", "test", key, rows))

    def test_qos_scoped_and_idempotent(self):
        conf = "[application_server.integration.mqtt]\n  qos=0\n  server='tcp://localhost'\n[other]\nqos=0\n"
        result = mqtt.enable_qos(conf)
        self.assertEqual(result, mqtt.enable_qos(result))
        self.assertIn("[other]\nqos=0", result)
        self.assertEqual(result.count("qos=1"), 1)

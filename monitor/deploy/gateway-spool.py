#!/usr/bin/env python3
"""Loopback-only Semtech UDP relay with a durable copy of application uplinks."""
import base64
import hashlib
import hmac
import json
import logging
import os
from pathlib import Path
import re
import queue
import signal
from collections import deque
import select
import socket
import sqlite3
import subprocess
import threading
import time

ROOT = Path(os.environ.get("SPOOL_ROOT", "/var/lib/lorawan-gateway-spool"))
LIMIT = int(os.environ.get("SPOOL_LIMIT", "250000"))
DELAY = 15
PORTS = {2, 3, 4, 5, 6, 8, 22}


def database():
    db = sqlite3.connect(str(ROOT / "frames.db"), timeout=0.4)
    db.execute("PRAGMA journal_mode=WAL")
    db.execute("PRAGMA synchronous=FULL")
    db.executescript("""
        CREATE TABLE IF NOT EXISTS frames(
            id INTEGER PRIMARY KEY, received INTEGER NOT NULL, packet TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS counters(
            id INTEGER PRIMARY KEY, sent INTEGER, dropped INTEGER, last_ack INTEGER);
        INSERT OR IGNORE INTO counters VALUES (1,0,0,0);
        CREATE TABLE IF NOT EXISTS depth(n INTEGER);
        INSERT INTO depth SELECT (SELECT count(*) FROM frames) WHERE NOT EXISTS (SELECT 1 FROM depth);
        CREATE TRIGGER IF NOT EXISTS added AFTER INSERT ON frames BEGIN UPDATE depth SET n=n+1; END;
        CREATE TRIGGER IF NOT EXISTS removed AFTER DELETE ON frames BEGIN UPDATE depth SET n=n-1; END;
    """)
    return db


def frames(packet, eui, received):
    if len(packet) < 13 or packet[3] != 0 or packet[4:12].hex() != eui:
        return
    for rx in json.loads(packet[12:]).get("rxpk", []):
        if rx.get("stat") != 1:
            continue
        phy = base64.b64decode(rx.get("data", ""), validate=True)
        if not 13 <= len(phy) <= 255 or phy[0] not in (0x40, 0x80):
            continue
        port = 8 + (phy[5] & 15)
        if port + 5 >= len(phy) or phy[port] not in PORTS:
            continue
        yield {"time": received, "phy": rx["data"], "rssi": rx.get("rssi"), "snr": rx.get("lsnr")}


def save(db, records):
    if not records:
        return
    with db:
        db.execute("BEGIN IMMEDIATE")
        n = db.execute("SELECT n FROM depth").fetchone()[0]
        space = max(0, LIMIT - n)
        db.executemany("INSERT INTO frames(received, packet) VALUES (?,?)",
                       [(r["time"], json.dumps(r, separators=(",", ":"))) for r in records[:space]])
        if len(records) > space:
            db.execute("UPDATE counters SET dropped=dropped+?", (len(records) - space,))


def send(broker, topic, key, rows):
    body = ("[" + ",".join(r[1] for r in rows) + "]").encode()
    tag = hmac.new(key, body, hashlib.sha256).hexdigest()
    ack = hmac.new(key, ("ack:" + tag).encode(), hashlib.sha256).hexdigest()
    options = ["-h", broker, "-q", "1", "-t"]
    pub = subprocess.run(["mosquitto_pub"] + options + [topic + "/archive", "-s"],
                         input=tag.encode() + b" " + body, timeout=9)
    if pub.returncode:
        return False
    # The collector retains one signed receipt per gateway. A stale receipt
    # cannot clear a newer batch, even after a power cycle or MQTT reconnect.
    for wait in (0.35, 1, 2):
        time.sleep(wait)
        sub = subprocess.run(["mosquitto_sub"] + options + [topic + "/receipt", "-C", "1", "-W", "3"],
                             stdout=subprocess.PIPE, timeout=6)
        if sub.returncode == 0 and hmac.compare_digest(sub.stdout.strip(), ack.encode()):
            return True
    return False


def drain(eui, broker, key, jobs):
    db = sqlite3.connect("file:" + str(ROOT / "frames.db") + "?mode=ro", uri=True)
    delay = 1
    while True:
        try:
            rows = db.execute("SELECT id,packet FROM frames WHERE received<=? ORDER BY id LIMIT 32",
                              (int((time.time()-DELAY)*1000),)).fetchall()
            if not rows:
                time.sleep(3)
                continue
            if send(broker, "monitor/gateway/" + eui, key, rows):
                done = threading.Event()
                jobs.put((rows, done))
                done.wait()
                delay = 1
                continue
        except (OSError, sqlite3.Error, subprocess.SubprocessError):
            logging.exception("Archive transfer failed")
        time.sleep(delay)
        delay = min(60, delay * 2)


def relay_replies(upstream, listener, peers):
    # Gateway Bridge has a short ACK deadline. Never wait for an SD card
    # sync to return the real ACK or a time-critical Class A downlink.
    while True:
        try:
            reply = upstream.recv(65535)
            if not reply:
                continue
            if len(reply) < 4:
                continue
            peer = peers.get(reply[3])
            if peer:
                listener.sendto(reply, peer)
        except OSError:
            if upstream.fileno() < 0:
                return
            logging.exception("Local bridge reply failed")
            time.sleep(0.05)


def commit_batch(db, records, receipts):
    for attempt in range(4):
        try:
            if not receipts:
                save(db, records)
            for rows, done in receipts:
                with db:
                    db.execute("BEGIN IMMEDIATE")
                    db.executemany("DELETE FROM frames WHERE id=?", [(r[0],) for r in rows])
                    db.execute("UPDATE counters SET sent=sent+?,last_ack=?", (len(rows), int(time.time())))
                done.set()
            return
        except sqlite3.OperationalError as exc:
            if attempt == 3 or not any(word in str(exc) for word in ("locked", "busy")):
                raise
            time.sleep(0.05 * (2 ** attempt))



def journal(jobs, state, ready):
    db = database()
    ready.set()
    recent = deque(maxlen=10000)
    updated = errors = 0
    previous_drops = db.execute("SELECT dropped FROM counters").fetchone()[0] if db else 0
    while True:
        try:
            item = jobs.get(timeout=1)
        except queue.Empty:
            item = []
        if item is None:
            db.close()
            return
        receipts = [item] if isinstance(item, tuple) else []
        records = [] if receipts else item
        try:
            commit_batch(db, records, receipts)
        except sqlite3.Error:
            errors += 1
            recent.append(time.monotonic())
            logging.exception("Journal transaction failed")
            for _, done in receipts:
                done.set()  # rows remain durable and will be sent again
        if time.monotonic() >= updated:
            updated = time.monotonic() + 5
            if state["failed"] > state["seen"]:
                recent.extend([time.monotonic()] * min(10000, state["failed"] - state["seen"]))
                state["seen"] = state["failed"]
            while recent and recent[0] <= time.monotonic() - 900:
                recent.popleft()
            try:
                n, oldest = db.execute("SELECT n,(SELECT received FROM frames ORDER BY id LIMIT 1) FROM depth").fetchone()
                sent, dropped, ack = db.execute("SELECT sent,dropped,last_ack FROM counters").fetchone()
                if previous_drops is not None and dropped > previous_drops:
                    recent.extend([time.monotonic()] * min(10000, dropped - previous_drops))
                previous_drops = dropped
                status = dict(time=int(time.time()), pending=n, capacity=LIMIT, oldest=oldest,
                              forwarded=sent, dropped=dropped, errors=errors + state["seen"], recentErrors=len(recent),
                              lastAck=ack, lastPush=state["push"])
                path = Path("/run/lorawan-gateway-spool/status.json")
                path.with_suffix(".new").write_text(json.dumps(status))
                path.with_suffix(".new").replace(path)
            except (sqlite3.Error, OSError):
                logging.exception("Spool health unavailable")


def serve(listener, upstream, eui, broker, key):
    jobs = queue.Queue(512)
    ready = threading.Event()
    state = dict(push=int(time.time()), failed=0, seen=0)
    writer = threading.Thread(target=journal, args=(jobs, state, ready), daemon=True)
    writer.start()
    if not ready.wait(10):
        raise RuntimeError("Cannot open journal")
    stop = threading.Event()
    if threading.current_thread() is threading.main_thread():
        signal.signal(signal.SIGTERM, lambda *_: stop.set())
    peers = {}
    replies = threading.Thread(target=relay_replies, args=(upstream, listener, peers), daemon=True)
    worker = threading.Thread(target=drain, args=(eui, broker, key, jobs), daemon=True)
    replies.start()
    worker.start()
    while worker.is_alive() and replies.is_alive() and writer.is_alive():
        if stop.is_set():
            jobs.put(None)
            writer.join(25)
            return
        if select.select([listener], [], [], 2)[0]:
            packet, src = listener.recvfrom(65535)
            if src[0] != "127.0.0.1" or len(packet) < 12 or packet[4:12].hex() != eui:
                continue
            received = int(time.time()*1000)
            if packet[3] == 0:
                peers[1] = src
                state["push"] = received // 1000
            elif packet[3] == 2:
                peers[3] = peers[4] = src
            try:
                upstream.send(packet)
            except OSError:
                # Keep archiving during a local Gateway Bridge outage.
                logging.exception("Local Gateway Bridge unavailable")
            if packet[3] == 0:
                try:
                    jobs.put_nowait(list(frames(packet, eui, received)))
                except (ValueError, TypeError, AttributeError, queue.Full):
                    state["failed"] += 1
                    logging.exception("Could not journal uplink")
    raise RuntimeError("Archive worker stopped")


if __name__ == "__main__":
    gateway = os.environ["GATEWAY_HEALTH_EUI"].lower()
    secret = bytes.fromhex(os.environ["SPOOL_SECRET"])
    if not re.fullmatch(r"[0-9a-f]{16}", gateway) or len(secret) != 32 or LIMIT < 1:
        raise ValueError("Invalid gateway configuration")
    if os.environ.get("LISTEN_FDS") != "1":
        raise RuntimeError("Expected systemd uplink socket")
    with socket.socket(fileno=3) as listener, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as upstream:
        upstream.connect(("127.0.0.1", int(os.environ.get("BRIDGE_PORT", "1700"))))
        serve(listener, upstream, gateway, os.environ["GATEWAY_HEALTH_BROKER"], secret)

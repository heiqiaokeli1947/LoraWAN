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
    db = sqlite3.connect(str(ROOT / "frames.db"), timeout=0.05)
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


def drain(eui, broker, key):
    db = database()
    delay = 1
    while True:
        try:
            rows = db.execute("SELECT id,packet FROM frames WHERE received<=? ORDER BY id LIMIT 32",
                              (int((time.time()-DELAY)*1000),)).fetchall()
            if not rows:
                time.sleep(3)
                continue
            if send(broker, "monitor/gateway/" + eui, key, rows):
                with db:
                    db.executemany("DELETE FROM frames WHERE id=?", [(r[0],) for r in rows])
                    db.execute("UPDATE counters SET sent=sent+?,last_ack=?",
                               (len(rows), int(time.time())))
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


def serve(listener, upstream, eui, broker, key):
    db = database()
    peers = {}
    replies = threading.Thread(target=relay_replies, args=(upstream, listener, peers), daemon=True)
    worker = threading.Thread(target=drain, args=(eui, broker, key), daemon=True)
    replies.start()
    worker.start()
    errors = 0
    last_push = int(time.time())
    updated = 0
    while worker.is_alive() and replies.is_alive():
        if select.select([listener], [], [], 2)[0]:
            packet, src = listener.recvfrom(65535)
            if src[0] != "127.0.0.1" or len(packet) < 12 or packet[4:12].hex() != eui:
                continue
            received = int(time.time()*1000)
            if packet[3] == 0:
                peers[1] = src
                last_push = received // 1000
            elif packet[3] == 2:
                peers[3] = peers[4] = src
            try:
                upstream.send(packet)
            except OSError:
                # Keep archiving during a local Gateway Bridge outage.
                logging.exception("Local Gateway Bridge unavailable")
            if packet[3] == 0:
                try:
                    save(db, list(frames(packet, eui, received)))
                except (ValueError, TypeError, AttributeError, sqlite3.Error):
                    errors += 1
                    logging.exception("Could not journal uplink")
        if time.monotonic() >= updated:
            updated = time.monotonic() + 5
            try:
                n, oldest = db.execute("SELECT n,(SELECT received FROM frames ORDER BY id LIMIT 1) FROM depth").fetchone()
                sent, dropped, ack = db.execute("SELECT sent,dropped,last_ack FROM counters").fetchone()
                status = dict(time=int(time.time()), pending=n, capacity=LIMIT, oldest=oldest,
                              forwarded=sent, dropped=dropped, errors=errors, lastAck=ack, lastPush=last_push)
                path = Path("/run/lorawan-gateway-spool/status.json")
                path.with_suffix(".new").write_text(json.dumps(status))
                path.with_suffix(".new").replace(path)
            except (sqlite3.Error, OSError):
                logging.exception("Spool health unavailable")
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

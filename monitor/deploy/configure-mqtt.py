#!/usr/bin/env python3
"""ChirpStack v3 application events, not the time-critical NS downlink session."""
from pathlib import Path
import re
import shutil
import subprocess


def enable_qos(text):
    section = re.search(r'(?m)^\s*\[application_server\.integration\.mqtt\][ \t]*$', text)
    if not section:
        raise ValueError("ChirpStack v3 MQTT integration not found")
    start = section.end()
    end = re.search(r'(?m)^\s*\[', text[start:])
    stop = start + end.start() if end else len(text)
    body = text[start:stop]
    if re.search(r'(?m)^[ \t]*qos\s*=', body):
        body = re.sub(r'(?m)^[ \t]*qos\s*=.*$', '    qos=1', body)
    else:
        body = '\n    qos=1' + body
    return text[:start] + body + text[stop:]


if __name__ == "__main__":
    root = Path("/etc/mosquitto")
    broker = (root / "mosquitto.conf").read_text()
    if not re.search(r'(?m)^persistence\s+true$', broker) or "include_dir /etc/mosquitto/conf.d" not in broker:
        raise RuntimeError("Enable broker persistence and conf.d first")
    target = root / "conf.d/lorawan-collector.conf"
    target.write_text("max_queued_messages 100000\nautosave_interval 60\n")
    subprocess.run(["systemctl", "kill", "--kill-who=main", "--signal=HUP", "mosquitto"], check=True)
    path = Path("/etc/chirpstack-application-server/chirpstack-application-server.toml")
    previous = path.read_text()
    updated = enable_qos(previous)
    if previous != updated:
        backup = path.with_suffix(".toml.before-collector")
        if not backup.exists():
            shutil.copy2(path, backup)
        path.write_text(updated)
        try:
            subprocess.run(["chirpstack-application-server", "configfile"], check=True, stdout=subprocess.DEVNULL)
            subprocess.run(["systemctl", "restart", "chirpstack-application-server"], check=True)
            import time
            time.sleep(5)
            subprocess.run(["systemctl", "is-active", "--quiet", "chirpstack-application-server"], check=True)
        except Exception:
            path.write_text(previous)
            subprocess.run(["systemctl", "restart", "chirpstack-application-server"], check=True)
            raise

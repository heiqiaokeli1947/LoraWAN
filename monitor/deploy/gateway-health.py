import json
import os
import re
import shutil
import socket
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path


def output(*args):
    try:
        return subprocess.check_output(args, timeout=3, stderr=subprocess.DEVNULL, text=True)
    except (OSError, subprocess.SubprocessError):
        return ""


def values(raw, separator):
    return dict(line.split(separator, 1) for line in raw.splitlines() if separator in line)


def cpu():
    fields = [int(value) for value in Path("/proc/stat").read_text().splitlines()[0].split()[1:9]]
    return sum(fields), fields[3] + fields[4]


def counters(interface):
    if not interface:
        return None
    stats = Path("/sys/class/net") / interface / "statistics"
    try:
        return [int((stats / key).read_text()) for key in ("rx_bytes", "tx_bytes")]
    except OSError:
        return None


def network():
    routes = json.loads(output("ip", "-j", "-4", "route", "show", "default") or "[]")
    if not routes:
        return {"hostname": socket.gethostname()}
    route = min(routes, key=lambda entry: entry.get("metric", 0))
    interface = route["dev"]
    addresses = json.loads(output("ip", "-j", "-4", "addr", "show", "dev", interface) or "[]")
    ips = [address["local"] for link in addresses for address in link.get("addr_info", [])
           if address.get("local")]
    if not ips and route.get("prefsrc"):
        ips = [route["prefsrc"]]
    result = {"hostname": socket.gethostname(), "interface": interface, "addresses": ips,
              "router": route.get("gateway")}
    if (Path("/sys/class/net") / interface / "wireless").exists():
        wpa = shutil.which("wpa_cli", path="/usr/bin:/usr/sbin:/bin:/sbin") or "wpa_cli"
        status = values(output(wpa, "-i", interface, "status"), "=")
        signal = values(output(wpa, "-i", interface, "signal_poll"), "=")
        result["wifi"] = {"ssid": status.get("ssid"), "bssid": status.get("bssid"),
                          "mhz": status.get("freq"), "rssi": signal.get("RSSI"),
                          "linkMbps": signal.get("LINKSPEED")}
    return result


def disk_fields(path):
    disk = os.statvfs(path)
    return {"diskTotal": disk.f_blocks * disk.f_frsize,
            "diskUsed": (disk.f_blocks - disk.f_bfree) * disk.f_frsize,
            "diskFree": disk.f_bavail * disk.f_frsize}


def main():
    gateway = os.environ["GATEWAY_HEALTH_EUI"].lower()
    if not re.fullmatch(r"[0-9a-f]{16}", gateway):
        raise ValueError("Invalid gateway EUI")
    net = network()
    interface = net.get("interface")
    started = time.monotonic()
    total_before, idle_before = cpu()
    before = counters(interface)
    time.sleep(1)
    total_after, idle_after = cpu()
    after = counters(interface)
    elapsed = time.monotonic() - started
    delta = total_after - total_before
    if before is not None and after is not None:
        net["rxBytesPerSecond"], net["txBytesPerSecond"] = [
            round((new - old) / elapsed) if new >= old else None
            for old, new in zip(before, after)
        ]
    mem = values(Path("/proc/meminfo").read_text(), ":")
    sample = {"time": datetime.now(timezone.utc).isoformat(),
              "cpu": round(100 * (1 - (idle_after - idle_before) / delta), 1) if delta > 0 else None,
              "memoryTotal": int(mem["MemTotal"].split()[0]) * 1024,
              "memoryAvailable": int(mem["MemAvailable"].split()[0]) * 1024,
              "uptime": int(float(Path("/proc/uptime").read_text().split()[0])),
              "network": net, **disk_fields("/")}
    try:
        sample["spool"] = json.loads(Path("/run/lorawan-gateway-spool/status.json").read_text())
    except (OSError, ValueError):
        if Path("/etc/default/lorawan-gateway-spool").exists():
            sample["spool"] = {"time": 0}
    subprocess.run(["mosquitto_pub", "-h", os.environ["GATEWAY_HEALTH_BROKER"], "-q", "1", "-r",
                    "-t", "monitor/gateway/{}/host".format(gateway), "-s"],
                   input=json.dumps(sample), text=True, check=True, timeout=8)


if __name__ == "__main__":
    main()

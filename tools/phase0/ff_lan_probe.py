#!/usr/bin/env python3
"""
Phase 0: FlashForge Creator 5 LAN Protocol Probe & Upload CLI
Zero external dependencies (Python 3 stdlib only).

Usage:
  python3 ff_lan_probe.py discover
  python3 ff_lan_probe.py info --ip 192.168.1.50
  python3 ff_lan_probe.py detail --ip 192.168.1.50 --code 12345678 [--serial SN...]
  python3 ff_lan_probe.py upload --ip 192.168.1.50 --code 12345678 --file test.gcode [--print-now] [--leveling]
"""

import argparse
import http.client
import json
import os
import re
import socket
import struct
import sys
import time
import uuid
from typing import Optional, Tuple


DEFAULT_TCP_PORT = 8899
DEFAULT_HTTP_PORT = 8898
DEFAULT_CAM_PORT = 8080


def load_dotenv() -> None:
    """Load key=value pairs from project root .env into os.environ (without overwriting existing env vars)."""
    candidates = [
        os.path.join(os.getcwd(), ".env"),
        os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".env")),
    ]
    for path in candidates:
        if os.path.isfile(path):
            with open(path, "r", encoding="utf-8") as f:
                for raw in f:
                    line = raw.strip()
                    if not line or line.startswith("#") or "=" not in line:
                        continue
                    k, v = line.split("=", 1)
                    os.environ.setdefault(k.strip(), v.strip().strip('"').strip("'"))
            break


def tcp_send_gcode(ip: str, command: str, port: int = DEFAULT_TCP_PORT, timeout: float = 3.0) -> str:
    """Send a single ~Mxxx command to FlashForge TCP port 8899 and read until 'ok' or timeout."""
    cmd = command.strip()
    if not cmd.startswith("~"):
        cmd = "~" + cmd
    payload = (cmd + "\r\n").encode("ascii")

    with socket.create_connection((ip, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(payload)
        chunks = []
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data = sock.recv(4096)
                if not data:
                    break
                text = data.decode("utf-8", errors="replace")
                chunks.append(text)
                if "\nok" in text or text.strip().endswith("ok"):
                    break
            except socket.timeout:
                break
        return "".join(chunks).strip()


def extract_serial_from_m115(m115_output: str) -> Optional[str]:
    match = re.search(r"SN:\s*([A-Za-z0-9_-]+)", m115_output)
    return match.group(1) if match else None


def check_port(ip: str, port: int, timeout: float = 1.5) -> bool:
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True
    except OSError:
        return False


def cmd_discover(args: argparse.Namespace) -> int:
    print(f"Probing LAN for FlashForge printers ({args.timeout}s timeout)...")
    found = {}

    # FlashForge discovery uses UDP 19000 (multicast 225.0.0.9 / broadcast) and UDP 48899
    probes = [
        ("255.255.255.255", 19000, b"c0a800014650"),
        ("225.0.0.9", 19000, b"c0a800014650"),
        ("255.255.255.255", 48899, b"www.usr.cn"),
    ]

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.settimeout(0.5)

    try:
        sock.bind(("", 0))
        for host, port, payload in probes:
            try:
                sock.sendto(payload, (host, port))
            except OSError as exc:
                print(f"  [warn] sendto {host}:{port} failed: {exc}")

        deadline = time.monotonic() + args.timeout
        while time.monotonic() < deadline:
            try:
                data, addr = sock.recvfrom(4096)
                ip, src_port = addr
                printable = data.decode("utf-8", errors="replace").strip("\x00\r\n ")
                found[ip] = (src_port, printable, data.hex()[:120])
            except socket.timeout:
                continue
    finally:
        sock.close()

    if not found:
        print("No printers responded to UDP discovery.")
        print("Tip: Ensure printer is in LAN-Only mode and on the same subnet, or run `info --ip <PRINTER_IP>`.")
        return 1

    print(f"\nFound {len(found)} device(s):")
    for ip, (src_port, text, raw_hex) in found.items():
        print(f"  - IP: {ip} (from UDP :{src_port})")
        if text:
            print(f"    Text: {text}")
        print(f"    Hex : {raw_hex}")
    return 0


def cmd_info(args: argparse.Namespace) -> int:
    ip = args.ip
    print(f"=== Probing {ip} ===")
    for label, port in [("HTTP API", DEFAULT_HTTP_PORT), ("TCP G-code", DEFAULT_TCP_PORT), ("Camera", DEFAULT_CAM_PORT)]:
        is_open = check_port(ip, port)
        print(f"  Port {port:<4} ({label:<10}): {'OPEN' if is_open else 'closed/unreachable'}")

    if not check_port(ip, DEFAULT_TCP_PORT):
        print("\nTCP port 8899 is not reachable. Verify IP and LAN-only mode.")
        return 1

    commands = ["M601 S1", "M115", "M105", "M119", "M27", "M602"]
    for cmd in commands:
        print(f"\n--- ~{cmd} ---")
        try:
            resp = tcp_send_gcode(ip, cmd)
            print(resp or "(empty response)")
        except OSError as exc:
            print(f"[error] {exc}")
    return 0


def resolve_serial(ip: str, serial: Optional[str]) -> str:
    if serial:
        return serial
    if check_port(ip, DEFAULT_TCP_PORT, timeout=1.0):
        print("Serial number not provided; querying ~M115 on TCP :8899...")
        m115 = tcp_send_gcode(ip, "M115")
        sn = extract_serial_from_m115(m115)
        if sn:
            print(f"Detected serialNumber: {sn}")
            return sn
    raise RuntimeError(
        "Serial number not provided (and TCP :8899 is closed on Creator 5). "
        "Pass --serial <SN> (from `discover` output)."
    )


def http_post_json(ip: str, path: str, body: dict, port: int = DEFAULT_HTTP_PORT, timeout: float = 5.0) -> Tuple[int, str]:
    conn = http.client.HTTPConnection(ip, port, timeout=timeout)
    try:
        payload = json.dumps(body).encode("utf-8")
        headers = {
            "Content-Type": "application/json",
            "Content-Length": str(len(payload)),
        }
        conn.request("POST", path, body=payload, headers=headers)
        resp = conn.getresponse()
        data = resp.read().decode("utf-8", errors="replace")
        return resp.status, data
    finally:
        conn.close()


def cmd_detail(args: argparse.Namespace) -> int:
    serial = resolve_serial(args.ip, args.serial)
    status, raw = http_post_json(
        args.ip,
        "/detail",
        {"serialNumber": serial, "checkCode": args.code},
        port=args.port,
    )
    print(f"HTTP {status}")
    try:
        parsed = json.loads(raw)
        print(json.dumps(parsed, indent=2))
    except json.JSONDecodeError:
        print(raw)
    return 0 if status == 200 else 1


def cmd_upload(args: argparse.Namespace) -> int:
    filepath = args.file
    if not os.path.isfile(filepath):
        print(f"Error: file not found: {filepath}", file=sys.stderr)
        return 1

    serial = resolve_serial(args.ip, args.serial)
    filename = os.path.basename(filepath)
    file_size = os.path.getsize(filepath)
    boundary = f"----ForgeBoundary{uuid.uuid4().hex}"

    # Build multipart/form-data body in chunks to avoid Expect: 100-continue issues
    preamble = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="gcodeFile"; filename="{filename}"\r\n'
        f"Content-Type: application/octet-stream\r\n\r\n"
    ).encode("utf-8")
    epilogue = f"\r\n--{boundary}--\r\n".encode("utf-8")
    total_body_len = len(preamble) + file_size + len(epilogue)

    headers = {
        "serialNumber": serial,
        "checkCode": args.code,
        "fileSize": str(file_size),
        "printNow": "true" if args.print_now else "false",
        "levelingBeforePrint": "true" if args.leveling else "false",
        "flowCalibration": "false",
        "useMatlStation": "false",
        "Content-Type": f"multipart/form-data; boundary={boundary}",
        "Content-Length": str(total_body_len),
    }

    print(f"Uploading '{filename}' ({file_size:,} bytes) to http://{args.ip}:{args.port}/uploadGcode")
    print(f"  printNow={headers['printNow']}, levelingBeforePrint={headers['levelingBeforePrint']}")

    conn = http.client.HTTPConnection(args.ip, args.port, timeout=60.0)
    try:
        conn.putrequest("POST", "/uploadGcode")
        for k, v in headers.items():
            conn.putheader(k, v)
        conn.endheaders()

        conn.send(preamble)
        sent = 0
        with open(filepath, "rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                conn.send(chunk)
                sent += len(chunk)
                pct = (sent / file_size) * 100 if file_size else 100.0
                print(f"\r  Progress: {sent:,}/{file_size:,} bytes ({pct:5.1f}%)", end="", flush=True)
        conn.send(epilogue)
        print()

        resp = conn.getresponse()
        raw = resp.read().decode("utf-8", errors="replace")
        print(f"HTTP {resp.status} {resp.reason}")
        try:
            print(json.dumps(json.loads(raw), indent=2))
        except json.JSONDecodeError:
            print(raw)
        return 0 if resp.status == 200 else 1
    finally:
        conn.close()


def main() -> int:
    load_dotenv()
    env_ip = os.environ.get("FF_PRINTER_IP")
    env_serial = os.environ.get("FF_SERIAL_NUMBER")
    env_code = os.environ.get("FF_CHECK_CODE")

    parser = argparse.ArgumentParser(description="FlashForge Creator 5 LAN Protocol Probe (Phase 0)")
    sub = parser.add_subparsers(dest="command", required=True)

    p_disc = sub.add_parser("discover", help="Discover FlashForge printers on local LAN via UDP")
    p_disc.add_argument("--timeout", type=float, default=3.0, help="Discovery listen timeout in seconds")
    p_disc.set_defaults(func=cmd_discover)

    p_info = sub.add_parser("info", help="Probe open ports and TCP :8899 M-commands")
    p_info.add_argument("--ip", default=env_ip, required=not env_ip, help="Printer LAN IP address")
    p_info.set_defaults(func=cmd_info)

    p_det = sub.add_parser("detail", help="Query HTTP :8898/detail status JSON")
    p_det.add_argument("--ip", default=env_ip, required=not env_ip, help="Printer LAN IP address")
    p_det.add_argument("--code", default=env_code, required=not env_code, help="Printer CheckCode from LAN settings")
    p_det.add_argument("--serial", default=env_serial, help="Printer serialNumber (or FF_SERIAL_NUMBER in .env)")
    p_det.add_argument("--port", type=int, default=DEFAULT_HTTP_PORT)
    p_det.set_defaults(func=cmd_detail)

    p_up = sub.add_parser("upload", help="Upload a .gcode/.3mf file via HTTP :8898/uploadGcode")
    p_up.add_argument("--ip", default=env_ip, required=not env_ip, help="Printer LAN IP address")
    p_up.add_argument("--code", default=env_code, required=not env_code, help="Printer CheckCode from LAN settings")
    p_up.add_argument("--file", required=True, help="Path to .gcode or .3mf file")
    p_up.add_argument("--serial", default=env_serial, help="Printer serialNumber (or FF_SERIAL_NUMBER in .env)")
    p_up.add_argument("--print-now", action="store_true", help="Start printing immediately after upload")
    p_up.add_argument("--leveling", action="store_true", help="Run auto-leveling before print")
    p_up.add_argument("--port", type=int, default=DEFAULT_HTTP_PORT)
    p_up.set_defaults(func=cmd_upload)

    args = parser.parse_args()
    try:
        return args.func(args)
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())

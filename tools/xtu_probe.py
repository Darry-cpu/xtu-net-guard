#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
XTU Net Guard - M0 Live Network Probe & Desensitized Fixture Exporter
Zero third-party dependencies (Python 3.9+ stdlib only).

Usage (on Xiangtan University Wi-Fi):
  python tools/xtu_probe.py --probe
  python tools/xtu_probe.py --tls-check
  python tools/xtu_probe.py --self-check
  python tools/xtu_probe.py --login-test --user <STUDENT_ID>
  python tools/xtu_probe.py --all --user <STUDENT_ID>

Outputs desensitized logs and JSON/HTML captures into tools/capture_raw/ (gitignored).
"""

import argparse
import getpass
import http.client
import json
import os
import re
import socket
import ssl
import sys
import time
from datetime import datetime
from urllib.parse import parse_qs, urlparse

PORTAL_BASE = "https://zz.xtu.edu.cn"
ALLOW_HOSTS = ("zz.xtu.edu.cn", "172.16.0.32")
PROBE_URLS = [
    "http://www.msftconnecttest.com/connecttest.txt",
    "http://connect.rom.miui.com/generate_204",
    "http://wifi.vivo.com.cn/generate_204",
]
UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36"
CAPTURE_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "capture_raw")


def mask_text(text: str, secret_user: str = "", secret_pass: str = "") -> str:
    if not text:
        return text
    out = text
    if secret_pass:
        out = out.replace(secret_pass, "***PASSWORD***")
    if secret_user and len(secret_user) >= 4:
        masked_u = secret_user[:2] + "*" * (len(secret_user) - 4) + secret_user[-2:]
        out = out.replace(secret_user, masked_u)
    # Mask private IPv4 (keep prefix)
    out = re.sub(
        r"\b(10|172\.(?:1[6-9]|2\d|3[01])|192\.168)\.(\d{1,3})\.(\d{1,3})(?:\.(\d{1,3}))?\b",
        lambda m: f"{m.group(1)}.*.*.{m.group(4) or m.group(3)}",
        out,
    )
    # Mask colon/dash MACs
    out = re.sub(
        r"\b([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}\b",
        lambda m: m.group(0)[:6] + "**:**:" + m.group(0)[-2:],
        out,
    )
    # Mask student-like 10~13 digit IDs
    out = re.sub(r"\b(\d{2})\d{6,9}(\d{2})\b", r"\1******\2", out)
    return out


def save_capture(name: str, content: str, secret_user: str = "", secret_pass: str = "") -> str:
    os.makedirs(CAPTURE_DIR, exist_ok=True)
    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    path = os.path.join(CAPTURE_DIR, f"{ts}_{name}")
    with open(path, "w", encoding="utf-8") as f:
        f.write(mask_text(content, secret_user, secret_pass))
    return path


class SimpleSession:
    def __init__(self, strict_tls: bool = True):
        self.cookies: dict[tuple[str, str, str], str] = {}
        self.strict_tls = strict_tls

    def _ssl_context(self) -> ssl.SSLContext:
        if self.strict_tls:
            return ssl.create_default_context()
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        return ctx

    def _cookie_header(self, host: str, path: str) -> str:
        items = []
        for (dom, cpath, name), val in self.cookies.items():
            if host.endswith(dom) and path.startswith(cpath):
                items.append(f"{name}={val}")
        return "; ".join(items)

    def _store_set_cookies(self, host: str, header_list: list[str]) -> None:
        for sc in header_list:
            parts = sc.split(";")
            if not parts or "=" not in parts[0]:
                continue
            name, _, val = parts[0].partition("=")
            name, val = name.strip(), val.strip()
            dom, cpath = host, "/"
            for attr in parts[1:]:
                a = attr.strip()
                low = a.lower()
                if low.startswith("path="):
                    cpath = a[5:].strip() or "/"
                elif low.startswith("domain="):
                    dom = a[7:].strip().lstrip(".") or host
            self.cookies[(dom, cpath, name)] = val

    def promote_jsessionid_to_root(self, host: str = "zz.xtu.edu.cn") -> None:
        for (dom, cpath, name), val in list(self.cookies.items()):
            if name == "JSESSIONID" and host.endswith(dom):
                self.cookies[(host, "/", "JSESSIONID")] = val

    def request(self, method: str, url: str, json_body=None, timeout: int = 8):
        u = urlparse(url)
        host = u.hostname or ""
        port = u.port or (443 if u.scheme == "https" else 80)
        path = u.path or "/"
        if u.query:
            path += "?" + u.query

        headers = {
            "User-Agent": UA,
            "Accept": "application/json, text/plain, */*",
        }
        ck = self._cookie_header(host, u.path or "/")
        if ck:
            headers["Cookie"] = ck

        body = None
        if json_body is not None:
            body = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json;charset=UTF-8"

        if u.scheme == "https":
            conn = http.client.HTTPSConnection(host, port, timeout=timeout, context=self._ssl_context())
        else:
            conn = http.client.HTTPConnection(host, port, timeout=timeout)

        try:
            conn.request(method, path, body=body, headers=headers)
            resp = conn.getresponse()
            raw = resp.read()
            hdrs = {}
            set_cookies = []
            for k, v in resp.getheaders():
                kl = k.lower()
                if kl == "set-cookie":
                    set_cookies.append(v)
                hdrs[kl] = (hdrs[kl] + ", " + v) if kl in hdrs else v
            self._store_set_cookies(host, set_cookies)
            return resp.status, hdrs, raw.decode("utf-8", "replace"), set_cookies
        finally:
            conn.close()


def check_tls():
    print("\n=== [1] HTTPS Certificate Verification (zz.xtu.edu.cn) ===")
    try:
        ctx = ssl.create_default_context()
        with socket.create_connection(("zz.xtu.edu.cn", 443), timeout=6) as sock:
            with ctx.wrap_socket(sock, server_hostname="zz.xtu.edu.cn") as ssock:
                cert = ssock.getpeercert()
                print("TLS VERIFIED OK (system trust store accepted zz.xtu.edu.cn)")
                print("Subject:", cert.get("subject"))
                print("Issuer :", cert.get("issuer"))
                print("NotAfter:", cert.get("notAfter"))
                return True
    except Exception as e:
        print(f"TLS VERIFICATION FAILED: {e}")
        print("-> Record this error in docs/xtu-protocol.md section 8.4!")
        return False


def run_probe(sess: SimpleSession):
    print("\n=== [2] Captive-Portal Probe ===")
    for url in PROBE_URLS:
        try:
            status, hdrs, body, _ = sess.request("GET", url)
            loc = hdrs.get("location", "")
            print(f"GET {url} -> HTTP {status}, Location={mask_text(loc)[:120]}")
            if status in (301, 302, 303, 307, 308) and any(h in loc for h in ALLOW_HOSTS):
                qs = loc.split("?", 1)[1] if "?" in loc else ""
                p = save_capture("probe_redirect.txt", f"HTTP {status}\nLocation: {loc}\n")
                print(f"  -> DETECTED XTU PORTAL REDIRECT! Saved desensitized capture: {p}")
                return "portal", qs
            if "eportal/index.jsp" in body or "top.self.location.href" in body:
                m = re.search(r"eportal/index\.jsp\?([^'\"<\s]+)", body)
                qs = m.group(1) if m else ""
                p = save_capture("probe_html.txt", body)
                print(f"  -> DETECTED XTU PORTAL HTML! Saved desensitized capture: {p}")
                return "portal", qs
            if url.endswith("connecttest.txt") and "Microsoft Connect Test" in body:
                print("  -> ONLINE (internet reachable)")
                return "online", ""
            if status in (200, 204) and not body.strip():
                print("  -> ONLINE (204/empty)")
                return "online", ""
        except Exception as e:
            print(f"GET {url} -> ERROR: {e}")
    print("  -> DOWN (no Wi-Fi or portal unreachable)")
    return "down", ""


def check_self_service(sess: SimpleSession):
    print("\n=== [3] Unauthenticated Self-Service Reachability Check ===")
    url = f"{PORTAL_BASE}/self/index"
    try:
        status, hdrs, body, set_cookies = sess.request("GET", url)
        print(f"GET {url} -> HTTP {status}, Location={mask_text(hdrs.get('location', ''))}")
        print(f"Set-Cookie count: {len(set_cookies)}, Body length: {len(body)}")
        p = save_capture("self_index.txt", f"HTTP {status}\nHeaders: {hdrs}\n\n{body[:4000]}")
        print(f"Saved desensitized capture: {p}")
    except Exception as e:
        print(f"Self-service check failed: {e}")


def run_login_test(sess: SimpleSession, user: str, password: str, service: str | None):
    print("\n=== [4] Portal Login + Heartbeat Test ===")
    state, qs = run_probe(sess)
    if state != "portal" or not qs:
        print(f"Skip login test: probe state is '{state}' (need unauthenticated portal redirect).")
        return

    status, hdrs, _, _ = sess.request("GET", f"{PORTAL_BASE}/eportal/index.jsp?{qs}")
    loc = hdrs.get("location", "")
    sid = (parse_qs(urlparse(loc).query).get("sessionId") or [""])[0]
    sess.promote_jsessionid_to_root()
    print(f"index.jsp -> HTTP {status}, sessionId_present={bool(sid)}")
    if not sid:
        print("Failed to acquire sessionId.")
        return

    mac = (parse_qs(qs).get("mac") or [""])[0]
    payload = {
        "password": password,
        "queryString": qs,
        "service": service,
        "userId": user,
        "autoLogin": True,
        "macAddr": re.sub(r"[^0-9a-fA-F]", "", mac).lower(),
        "mode": "pc",
        "sessionId": sid,
    }
    status, _, body, _ = sess.request(
        "POST",
        f"{PORTAL_BASE}/api/aggregation/portal/portalAuthen/login",
        json_body=payload,
        timeout=12,
    )
    p = save_capture("portal_login_resp.json", body, secret_user=user, secret_pass=password)
    print(f"portalAuthen/login -> HTTP {status}, saved desensitized capture: {p}")
    print("Masked response:", mask_text(body[:400], user, password))

    time.sleep(1.5)
    hb_status, _, hb_body, _ = sess.request(
        "POST",
        f"{PORTAL_BASE}/api/aggregation/portal/flowProcedure/heartbeat",
        json_body={"sessionId": sid},
    )
    p2 = save_capture("portal_heartbeat_resp.json", hb_body, secret_user=user, secret_pass=password)
    print(f"flowProcedure/heartbeat -> HTTP {hb_status}, saved desensitized capture: {p2}")


def main() -> int:
    ap = argparse.ArgumentParser(description="XTU Net Guard M0 Live Capture & Verification Tool")
    ap.add_argument("--tls-check", action="store_true", help="Verify zz.xtu.edu.cn HTTPS certificate chain")
    ap.add_argument("--probe", action="store_true", help="Run captive-portal probe")
    ap.add_argument("--self-check", action="store_true", help="Check self-service portal reachability")
    ap.add_argument("--login-test", action="store_true", help="Test portalAuthen/login + heartbeat")
    ap.add_argument("--all", action="store_true", help="Run all checks")
    ap.add_argument("--user", default="", help="Student ID (for --login-test)")
    ap.add_argument("--service", default=None, help="Optional ISP service override")
    ap.add_argument("--insecure-tls", action="store_true", help="Diagnostic fallback if TLS chain fails")
    args = ap.parse_args()

    if not any([args.tls_check, args.probe, args.self_check, args.login_test, args.all]):
        ap.print_help()
        return 0

    sess = SimpleSession(strict_tls=not args.insecure_tls)

    if args.tls_check or args.all:
        check_tls()
    if args.probe or args.all:
        run_probe(sess)
    if args.self_check or args.all:
        check_self_service(sess)
    if args.login_test or args.all:
        user = args.user or input("Student ID: ").strip()
        pwd = getpass.getpass("Campus Net Password (hidden): ")
        run_login_test(sess, user, pwd, args.service)

    return 0


if __name__ == "__main__":
    sys.exit(main())

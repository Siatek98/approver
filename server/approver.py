#!/usr/bin/env python3
"""Approver: hasło do sudo wpisywane na telefonie, tylko przez WireGuard.

    approver-sudo <polecenie>   =  SUDO_ASKPASS=approver-askpass sudo -A <polecenie>

sudo uruchamia approver-askpass, ten pyta ten serwer przez gniazdo uniksowe (tylko ten
użytkownik), a serwer czeka, aż telefon zatwierdzi prośbę i poda hasło albo ją odrzuci.
Hasło idzie z telefonu prosto do sudo: nie trafia do agenta, do logów ani na dysk.

Telefon łączy się tylko przez WireGuard: serwer słucha wyłącznie na adresie wg0
(APPROVER_HOST), przyjmuje tylko adresy z APPROVER_NET
i wymaga tokenu parowania (~/.config/approver/token, nagłówek X-Approver-Token).
Ustawienia APPROVER_* można trzymać w ~/.config/approver/env (zmienne środowiska mają pierwszeństwo).
"""

from __future__ import annotations

import hmac
import ipaddress
import json
import os
import secrets
import socket
import socketserver
import struct
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CONFIG = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "approver"


def load_env(path: Path) -> None:
    """Wczytuje linie KLUCZ=wartość; nie nadpisuje zmiennych ustawionych w środowisku."""
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except FileNotFoundError:
        return
    for line in lines:
        key, sep, value = line.strip().partition("=")
        if sep and key.startswith("APPROVER_"):
            os.environ.setdefault(key, value.strip())


load_env(CONFIG / "env")
HOST = os.environ.get("APPROVER_HOST", "127.0.0.1")
PORT = int(os.environ.get("APPROVER_PORT", "8750"))
NET = ipaddress.ip_network(os.environ.get("APPROVER_NET", "127.0.0.0/8"))
TTL = 120  # sekund na decyzję
RUNTIME = Path(os.environ.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}")
SOCKET = Path(os.environ.get("APPROVER_SOCKET") or RUNTIME / "approver.sock")
VERSION = "1.0"


def load_token() -> str:
    CONFIG.mkdir(parents=True, exist_ok=True, mode=0o700)
    f = CONFIG / "token"
    if not f.exists():
        fd = os.open(f, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as out:
            out.write(secrets.token_urlsafe(32))
    return f.read_text().strip()


class Request:
    def __init__(self, command: str, cwd: str, prompt: str, sudo_pid: int, retry: int):
        self.id = uuid.uuid4().hex[:12]
        self.command, self.cwd, self.prompt = command, cwd, prompt
        self.sudo_pid, self.retry = sudo_pid, retry
        self.created = time.time()
        self.expires = self.created + TTL
        self.status = "pending"  # pending | approved | denied | expired
        self.password: str | None = None
        self.done = threading.Event()

    def public(self) -> dict:
        return {"id": self.id, "command": self.command, "cwd": self.cwd, "prompt": self.prompt,
                "retry": self.retry, "created": self.created, "expires": self.expires}


class Broker:
    def __init__(self):
        self.lock = threading.Condition()
        self.requests: dict[str, Request] = {}
        self.attempts: dict[int, int] = {}  # sudo pid -> ile razy już pytał (złe hasło)

    def pending(self) -> list[Request]:
        now = time.time()
        for r in self.requests.values():
            if r.status == "pending" and now > r.expires:
                r.status = "expired"
                r.done.set()
        return [r for r in self.requests.values() if r.status == "pending"]

    def ask(self, command: str, cwd: str, prompt: str, sudo_pid: int) -> Request:
        with self.lock:
            retry = self.attempts.get(sudo_pid, 0)
            self.attempts[sudo_pid] = retry + 1
            req = Request(command, cwd, prompt, sudo_pid, retry)
            self.requests[req.id] = req
            for k in [k for k, r in self.requests.items() if r.status != "pending" and time.time() - r.created > 600]:
                del self.requests[k]
            self.lock.notify_all()
        print(f"[approver] prośba {req.id}: {command!r} (próba {retry + 1})", flush=True)
        return req

    def wait_pending(self, timeout: float) -> list[Request]:
        end = time.time() + timeout
        with self.lock:
            while not self.pending() and time.time() < end:
                self.lock.wait(min(5.0, end - time.time()))
            return self.pending()

    def decide(self, rid: str, approve: bool, password: str | None) -> bool:
        with self.lock:
            r = self.requests.get(rid)
            if not r or r.status != "pending":
                return False
            r.status = "approved" if approve and password else "denied"
            r.password = password if r.status == "approved" else None
            r.done.set()
            self.lock.notify_all()
        print(f"[approver] prośba {rid}: {r.status}", flush=True)
        return True


broker = Broker()
TOKEN = ""
_bad: dict[str, list[float]] = {}  # adres -> czasy złych tokenów


# ---- gniazdo dla approver-askpass (tylko ten użytkownik) ---------------------------------
def _status(pid: int) -> dict[str, str]:
    with open(f"/proc/{pid}/status", encoding="utf-8") as f:
        return dict(line.rstrip("\n").split(":\t", 1) for line in f if ":\t" in line)


def sudo_parent(peer_pid: int) -> tuple[int, str, str]:
    """Kto pyta: musi to być proces uruchomiony przez prawdziwe sudo (rodzic o nazwie sudo
    z efektywnym uid 0, czego zwykły program nie podrobi). Polecenie i folder serwer czyta
    sam z /proc, więc na telefonie nie da się pokazać czegoś innego niż to, co sudo uruchomi."""
    ppid = int(_status(peer_pid)["PPid"].split()[0])
    st = _status(ppid)
    if st.get("Name") != "sudo" or st.get("Uid", "").split()[1:2] != ["0"]:
        raise PermissionError("prośba nie pochodzi od sudo")
    with open(f"/proc/{ppid}/cmdline", "rb") as f:
        argv = [a.decode(errors="replace") for a in f.read().split(b"\0") if a]
    cmd = argv[1:]
    while cmd and cmd[0].startswith("-"):  # opcje sudo przed poleceniem
        cmd = cmd[2:] if cmd[0] in ("-u", "-g", "-C", "-D", "-h", "-p", "-r", "-t", "-U") else cmd[1:]
    try:
        cwd = os.readlink(f"/proc/{peer_pid}/cwd")
    except OSError:
        cwd = ""
    return ppid, " ".join(cmd) or " ".join(argv), cwd


class AskHandler(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            pid, uid, _gid = struct.unpack("3i", self.request.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED,
                                                                        struct.calcsize("3i")))
            if uid != os.getuid():
                raise PermissionError("inny użytkownik")
            msg = json.loads(self.rfile.readline(65536) or b"{}")
            sudo_pid, command, cwd = sudo_parent(pid)
            req = broker.ask(command[:2000], cwd[:500], str(msg.get("prompt") or "")[:200], sudo_pid)
            req.done.wait(TTL + 5)
            with broker.lock:
                broker.pending()  # oznacza przeterminowane
                ok, password = req.status == "approved", req.password
                req.password = None
            out = {"ok": True, "password": password} if ok else {"ok": False, "reason": req.status}
            self.wfile.write((json.dumps(out) + "\n").encode())
        except Exception as e:  # noqa: BLE001
            self.wfile.write((json.dumps({"ok": False, "reason": str(e)}) + "\n").encode())


class AskServer(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    daemon_threads = True


# ---- HTTP dla telefonu (tylko wg0) -------------------------------------------------------
class PhoneHandler(BaseHTTPRequestHandler):
    server_version = "approver"

    def log_message(self, *a):
        pass

    def _send(self, code: int, obj: dict):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _allowed(self) -> bool:
        ip = self.client_address[0]
        if ipaddress.ip_address(ip) not in NET:
            self._send(403, {"error": "tylko przez WireGuard"})
            return False
        now = time.time()
        recent = [t for t in _bad.get(ip, []) if now - t < 600]
        if len(recent) >= 10:
            self._send(429, {"error": "za dużo złych tokenów, odczekaj 10 minut"})
            return False
        if not hmac.compare_digest(self.headers.get("X-Approver-Token", ""), TOKEN):
            _bad[ip] = recent + [now]
            time.sleep(1)
            self._send(401, {"error": "zły token"})
            return False
        return True

    def do_GET(self):
        if not self._allowed():
            return
        path, _, query = self.path.partition("?")
        if path == "/api/health":
            return self._send(200, {"ok": True, "version": VERSION, "host": os.uname().nodename})
        if path == "/api/pending":
            try:
                wait = min(30.0, max(0.0, float(dict(p.split("=", 1) for p in query.split("&") if "=" in p).get("wait", 0))))
            except ValueError:
                wait = 0.0
            reqs = broker.wait_pending(wait)
            return self._send(200, {"requests": [r.public() for r in reqs], "now": time.time()})
        self._send(404, {"error": "nie ma"})

    def do_POST(self):
        if not self._allowed():
            return
        if self.path != "/api/decide":
            return self._send(404, {"error": "nie ma"})
        try:
            b = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length") or 0), 8192)) or b"{}")
            ok = broker.decide(str(b.get("id")), bool(b.get("approve")), b.get("password") or None)
        except (ValueError, TypeError):
            return self._send(400, {"error": "zła prośba"})
        self._send(200 if ok else 410, {"ok": ok} if ok else {"error": "prośba już nieaktualna"})


def main():
    global TOKEN
    TOKEN = load_token()
    SOCKET.parent.mkdir(parents=True, exist_ok=True)
    if SOCKET.exists():
        SOCKET.unlink()
    old = os.umask(0o177)  # gniazdo 0600: tylko ten użytkownik
    ask = AskServer(str(SOCKET), AskHandler)
    os.umask(old)
    threading.Thread(target=ask.serve_forever, daemon=True).start()
    ThreadingHTTPServer.daemon_threads = True
    phone = ThreadingHTTPServer((HOST, PORT), PhoneHandler)
    print(f"[approver] telefon: http://{HOST}:{PORT} (tylko {NET}), gniazdo: {SOCKET}", flush=True)
    phone.serve_forever()


if __name__ == "__main__":
    main()

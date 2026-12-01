import http.client
import ipaddress
import json
import os
import subprocess
import sys
import threading
import time
from http.server import ThreadingHTTPServer

import approver
import pytest


@pytest.fixture
def broker(monkeypatch):
    b = approver.Broker()
    monkeypatch.setattr(approver, "broker", b)
    return b


@pytest.fixture
def phone(broker, monkeypatch):
    """Real HTTP server on a free loopback port; returns call(method, path, body, token)."""
    monkeypatch.setattr(approver, "TOKEN", "good-token")
    monkeypatch.setattr(approver, "NET", ipaddress.ip_network("127.0.0.0/8"))
    monkeypatch.setattr(approver, "_bad", {})
    monkeypatch.setattr(approver.time, "sleep", lambda _s: None)  # skip the 1 s penalty for a bad token
    srv = ThreadingHTTPServer(("127.0.0.1", 0), approver.PhoneHandler)
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()

    def call(method, path, body=None, token="good-token"):
        c = http.client.HTTPConnection("127.0.0.1", srv.server_port, timeout=5)
        c.request(method, path, json.dumps(body) if body is not None else None, {"X-Approver-Token": token})
        r = c.getresponse()
        return r.status, json.loads(r.read())

    yield call
    srv.shutdown()
    srv.server_close()


def test_approved_request_carries_password_once_decided(broker):
    req = broker.ask("id", "/tmp", "", 10)
    assert broker.decide(req.id, True, "pw")
    assert (req.status, req.password, req.done.is_set()) == ("approved", "pw", True)


@pytest.mark.parametrize("approve,password", [(False, "pw"), (True, None), (True, "")])
def test_denied_request_never_keeps_password(broker, approve, password):
    req = broker.ask("id", "/tmp", "", 10)
    broker.decide(req.id, approve, password)
    assert (req.status, req.password) == ("denied", None)


def test_request_can_be_decided_only_once(broker):
    req = broker.ask("id", "/tmp", "", 10)
    assert broker.decide(req.id, False, None)
    assert not broker.decide(req.id, True, "pw")
    assert not broker.decide("unknown", True, "pw")


def test_expired_request_cannot_be_approved(broker):
    req = broker.ask("id", "/tmp", "", 10)
    req.expires = time.time() - 1
    assert broker.pending() == []
    assert req.status == "expired" and req.done.is_set()
    assert not broker.decide(req.id, True, "pw")


def test_retry_counter_is_per_sudo_process(broker):
    assert [broker.ask("id", "", "", pid).retry for pid in (1, 1, 2)] == [0, 1, 0]


def test_public_view_has_no_password(broker):
    req = broker.ask("id", "/tmp", "", 10)
    broker.decide(req.id, True, "pw")
    assert "pw" not in json.dumps(req.public())


def test_phone_sees_and_approves_pending_request(phone, broker):
    req = broker.ask("systemctl restart nginx", "/srv", "", 10)
    status, body = phone("GET", "/api/pending")
    assert status == 200
    assert [r["command"] for r in body["requests"]] == ["systemctl restart nginx"]
    assert phone("POST", "/api/decide", {"id": req.id, "approve": True, "password": "pw"})[0] == 200
    assert req.status == "approved"
    assert phone("POST", "/api/decide", {"id": req.id, "approve": True, "password": "pw"})[0] == 410


def test_bad_token_is_rejected_and_then_locked_out(phone):
    for _ in range(10):
        assert phone("GET", "/api/health", token="wrong")[0] == 401
    assert phone("GET", "/api/health", token="good-token")[0] == 429


def test_client_outside_network_is_rejected_before_token_check(phone, monkeypatch):
    monkeypatch.setattr(approver, "NET", ipaddress.ip_network("10.0.0.0/24"))
    assert phone("GET", "/api/health")[0] == 403


def test_unknown_path(phone):
    assert phone("GET", "/api/nope")[0] == 404
    assert phone("POST", "/api/nope", {})[0] == 404


def test_request_not_started_by_sudo_is_refused():
    child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
    try:
        with pytest.raises(PermissionError):
            approver.sudo_parent(child.pid)
    finally:
        child.kill()
        child.wait()


@pytest.mark.parametrize("args,expected", [
    (["-A", "ufw", "status"], "ufw status"),
    (["-A", "-u", "postgres", "psql", "-l"], "psql -l"),
    (["-A", "-n", "id"], "id"),
])
def test_command_is_read_from_proc_without_sudo_options(monkeypatch, tmp_path, args, expected):
    """_status and cmdline are substituted: a root-owned sudo process is not available in tests."""
    cmdline = tmp_path / "cmdline"
    cmdline.write_bytes(b"\0".join(a.encode() for a in ["sudo", *args]) + b"\0")
    sudo_pid = 999_999_999
    monkeypatch.setattr(approver, "_status", lambda pid: (
        {"Name": "sudo", "Uid": "1000\t0\t0\t0"} if pid == sudo_pid else {"PPid": str(sudo_pid)}))
    monkeypatch.setattr(approver, "open", lambda _path, mode: cmdline.open(mode), raising=False)
    assert approver.sudo_parent(os.getpid()) == (sudo_pid, expected, os.getcwd())


def test_config_file_does_not_override_environment(tmp_path, monkeypatch):
    f = tmp_path / "env"
    f.write_text("# comment\nAPPROVER_HOST=10.0.0.1\nAPPROVER_PORT=9999\nPATH=/evil\n")
    monkeypatch.setenv("APPROVER_HOST", "127.0.0.1")
    monkeypatch.delenv("APPROVER_PORT", raising=False)
    path = os.environ["PATH"]
    approver.load_env(f)
    assert os.environ["APPROVER_HOST"] == "127.0.0.1"
    assert os.environ["APPROVER_PORT"] == "9999"
    assert os.environ["PATH"] == path
    monkeypatch.delenv("APPROVER_PORT")


def test_missing_config_file_is_fine(tmp_path):
    approver.load_env(tmp_path / "missing")


def test_token_is_created_private_and_reused(tmp_path, monkeypatch):
    monkeypatch.setattr(approver, "CONFIG", tmp_path / "approver")
    token = approver.load_token()
    assert len(token) >= 32
    assert (tmp_path / "approver" / "token").stat().st_mode & 0o777 == 0o600
    assert approver.load_token() == token

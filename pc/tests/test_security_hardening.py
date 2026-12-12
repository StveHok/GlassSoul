from __future__ import annotations

from pathlib import Path

from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.services.security import IpSecurityGuard, verify_bearer_token
from tests.conftest import FakeASR, FakeEngine, FakeTTSProvider, make_jpeg_bytes, make_wav_bytes

TOKEN = "super-strong-gateway-token-2026"
AUTH = {"Authorization": f"Bearer {TOKEN}"}


def _build_hardened_app(
    tmp_path: Path,
    *,
    max_upload_bytes: int = 10 * 1024 * 1024,
    public_hardening: bool = True,
    security: IpSecurityGuard | None = None,
):
    settings = Settings(
        _env_file=None,
        gateway_token=TOKEN,
        active_engine="agy",
        public_hardening=public_hardening,
        max_upload_bytes=max_upload_bytes,
        agy_sandbox_readonly=True,
        agy_prewarm_on_startup=False,
        data_dir=str(tmp_path / "data"),
    )
    app = create_app(
        settings=settings,
        asr=FakeASR(transcript="你好世界", latency_ms=20),  # type: ignore[arg-type]
        agy_engine=FakeEngine("agy", "gemini-4-hydrogen-low", native_audio=False),
        openai_engine=FakeEngine("openai_compat", "deepseek-chat", native_audio=False),
        tts_provider=FakeTTSProvider(latency_ms=10),
        security=security,
        env_path=tmp_path / ".env",
    )
    return app


def test_verify_bearer_token_constant_time_and_unicode():
    assert verify_bearer_token("abc", "abc") is True
    assert verify_bearer_token("abc", "abd") is False
    assert verify_bearer_token("", "abc") is False
    assert verify_bearer_token(None, "abc") is False
    assert verify_bearer_token("中文token", "中文token") is True
    assert verify_bearer_token("中文token", "abc") is False
    assert verify_bearer_token(None, "") is True


def test_public_edge_strict_404_whitelist_and_localhost_200(tmp_path: Path):
    app = _build_hardened_app(tmp_path)

    # Save a sample photo so /v1/photos/sample123.jpg exists on disk
    photos_dir = tmp_path / "data" / "photos"
    photos_dir.mkdir(parents=True, exist_ok=True)
    (photos_dir / "sample123.jpg").write_bytes(make_jpeg_bytes())

    # 1. Localhost browser (127.0.0.1, NO X-Public-Edge header) gets full access (200)
    local_client = TestClient(app, client=("127.0.0.1", 50123))
    assert local_client.get("/").status_code == 200
    assert local_client.get("/v1/dashboard/state").status_code == 200
    assert local_client.get("/v1/photos/sample123.jpg").status_code == 200
    assert local_client.post("/v1/config/engine", json={"agy_model": "gemini-4-neon-high"}).status_code == 200
    # Swagger / OpenAPI disabled when public_hardening=True
    assert local_client.get("/docs").status_code == 404
    assert local_client.get("/redoc").status_code == 404
    assert local_client.get("/openapi.json").status_code == 404

    # 2. Public edge via Caddy (127.0.0.1 + X-Public-Edge: 1) blocks ALL non-whitelisted routes with 404
    pub_headers = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400:1221:3fb::99", **AUTH}
    blocked_cases = [
        ("GET", "/"),
        ("GET", "/v1/dashboard/state"),
        ("POST", "/v1/dashboard/test-text"),
        ("GET", "/v1/photos/sample123.jpg"),
        ("POST", "/v1/config/engine"),
        ("POST", "/v1/agy/prewarm"),
        ("GET", "/docs"),
        ("GET", "/redoc"),
        ("GET", "/openapi.json"),
        ("DELETE", "/v1/dashboard/history"),
    ]
    for method, path in blocked_cases:
        resp = local_client.request(method, path, headers=pub_headers)
        assert resp.status_code == 404, f"Expected 404 for public {method} {path}, got {resp.status_code}"

    # 3. Direct public IPv6 without X-Public-Edge header ALSO blocked with 404 (defense-in-depth)
    direct_pub_client = TestClient(app, client=("2403:d400:1221:3fb::88", 54321))
    assert direct_pub_client.get("/", headers=AUTH).status_code == 404
    assert direct_pub_client.get("/v1/dashboard/state", headers=AUTH).status_code == 404
    assert direct_pub_client.get("/v1/photos/sample123.jpg", headers=AUTH).status_code == 404

    # 4. Whitelisted /v1/turn works over public edge with valid Bearer token
    r_turn = local_client.post(
        "/v1/turn",
        headers=pub_headers,
        data={"session_id": "pub-s1"},
        files={"audio": ("turn.wav", make_wav_bytes(), "audio/wav")},
    )
    assert r_turn.status_code == 200
    assert r_turn.json()["status"] == "done"

    # Security audit events recorded blocked attempts for local dashboard
    st = local_client.get("/v1/dashboard/state").json()
    assert st["security"]["blocked_count"] >= len(blocked_cases)
    assert len(st["security"]["recent_events"]) > 0


def test_public_health_redacts_unauth_and_reveals_auth(tmp_path: Path):
    app = _build_hardened_app(tmp_path)
    caddy_client = TestClient(app, client=("127.0.0.1", 50200))

    # Unauthenticated public /v1/health -> ONLY {"ok": true, "auth_ok": false}
    r_unauth = caddy_client.get(
        "/v1/health",
        headers={"X-Public-Edge": "1", "X-Real-IP": "2403:d400::5"},
    )
    assert r_unauth.status_code == 200
    body_unauth = r_unauth.json()
    assert body_unauth == {"ok": True, "auth_ok": False}
    assert "lan_ips" not in body_unauth
    assert "engine" not in body_unauth
    assert "model" not in body_unauth

    # Authenticated public /v1/health (Android Test Connection) -> full JSON payload
    r_auth = caddy_client.get(
        "/v1/health",
        headers={"X-Public-Edge": "1", "X-Real-IP": "2403:d400::5", **AUTH},
    )
    assert r_auth.status_code == 200
    body_auth = r_auth.json()
    assert body_auth["ok"] is True
    assert body_auth["auth_ok"] is True
    assert body_auth["engine"] == "agy"
    assert body_auth["model"] == "gemini-4-hydrogen-low"
    assert body_auth["public_hardening"] is True
    assert body_auth["agy_sandbox_readonly"] is True
    assert isinstance(body_auth["lan_ips"], list)


def test_brute_force_ip_lockout_isolated_per_ip_and_antispoof(tmp_path: Path):
    guard = IpSecurityGuard(auth_fail_threshold=10, auth_fail_window_s=300.0, ban_duration_s=900.0)
    app = _build_hardened_app(tmp_path, security=guard)
    caddy_client = TestClient(app, client=("127.0.0.1", 50300))
    wav = make_wav_bytes()

    attacker_headers = {
        "X-Public-Edge": "1",
        "X-Real-IP": "2403:d400::bad1",
        "Authorization": "Bearer wrong-token",
    }
    # 10 failed auth attempts -> 401 each, triggering 900s ban on 10th failure
    for i in range(10):
        resp = caddy_client.post(
            "/v1/turn",
            headers=attacker_headers,
            data={"session_id": "s-bad"},
            files={"audio": ("turn.wav", wav, "audio/wav")},
        )
        assert resp.status_code == 401, f"Attempt {i + 1} expected 401, got {resp.status_code}"

    # 11th request from banned IP returns 429 EVEN WITH VALID TOKEN!
    banned_resp = caddy_client.post(
        "/v1/turn",
        headers={"X-Public-Edge": "1", "X-Real-IP": "2403:d400::bad1", **AUTH},
        data={"session_id": "s-bad"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert banned_resp.status_code == 429
    assert int(banned_resp.headers.get("retry-after", "0")) > 0

    # Another IP is completely unaffected!
    good_resp = caddy_client.post(
        "/v1/turn",
        headers={"X-Public-Edge": "1", "X-Real-IP": "2403:d400::good2", **AUTH},
        data={"session_id": "s-good"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert good_resp.status_code == 200
    assert good_resp.json()["status"] == "done"

    # Anti-spoofing: direct non-loopback caller cannot spoof X-Real-IP to escape ban or become localhost
    spoof_client = TestClient(app, client=("203.0.113.50", 44444))
    for i in range(10):
        r = spoof_client.post(
            "/v1/turn",
            headers={"X-Real-IP": f"10.0.0.{i}", "Authorization": "Bearer wrong"},
            data={"session_id": "spoof"},
            files={"audio": ("turn.wav", wav, "audio/wav")},
        )
        assert r.status_code == 401
    # Still banned by true peer IP 203.0.113.50 even when spoofing X-Real-IP=127.0.0.1
    r_spoof_banned = spoof_client.post(
        "/v1/turn",
        headers={"X-Real-IP": "127.0.0.1", **AUTH},
        data={"session_id": "spoof"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert r_spoof_banned.status_code == 429


def test_rate_limit_on_turn_and_health(tmp_path: Path):
    guard = IpSecurityGuard(turn_rate_limit_per_min=20, health_rate_limit_per_min=30)
    app = _build_hardened_app(tmp_path, security=guard)
    client = TestClient(app, client=("127.0.0.1", 50400))

    # 30 health calls allowed, 31st -> 429
    h_headers = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400::rl1", **AUTH}
    for _ in range(30):
        assert client.get("/v1/health", headers=h_headers).status_code == 200
    assert client.get("/v1/health", headers=h_headers).status_code == 429

    # 20 turn calls allowed, 21st -> 429
    t_headers = {"X-Public-Edge": "1", "X-Real-IP": "2403:d400::rl2", **AUTH}
    wav = make_wav_bytes(duration_s=0.1)
    for _ in range(20):
        r = client.post(
            "/v1/turn",
            headers=t_headers,
            data={"session_id": "rl"},
            files={"audio": ("turn.wav", wav, "audio/wav")},
        )
        assert r.status_code == 200
    r21 = client.post(
        "/v1/turn",
        headers=t_headers,
        data={"session_id": "rl"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert r21.status_code == 429


def test_max_upload_size_returns_413(tmp_path: Path):
    # Default 10MB limit rejects >10MB upload with 413
    app_10mb = _build_hardened_app(tmp_path)
    client = TestClient(app_10mb, client=("127.0.0.1", 50500))

    oversized = b"0" * (10 * 1024 * 1024 + 4096)
    r_big = client.post(
        "/v1/turn",
        headers={"X-Public-Edge": "1", "X-Real-IP": "2403:d400::big", **AUTH},
        data={"session_id": "big"},
        files={"audio": ("big.wav", oversized, "audio/wav")},
    )
    assert r_big.status_code == 413

    # Also verify streaming enforcement with small custom limit when Content-Length omitted/checked
    app_small = _build_hardened_app(tmp_path / "small", max_upload_bytes=1024)
    small_client = TestClient(app_small, client=("127.0.0.1", 50501))
    r_small_big = small_client.post(
        "/v1/turn",
        headers=AUTH,
        data={"session_id": "big2"},
        files={"audio": ("turn.wav", make_wav_bytes(duration_s=0.5), "audio/wav")},
    )
    assert r_small_big.status_code == 413

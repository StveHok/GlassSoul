from __future__ import annotations

from tests.conftest import make_jpeg_bytes, make_wav_bytes


def test_health_auth_states(make_test_app):
    client, _, _ = make_test_app(token="my-secret-token")

    # Missing token -> still 200 on /v1/health, auth_ok=False
    resp = client.get("/v1/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is True
    assert body["auth_ok"] is False
    assert body["engine"] == "agy"
    assert body["model"] == "gemini-4-hydrogen-low"
    assert body["tts"] == "edge"
    assert isinstance(body["lan_ips"], list)

    # Wrong token -> auth_ok=False
    resp_bad = client.get("/v1/health", headers={"Authorization": "Bearer wrong"})
    assert resp_bad.status_code == 200
    assert resp_bad.json()["auth_ok"] is False

    # Valid token -> auth_ok=True
    resp_ok = client.get("/v1/health", headers={"Authorization": "Bearer my-secret-token"})
    assert resp_ok.status_code == 200
    assert resp_ok.json()["auth_ok"] is True


def test_health_open_when_token_empty(make_test_app):
    client, _, _ = make_test_app(token="")
    resp = client.get("/v1/health")
    assert resp.status_code == 200
    assert resp.json()["auth_ok"] is True


def test_turn_and_photo_require_valid_bearer_token(make_test_app):
    client, _, _ = make_test_app(token="strong-token-123")
    wav = make_wav_bytes()
    jpg = make_jpeg_bytes()

    # Missing header -> 401
    r1 = client.post(
        "/v1/turn",
        data={"session_id": "s1"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert r1.status_code == 401

    # Wrong header scheme -> 401
    r2 = client.post(
        "/v1/turn",
        headers={"Authorization": "Basic strong-token-123"},
        data={"session_id": "s1"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert r2.status_code == 401

    # Wrong token -> 401
    r3 = client.post(
        "/v1/turn",
        headers={"Authorization": "Bearer nope"},
        data={"session_id": "s1"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert r3.status_code == 401

    # Photo endpoint also requires auth -> 401
    r4 = client.post(
        "/v1/turn/fake-id/photo",
        files={"image": ("photo.jpg", jpg, "image/jpeg")},
    )
    assert r4.status_code == 401

    # Valid token on unknown turn_id -> 404
    r5 = client.post(
        "/v1/turn/non-existent-id/photo",
        headers={"Authorization": "Bearer strong-token-123"},
        files={"image": ("photo.jpg", jpg, "image/jpeg")},
    )
    assert r5.status_code == 404

    # Valid token on /v1/turn -> 200
    r6 = client.post(
        "/v1/turn",
        headers={"Authorization": "Bearer strong-token-123"},
        data={"session_id": "s1"},
        files={"audio": ("turn.wav", wav, "audio/wav")},
    )
    assert r6.status_code == 200
    assert r6.json()["status"] == "done"


def test_config_engine_auth_and_live_switch(make_test_app):
    client, _, deps = make_test_app(token="cfg-token")

    # Non-loopback client without token -> 401
    r_unauth = client.post("/v1/config/engine", json={"active_engine": "openai_compat"})
    assert r_unauth.status_code == 401

    # Valid Bearer token -> live switches engine, proxy, model, and writes .env on save=True
    r_ok = client.post(
        "/v1/config/engine",
        headers={"Authorization": "Bearer cfg-token"},
        json={
            "active_engine": "openai_compat",
            "openai_base_url": "https://api.deepseek.com/v1",
            "openai_model": "deepseek-reasoner",
            "openai_api_key": "sk-fake-key-123",
            "openai_proxy": "http://127.0.0.1:7897",
            "save": True,
        },
    )
    assert r_ok.status_code == 200
    body = r_ok.json()
    assert body["ok"] is True
    assert body["saved"] is True
    assert body["engine"] == "openai_compat"
    assert body["model"] == "deepseek-reasoner"
    assert body["has_openai_api_key"] is True
    assert body["openai_proxy"] == "http://127.0.0.1:7897"
    assert "sk-fake-key-123" not in r_ok.text

    # Confirm /v1/health reflects live switch immediately
    h = client.get("/v1/health", headers={"Authorization": "Bearer cfg-token"}).json()
    assert h["engine"] == "openai_compat"
    assert h["model"] == "deepseek-reasoner"

    # Confirm saved into temp .env
    env_text = deps["env_path"].read_text(encoding="utf-8")
    assert "ACTIVE_ENGINE=openai_compat" in env_text
    assert "OPENAI_MODEL=deepseek-reasoner" in env_text
    assert "OPENAI_PROXY=http://127.0.0.1:7897" in env_text

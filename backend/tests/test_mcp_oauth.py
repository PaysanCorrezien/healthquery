from __future__ import annotations

import base64
import hashlib
import secrets
from contextlib import asynccontextmanager

import httpx
import pytest
from db.database import fetch_all, init_db
from fastapi import FastAPI
from mcp.server.auth.provider import AuthorizationParams
from mcp.shared.auth import (
    InvalidRedirectUriError,
    InvalidScopeError,
    OAuthClientInformationFull,
)
from pydantic import AnyUrl
from routers.mcp import create_mcp_app, metadata_router
from services import mcp_oauth
from services.browser_auth import AUTH_STATE_KEY
from services.config_store import set_config_value
from services.mcp_oauth import oauth_provider
from services.seed_data import seed_sample_health_data


@asynccontextmanager
async def _app():
    mcp_app = create_mcp_app()

    @asynccontextmanager
    async def lifespan(app):
        async with mcp_app.lifespan(app):
            yield

    app = FastAPI(lifespan=lifespan)
    app.include_router(metadata_router)
    app.mount("/mcp", mcp_app)
    async with lifespan(app):
        yield app


@pytest.mark.asyncio
async def test_oauth_discovery_pkce_token_tool_refresh_and_revoke(monkeypatch):
    monkeypatch.setenv("HEALTHQUERY_MCP_ISSUER_URL", "http://testserver/mcp")
    monkeypatch.setenv("HEALTHQUERY_MCP_RESOURCE_URL", "http://testserver/mcp")
    await init_db()
    await seed_sample_health_data()
    token_columns = {row["name"] for row in await fetch_all("PRAGMA table_info(mcp_oauth_tokens)")}
    assert "token" not in token_columns
    assert "state" not in {row["name"] for row in await fetch_all("PRAGMA table_info(mcp_oauth_requests)")}
    async with _app() as app:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
            metadata = await client.get("/mcp/.well-known/oauth-authorization-server")
            assert metadata.status_code == 200
            assert metadata.json()["code_challenge_methods_supported"] == ["S256"]
            assert metadata.json()["token_endpoint_auth_methods_supported"] == ["none"]
            assert metadata.json()["client_id_metadata_document_supported"] is True

            registration = await client.post(
                "/mcp/register",
                json={
                    "redirect_uris": ["http://127.0.0.1/callback"],
                    "token_endpoint_auth_method": "none",
                    "scope": "health:read health:sql",
                    "grant_types": ["authorization_code", "refresh_token"],
                    "response_types": ["code"],
                },
            )
            assert registration.status_code == 201
            client_info = registration.json()
            client_record = OAuthClientInformationFull.model_validate(client_info)

            verifier = secrets.token_urlsafe(32)
            challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
            authorization_redirect = await oauth_provider.authorize(
                client_record,
                AuthorizationParams(
                    state="client-state",
                    scopes=["health:read", "health:sql"],
                    code_challenge=challenge,
                    redirect_uri=AnyUrl("http://127.0.0.1/callback"),
                    redirect_uri_provided_explicitly=True,
                    resource="http://testserver/mcp",
                ),
            )
            state = authorization_redirect.split("state=", 1)[1]
            callback = await oauth_provider.approve(state)
            assert "iss=http%3A%2F%2Ftestserver%2Fmcp" in callback
            code = callback.split("code=", 1)[1].split("&", 1)[0]
            token_response = await client.post(
                "/mcp/token",
                data={
                    "grant_type": "authorization_code",
                    "code": code,
                    "redirect_uri": "http://127.0.0.1/callback",
                    "client_id": client_record.client_id,
                    "code_verifier": verifier,
                },
            )
            assert token_response.status_code == 200
            tokens = token_response.json()
            headers = {"Authorization": f"Bearer {tokens['access_token']}", "Accept": "application/json, text/event-stream"}
            initialize = await client.post(
                "/mcp/",
                headers=headers,
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "oauth", "version": "1"}}},
            )
            assert initialize.status_code == 200
            call = await client.post(
                "/mcp/",
                headers=headers,
                json={"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "query_sql", "arguments": {"sql": "SELECT COUNT(*) AS count FROM workouts"}}},
            )
            assert call.status_code == 200
            assert '"count"' in call.text

            refreshed = await client.post(
                "/mcp/token",
                data={"grant_type": "refresh_token", "refresh_token": tokens["refresh_token"], "client_id": client_record.client_id},
            )
            assert refreshed.status_code == 200
            revoked = await client.post("/mcp/revoke", data={"token": refreshed.json()["access_token"], "client_id": client_record.client_id})
            assert revoked.status_code == 200


@pytest.mark.asyncio
async def test_authorization_server_discovery_supports_path_insertion_and_compatibility(monkeypatch):
    issuer = "https://health.example.com/mcp"
    monkeypatch.setenv("HEALTHQUERY_MCP_ISSUER_URL", issuer)
    monkeypatch.setenv("HEALTHQUERY_MCP_RESOURCE_URL", issuer)

    async with _app() as app:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url=issuer.removesuffix("/mcp")) as client:
            for path in (
                "/.well-known/oauth-authorization-server/mcp",
                "/mcp/.well-known/oauth-authorization-server",
            ):
                metadata = await client.get(path)
                assert metadata.status_code == 200
                assert metadata.headers["content-type"].split(";", 1)[0] == "application/json"
                payload = metadata.json()
                assert payload["issuer"] == issuer
                assert payload["authorization_endpoint"] == f"{issuer}/authorize"
                assert payload["token_endpoint"] == f"{issuer}/token"
                assert payload["registration_endpoint"] == f"{issuer}/register"
                assert payload["revocation_endpoint"] == f"{issuer}/revoke"


@pytest.mark.asyncio
async def test_cimd_loads_public_metadata_and_requires_exact_redirect(monkeypatch):
    mcp_oauth._cimd_cache.clear()
    client_id = "https://example.com/oauth/client-metadata.json"

    async def fake_fetch(_):
        return {
            "client_id": client_id,
            "client_name": "Example client",
            "redirect_uris": ["http://127.0.0.1:43123/callback"],
            "grant_types": ["authorization_code"],
            "response_types": ["code"],
            "token_endpoint_auth_method": "none",
        }

    monkeypatch.setattr(
        mcp_oauth,
        "_fetch_cimd_document",
        fake_fetch,
    )
    client = await oauth_provider.get_client(client_id)
    assert client is not None
    assert client.client_id == client_id
    assert client.client_secret is None
    assert client.validate_scope("health:read") == ["health:read"]
    with pytest.raises(InvalidScopeError):
        client.validate_scope("health:sql")
    assert str(client.validate_redirect_uri(AnyUrl("http://127.0.0.1:43123/callback"))) == "http://127.0.0.1:43123/callback"
    with pytest.raises(InvalidRedirectUriError):
        client.validate_redirect_uri(AnyUrl("http://127.0.0.1:43123/callback/"))


@pytest.mark.asyncio
async def test_cimd_rejects_mismatch_and_ssrf_urls(monkeypatch):
    mcp_oauth._cimd_cache.clear()
    client_id = "https://example.com/oauth/client-metadata.json"

    async def fake_fetch(_):
        return {
            "client_id": "https://attacker.example/client.json",
            "client_name": "Wrong identity",
            "redirect_uris": ["http://127.0.0.1/callback"],
            "token_endpoint_auth_method": "none",
        }

    monkeypatch.setattr(
        mcp_oauth,
        "_fetch_cimd_document",
        fake_fetch,
    )
    assert await oauth_provider.get_client(client_id) is None
    assert await oauth_provider.get_client("http://127.0.0.1/client.json") is None
    assert await oauth_provider.get_client("https://user:pass@example.com/client.json") is None
    assert await oauth_provider.get_client("https://example.com/client.json#fragment") is None


@pytest.mark.asyncio
async def test_cimd_fetch_handles_redirects_and_bounded_body(monkeypatch):
    monkeypatch.setattr(mcp_oauth, "_resolved_public_host", lambda _: True)
    real_async_client = httpx.AsyncClient
    requests: list[str] = []

    async def handler(request):
        requests.append(str(request.url))
        if request.url.path == "/start":
            return httpx.Response(302, headers={"location": "/client.json"}, request=request)
        return httpx.Response(200, content=b'{"ok": true}', request=request)

    transport = httpx.MockTransport(handler)

    def make_client(*args, **kwargs):
        return real_async_client(*args, transport=transport, **kwargs)

    monkeypatch.setattr(mcp_oauth.httpx, "AsyncClient", make_client)
    assert await mcp_oauth._fetch_cimd_document("https://example.com/start") == {"ok": True}
    assert requests == ["https://example.com/start", "https://example.com/client.json"]

    async def oversized_handler(request):
        return httpx.Response(
            200,
            content=b"x" * (mcp_oauth.CIMD_MAX_DOCUMENT_BYTES + 1),
            request=request,
        )

    monkeypatch.setattr(mcp_oauth.httpx, "AsyncClient", lambda *args, **kwargs: real_async_client(
        *args, transport=httpx.MockTransport(oversized_handler), **kwargs
    ))
    with pytest.raises(ValueError, match="too large"):
        await mcp_oauth._fetch_cimd_document("https://example.com/large.json")


@pytest.mark.asyncio
async def test_oauth_consent_inline_password_preserves_state(monkeypatch):
    monkeypatch.setenv("HEALTHQUERY_MCP_ISSUER_URL", "http://testserver/mcp")
    monkeypatch.setenv("HEALTHQUERY_MCP_RESOURCE_URL", "http://testserver/mcp")
    await init_db()
    await set_config_value(
        AUTH_STATE_KEY,
        {"enrolled": True, "session_secret": secrets.token_urlsafe(48)},
    )
    async with _app() as app:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as client:
            registration = await client.post(
                "/mcp/register",
                json={"redirect_uris": ["http://127.0.0.1/callback"], "token_endpoint_auth_method": "none"},
            )
            assert registration.status_code == 201
            client_record = OAuthClientInformationFull.model_validate(registration.json())
            verifier = secrets.token_urlsafe(32)
            challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
            authorization_redirect = await oauth_provider.authorize(
                client_record,
                AuthorizationParams(
                    state="client-state",
                    scopes=["health:read"],
                    code_challenge=challenge,
                    redirect_uri=AnyUrl("http://127.0.0.1/callback"),
                    redirect_uri_provided_explicitly=True,
                    resource="http://testserver/mcp",
                ),
            )
            state = authorization_redirect.split("state=", 1)[1]
            consent = await client.get(f"/mcp/oauth/consent?state={state}")
            assert consent.status_code == 200
            assert "Owner password" in consent.text
            assert "Authenticator" not in consent.text
            assert "TOTP" not in consent.text

            logged_in = await client.post(
                "/mcp/oauth/consent",
                data={
                    "state": state,
                    "password": "correct horse battery staple",
                },
                headers={"Origin": "http://testserver"},
                follow_redirects=False,
            )
            assert logged_in.status_code == 303
            assert "healthquery_session=" in logged_in.headers["set-cookie"]
            assert logged_in.headers["location"].startswith("/mcp/oauth/consent?state=")

            consent = await client.get(logged_in.headers["location"])
            assert consent.status_code == 200
            assert "Allow read access" in consent.text
            approved = await client.post(
                "/mcp/oauth/consent",
                data={"state": state, "decision": "approve"},
                headers={"Origin": "http://testserver"},
                follow_redirects=False,
            )
            assert approved.status_code == 302
            assert "code=" in approved.headers["location"]

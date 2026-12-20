import gzip
import json
import time
from functools import cached_property
from unittest.mock import AsyncMock, MagicMock

import fakeredis.aioredis
import httpx
import pytest
from fastapi import Request

from proxy.app import (
    DEFAULT_TOGGLES,
    BackendResponse,
    accepts_gzip,
    app,
    filter_hop_headers,
    load_shed_message,
)
from proxy.cache import ResponseCache
from proxy.config import LaneConfig, LanesConfig, ProxySettings
from proxy.lanes import RequestLanes

BACKEND_JSON = json.dumps({"items": []})
BACKEND_HEADERS = {"content-type": "application/json", "cmr-hits": "5"}


def make_lanes_config(**overrides):
    defaults = {
        "express_permits": 200,
        "standard_permits": 150,
        "heavy_permits": 50,
        "express_cache_ttl": 10,
    }
    defaults.update(overrides)
    return LanesConfig(
        lanes=[
            LaneConfig(
                name="express",
                permits=defaults["express_permits"],
                overflow="standard",
                cache_ttl=defaults["express_cache_ttl"],
                default=True,
            ),
            LaneConfig(
                name="standard",
                permits=defaults["standard_permits"],
                cache_ttl=15,
            ),
            LaneConfig(
                name="heavy",
                permits=defaults["heavy_permits"],
                cache_ttl=30,
                retry_after=10,
            ),
        ]
    )


class FakeBackendResponse:
    """Stands in for the context manager returned by httpx.AsyncClient.stream."""

    def __init__(self, status_code, body, headers):
        self.status_code = status_code
        self.body = body
        self.headers = httpx.Headers(headers)

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc_info):
        return None

    async def aiter_raw(self):
        yield self.body


def make_backend_response(
    status_code=200,
    body=BACKEND_JSON,
    headers=None,
):
    return FakeBackendResponse(status_code, body.encode(), headers or BACKEND_HEADERS)


@pytest.fixture
async def client():
    """Test client with fakeredis and mocked backend."""
    fake_redis = fakeredis.aioredis.FakeRedis()
    config = make_lanes_config()

    settings = ProxySettings()
    app.state.settings = settings
    app.state.redis = fake_redis
    app.state.lanes_config = config
    app.state.lanes = RequestLanes(config, fake_redis)
    app.state.cache = ResponseCache(fake_redis, settings.max_cache_response_bytes)
    app.state.toggles = dict(DEFAULT_TOGGLES)
    app.state.backend = AsyncMock(spec=httpx.AsyncClient)
    app.state.backend.get = AsyncMock(return_value=make_backend_response())
    app.state.backend.stream = MagicMock(return_value=make_backend_response())

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as c:
        yield c

    await fake_redis.aclose()


# Routing


class TestRouting:
    async def test_search_request_is_proxied(self, client):
        resp = await client.get("/search/granules.json?provider=POCLOUD")
        assert resp.status_code == 200
        assert resp.json() == {"items": []}

    async def test_health_returns_cmr_format(self, client):
        """Health check matches CMR's ok?/dependencies format."""
        app.state.backend.get.return_value = make_backend_response()
        resp = await client.get("/health")
        assert resp.status_code == 200
        data = resp.json()
        assert data["ok?"] is True
        assert "dependencies" in data
        assert data["dependencies"]["redis"]["ok?"] is True
        assert data["dependencies"]["search"]["ok?"] is True

    async def test_health_includes_lane_status(self, client):
        """Health check includes per-lane utilization."""
        app.state.backend.get.return_value = make_backend_response()
        resp = await client.get("/health")
        data = resp.json()
        deps = data["dependencies"]
        assert "lane-express" in deps
        assert "lane-standard" in deps
        assert "lane-heavy" in deps
        assert deps["lane-heavy"]["permits"] == 50
        assert deps["lane-heavy"]["active"] == 0
        assert deps["lane-heavy"]["ok?"] is True

    async def test_health_reports_lane_at_capacity(self, client):
        """Health reports at_capacity but remains ok? true — informational only."""
        app.state.backend.get.return_value = make_backend_response()
        fake_redis = app.state.redis
        future = time.time() + 300
        await fake_redis.zadd("lane:heavy:active", {f"req-{i}": future for i in range(50)})
        resp = await client.get("/health")
        data = resp.json()
        assert resp.status_code == 200
        assert data["ok?"] is True
        assert data["dependencies"]["lane-heavy"]["ok?"] is True
        assert data["dependencies"]["lane-heavy"]["at_capacity"] is True
        await fake_redis.delete("lane:heavy:active")

    async def test_health_shallow_always_200(self, client):
        resp = await client.get("/health/shallow")
        assert resp.status_code == 200
        assert resp.json()["ok?"] is True

    async def test_health_not_cached(self, client):
        """/health is not cached — every call re-checks the backend."""
        app.state.backend.get.return_value = make_backend_response()
        await client.get("/health")
        await client.get("/health")
        health_calls = [
            c
            for c in app.state.backend.get.call_args_list
            if "/search/health" in str(c)
        ]
        assert len(health_calls) == 2


# Response cache


class TestResponseCache:
    async def test_second_identical_request_hits_cache(self, client):
        """Polling the same query should hit cache on repeat."""
        await client.get("/search/granules.json?provider=POCLOUD")
        await client.get("/search/granules.json?provider=POCLOUD")
        assert app.state.backend.stream.call_count == 1

    async def test_different_params_miss_cache(self, client):
        await client.get("/search/granules.json?provider=POCLOUD")
        await client.get("/search/granules.json?provider=LPDAAC")
        assert app.state.backend.stream.call_count == 2

    async def test_different_auth_tokens_miss_cache(self, client):
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"Echo-Token": "user-a"},
        )
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"Echo-Token": "user-b"},
        )
        assert app.state.backend.stream.call_count == 2

    async def test_error_responses_not_cached(self, client):
        app.state.backend.stream.return_value = make_backend_response(
            status_code=500, body='{"errors": ["oops"]}'
        )
        await client.get("/search/granules.json?provider=POCLOUD")
        app.state.backend.stream.return_value = make_backend_response()
        resp = await client.get("/search/granules.json?provider=POCLOUD")
        assert resp.status_code == 200
        assert app.state.backend.stream.call_count == 2

    async def test_no_cache_when_ttl_is_zero(self, client):
        """Lanes with cache_ttl=0 should not cache."""
        app.state.lanes_config = make_lanes_config(express_cache_ttl=0)

        await client.get("/search/granules.json?concept_id=C123")
        await client.get("/search/granules.json?concept_id=C123")
        assert app.state.backend.stream.call_count == 2


# Classification integration


class TestClassificationIntegration:
    async def test_express_request(self, client):
        resp = await client.get("/search/collections.json?concept_id=C123")
        assert resp.status_code == 200

    async def test_heavy_request(self, client):
        resp = await client.get("/search/granules.json?include_facets=v2")
        assert resp.status_code == 200


# Load shedding


class TestLoadShedding:
    async def test_429_on_load_shedding(self, client):
        fake_redis = app.state.redis
        config = make_lanes_config(
            express_permits=1,
            standard_permits=1,
            heavy_permits=1,
        )
        app.state.lanes = RequestLanes(config, fake_redis)

        # Fill the heavy lane via Redis
        await fake_redis.zadd("lane:heavy:active", {"blocking-req": time.time() + 300})
        resp = await client.get("/search/granules.json?include_facets=v2")
        assert resp.status_code == 429
        assert resp.headers["Retry-After"] == "10"
        assert resp.json()["errors"] == [
            "We're experiencing a high request volume. "
            "Please try again in 10 seconds.\n\n"
            "Please refer to the following for guidance: "
            "https://cmr.earthdata.nasa.gov/search/site/docs/search/api.html#request-moderation."
        ]

        await fake_redis.delete("lane:heavy:active")

    async def test_429_message_matches_retry_after_header(self, client):
        fake_redis = app.state.redis
        config = LanesConfig(
            lanes=[
                LaneConfig(name="express", permits=1, default=True),
                LaneConfig(name="heavy", permits=1, retry_after=7),
            ]
        )
        app.state.lanes = RequestLanes(config, fake_redis)

        await fake_redis.zadd("lane:heavy:active", {"blocking-req": time.time() + 300})
        resp = await client.get("/search/granules.json?include_facets=v2")
        assert resp.status_code == 429
        assert resp.headers["Retry-After"] == "7"
        assert "Please try again in 7 seconds." in resp.json()["errors"][0]

        await fake_redis.delete("lane:heavy:active")


class TestLoadShedMessage:
    def test_plural_seconds(self):
        assert "Please try again in 10 seconds." in load_shed_message(10)

    def test_singular_second(self):
        assert "Please try again in 1 second." in load_shed_message(1)

    def test_includes_guidance_link(self):
        assert load_shed_message(5).endswith(
            "Please refer to the following for guidance: "
            "https://cmr.earthdata.nasa.gov/search/site/docs/search/api.html#request-moderation."
        )


# Backend errors


class TestBackendErrors:
    async def test_backend_timeout_returns_504(self, client):
        app.state.backend.stream.side_effect = httpx.TimeoutException("timed out")
        resp = await client.get("/search/granules.json?provider=POCLOUD")
        assert resp.status_code == 504
        assert "timed out" in resp.json()["errors"][0].lower()
        assert "cmr-request-id" in resp.headers

    async def test_backend_connect_error_returns_502(self, client):
        app.state.backend.stream.side_effect = httpx.ConnectError("refused")
        resp = await client.get("/search/granules.json?provider=POCLOUD")
        assert resp.status_code == 502
        assert "unavailable" in resp.json()["errors"][0].lower()

    async def test_malformed_content_length_does_not_crash(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        resp = await client.post(
            "/search/granules.json",
            content="provider=POCLOUD",
            headers={
                "content-type": "application/x-www-form-urlencoded",
                "content-length": "not-a-number",
            },
        )
        assert resp.status_code == 200


# Forwarding


class TestForwarding:
    async def test_preserves_backend_status_code(self, client):
        app.state.backend.stream.return_value = make_backend_response(status_code=404)
        resp = await client.get("/search/granules.json?concept_id=MISSING")
        assert resp.status_code == 404

    async def test_post_request_forwarded(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        resp = await client.post(
            "/search/granules.json",
            content="provider=POCLOUD",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        assert resp.status_code == 200
        app.state.backend.stream.assert_called_once()

    async def test_request_id_injected_to_backend(self, client):
        await client.get(
            "/search/granules.json?provider=X",
            headers={"cmr-request-id": "trace-123"},
        )
        call_args = app.state.backend.stream.call_args
        forwarded_headers = call_args.kwargs.get(
            "headers", call_args[1].get("headers", {})
        )
        assert forwarded_headers["cmr-request-id"] == "trace-123"

    async def test_generated_request_id_in_response(self, client):
        resp = await client.get("/search/granules.json?provider=X")
        assert resp.headers.get("cmr-request-id")

    async def test_query_string_not_double_encoded(self, client):
        await client.get("/search/granules.json?polygon=1,2,3,4&provider=POCLOUD")
        call_args = app.state.backend.stream.call_args
        forwarded_url = (
            str(call_args.args[1])
            if len(call_args.args) > 1
            else str(call_args.kwargs.get("url", ""))
        )
        assert "polygon=1,2,3,4" in forwarded_url
        assert "provider=POCLOUD" in forwarded_url
        assert "%3D" not in forwarded_url
        assert "%26" not in forwarded_url

    async def test_hop_headers_filtered(self, client):
        app.state.backend.stream.return_value = make_backend_response(
            headers={
                "content-type": "application/json",
                "transfer-encoding": "chunked",
                "connection": "keep-alive",
                "cmr-hits": "10",
            }
        )
        resp = await client.get("/search/granules.json?provider=X")
        assert "transfer-encoding" not in resp.headers
        assert "connection" not in resp.headers

    async def test_content_length_not_forwarded_from_backend(self, client):
        # Backend claims 746 bytes (e.g. compressed size) but actual body is smaller.
        # Proxy strips the backend content-length; framework sets the correct value.
        app.state.backend.stream.return_value = make_backend_response(
            headers={"content-type": "application/json", "content-length": "746", "cmr-hits": "5"}
        )
        resp = await client.get("/search/granules.json?provider=X")
        assert resp.headers.get("content-length") != "746"

    async def test_proxy_marker_header_injected(self, client):
        await client.get("/search/granules.json?provider=X")
        call_args = app.state.backend.stream.call_args
        forwarded_headers = call_args.kwargs.get(
            "headers", call_args[1].get("headers", {})
        )
        assert forwarded_headers.get("x-cmr-proxy-request") == "1"


# Compression


class GzipBackend(httpx.AsyncBaseTransport):
    """Gzips its response when asked to, as CMR search does."""

    def __init__(self, status_code=200):
        self.status_code = status_code
        self.compressed = gzip.compress(BACKEND_JSON.encode())
        self.requests = []

    async def handle_async_request(self, request):
        self.requests.append(request)
        headers = dict(BACKEND_HEADERS)
        body = BACKEND_JSON.encode()
        if "gzip" in request.headers.get("accept-encoding", ""):
            headers["content-encoding"] = "gzip"
            body = self.compressed
        headers["content-length"] = str(len(body))
        return httpx.Response(
            self.status_code, headers=headers, stream=httpx.ByteStream(body)
        )


async def get_raw(client, url, accept_encoding):
    """GET without httpx decompressing the body. Returns (response, raw bytes)."""
    request = client.build_request("GET", url)
    del request.headers["accept-encoding"]
    if accept_encoding is not None:
        request.headers["accept-encoding"] = accept_encoding
    response = await client.send(request, stream=True)
    raw = b"".join([chunk async for chunk in response.aiter_raw()])
    return response, raw


class TestCompression:
    URL = "/search/granules.json?provider=X"

    @pytest.fixture
    async def backend(self, client):
        transport = GzipBackend()
        async with httpx.AsyncClient(
            transport=transport, base_url="http://backend"
        ) as backend_client:
            app.state.backend = backend_client
            yield transport

    @pytest.fixture
    def decodes(self, monkeypatch):
        """Records each time the proxy decodes a backend body."""
        calls = []
        decode = BackendResponse.decoded.func

        def counted(self):
            calls.append(self)
            return decode(self)

        prop = cached_property(counted)
        prop.__set_name__(BackendResponse, "decoded")
        monkeypatch.setattr(BackendResponse, "decoded", prop)
        return calls

    @pytest.mark.parametrize("bypass", [False, True])
    @pytest.mark.parametrize("accept_encoding", ["gzip", "gzip, deflate, br"])
    async def test_gzip_passed_through(self, client, backend, accept_encoding, bypass):
        app.state.toggles["bypass_enabled"] = bypass
        resp, raw = await get_raw(client, self.URL, accept_encoding)
        assert resp.headers["content-encoding"] == "gzip"
        assert resp.headers["content-length"] == str(len(backend.compressed))
        assert raw == backend.compressed

    @pytest.mark.parametrize("bypass", [False, True])
    async def test_decompressed_when_client_sends_no_accept_encoding(
        self, client, backend, bypass
    ):
        """httpx asks the backend for gzip by default, but this client did not."""
        app.state.toggles["bypass_enabled"] = bypass
        resp, raw = await get_raw(client, self.URL, None)
        assert "gzip" in backend.requests[0].headers["accept-encoding"]
        assert "content-encoding" not in resp.headers
        assert resp.headers["content-length"] == str(len(BACKEND_JSON))
        assert raw == BACKEND_JSON.encode()

    async def test_decompressed_when_client_refuses_gzip(self, client, backend):
        resp, raw = await get_raw(client, self.URL, "gzip;q=0, identity")
        assert "content-encoding" not in resp.headers
        assert raw == BACKEND_JSON.encode()

    async def test_uncompressed_backend_response_unchanged(self, client, backend):
        resp, raw = await get_raw(client, self.URL, "identity")
        assert "content-encoding" not in resp.headers
        assert raw == BACKEND_JSON.encode()

    @pytest.mark.parametrize("repeat_accept_encoding", ["gzip", None])
    async def test_cache_holds_decompressed_body(
        self, client, backend, repeat_accept_encoding
    ):
        """A response cached for a gzip client can be served to any client."""
        await get_raw(client, self.URL, "gzip")
        resp, raw = await get_raw(client, self.URL, repeat_accept_encoding)
        assert len(backend.requests) == 1
        assert "content-encoding" not in resp.headers
        assert raw == BACKEND_JSON.encode()

    async def test_not_decoded_when_passed_through_uncached(
        self, client, backend, decodes
    ):
        app.state.toggles["cache_enabled"] = False
        await get_raw(client, self.URL, "gzip")
        assert len(decodes) == 0

    async def test_error_passed_through_without_decoding(
        self, client, backend, decodes
    ):
        backend.status_code = 500
        resp, raw = await get_raw(client, self.URL, "gzip")
        assert resp.status_code == 500
        assert raw == backend.compressed
        assert len(decodes) == 0

    async def test_too_large_to_cache_is_not_decoded(self, client, backend, decodes):
        app.state.cache.max_response_bytes = len(BACKEND_JSON) - 1
        await get_raw(client, self.URL, "gzip")
        await get_raw(client, self.URL, "gzip")
        assert len(backend.requests) == 2
        assert len(decodes) == 0

    async def test_at_cache_size_limit_is_cached(self, client, backend):
        app.state.cache.max_response_bytes = len(BACKEND_JSON)
        await get_raw(client, self.URL, "gzip")
        await get_raw(client, self.URL, "gzip")
        assert len(backend.requests) == 1

    async def test_decoded_once_when_cached_for_client_without_gzip(
        self, client, backend, decodes
    ):
        await get_raw(client, self.URL, None)
        assert len(decodes) == 1


class TestAcceptsGzip:
    @pytest.mark.parametrize(
        "accept_encoding, expected",
        [
            (None, False),
            ("", False),
            ("identity", False),
            ("br", False),
            ("gzip", True),
            ("GZIP", True),
            ("br, gzip;q=0.5", True),
            ("gzip; q=0", False),
            ("gzip;q=0.0, *", False),
            ("*", True),
            ("*;q=0", False),
            ("gzip;q=bad", False),
        ],
    )
    def test_accepts_gzip(self, accept_encoding, expected):
        headers = []
        if accept_encoding is not None:
            headers.append((b"accept-encoding", accept_encoding.encode()))
        assert accepts_gzip(Request({"type": "http", "headers": headers})) is expected


# Hop header filtering


class TestFilterHopHeaders:
    def test_removes_hop_headers(self):
        headers = httpx.Headers(
            {
                "content-type": "application/json",
                "transfer-encoding": "chunked",
                "connection": "keep-alive",
            }
        )
        filtered = filter_hop_headers(headers)
        assert "content-type" in filtered
        assert "transfer-encoding" not in filtered
        assert "connection" not in filtered

    def test_preserves_cmr_headers(self):
        headers = httpx.Headers(
            {
                "cmr-hits": "100",
                "cmr-took": "45",
                "content-type": "application/json",
            }
        )
        filtered = filter_hop_headers(headers)
        assert filtered["cmr-hits"] == "100"
        assert filtered["cmr-took"] == "45"


# Request ID


class TestRequestId:
    async def test_request_id_propagated(self, client):
        resp = await client.get(
            "/search/granules.json?provider=X",
            headers={"cmr-request-id": "my-req-123"},
        )
        assert resp.headers.get("cmr-request-id") == "my-req-123"


# POST body classification


class TestPostBodyClassification:
    async def test_post_json_body_not_parsed(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        resp = await client.post(
            "/search/granules.json",
            content='{"provider": "POCLOUD"}',
            headers={"content-type": "application/json"},
        )
        assert resp.status_code == 200

    async def test_oversized_content_length_returns_413(self, client):
        app.state.settings.max_request_body_bytes = 100
        resp = await client.post(
            "/search/granules.json",
            content="x" * 50,
            headers={
                "content-type": "application/x-www-form-urlencoded",
                "content-length": "999999",
            },
        )
        assert resp.status_code == 413
        assert "too large" in resp.json()["errors"][0]

    async def test_oversized_body_returns_413(self, client):
        app.state.settings.max_request_body_bytes = 100
        resp = await client.post(
            "/search/granules.json",
            content="x" * 200,
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        assert resp.status_code == 413

    async def test_non_utf8_post_body_returns_200(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        resp = await client.post(
            "/search/granules.json",
            content=b"\xff\xfe\x00\x01",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        assert resp.status_code == 200

    async def test_non_utf8_post_body_still_forwarded(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        await client.post(
            "/search/granules.json",
            content=b"\xff\xfe\x00\x01",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        app.state.backend.stream.assert_called_once()


# Feature toggles


class TestBypassToggle:
    async def test_bypass_forwards_directly(self, client):
        app.state.toggles["bypass_enabled"] = True
        try:
            resp = await client.get("/search/granules.json?provider=POCLOUD")
            assert resp.status_code == 200
            app.state.backend.stream.assert_called_once()
        finally:
            app.state.toggles["bypass_enabled"] = False

    async def test_bypass_timeout_returns_504(self, client):
        app.state.toggles["bypass_enabled"] = True
        app.state.backend.stream.side_effect = httpx.TimeoutException("timed out")
        try:
            resp = await client.get("/search/granules.json?provider=POCLOUD")
            assert resp.status_code == 504
        finally:
            app.state.backend.stream.side_effect = None
            app.state.toggles["bypass_enabled"] = False

    async def test_bypass_connect_error_returns_502(self, client):
        app.state.toggles["bypass_enabled"] = True
        app.state.backend.stream.side_effect = httpx.ConnectError("refused")
        try:
            resp = await client.get("/search/granules.json?provider=POCLOUD")
            assert resp.status_code == 502
        finally:
            app.state.backend.stream.side_effect = None
            app.state.toggles["bypass_enabled"] = False


class TestCacheToggle:
    async def test_cache_disabled_skips_caching(self, client):
        app.state.toggles["cache_enabled"] = False
        try:
            await client.get("/search/granules.json?provider=POCLOUD")
            await client.get("/search/granules.json?provider=POCLOUD")
            assert app.state.backend.stream.call_count == 2
        finally:
            app.state.toggles["cache_enabled"] = True


class TestLoadSheddingToggle:
    async def test_load_shedding_disabled_allows_over_capacity(self, client):
        app.state.toggles["load_shedding_enabled"] = False
        fake_redis = app.state.redis
        config = make_lanes_config(heavy_permits=1)
        app.state.lanes = RequestLanes(config, fake_redis)
        await fake_redis.zadd("lane:heavy:active", {"blocking-req": time.time() + 300})
        try:
            resp = await client.get("/search/granules.json?include_facets=v2")
            assert resp.status_code == 200
        finally:
            await fake_redis.delete("lane:heavy:active")
            app.state.toggles["load_shedding_enabled"] = True
            app.state.lanes = RequestLanes(make_lanes_config(), fake_redis)


class TestClassificationToggle:
    async def test_classification_disabled_uses_default_lane(self, client):
        """With classification off, a normally-heavy request routes to express."""
        app.state.toggles["classification_enabled"] = False
        fake_redis = app.state.redis
        await fake_redis.set("lane:heavy:active", 50)
        try:
            resp = await client.get("/search/granules.json?include_facets=v2")
            assert resp.status_code == 200
        finally:
            await fake_redis.delete("lane:heavy:active")
            app.state.toggles["classification_enabled"] = True


# Cache key segmentation


class TestCacheKeySegmentation:
    async def test_search_after_header_creates_separate_cache_entry(self, client):
        await client.get("/search/granules.json?provider=POCLOUD")
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"cmr-search-after": "cursor-xyz"},
        )
        assert app.state.backend.stream.call_count == 2

    async def test_same_search_after_hits_cache(self, client):
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"cmr-search-after": "cursor-xyz"},
        )
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"cmr-search-after": "cursor-xyz"},
        )
        assert app.state.backend.stream.call_count == 1

    async def test_different_accept_creates_separate_cache_entry(self, client):
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"accept": "application/json"},
        )
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"accept": "application/xml"},
        )
        assert app.state.backend.stream.call_count == 2

    async def test_post_different_bodies_create_separate_cache_entries(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        await client.post(
            "/search/granules.json",
            content="provider=POCLOUD",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        await client.post(
            "/search/granules.json",
            content="provider=LPDAAC",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        assert app.state.backend.stream.call_count == 2

    async def test_post_same_body_hits_cache(self, client):
        app.state.backend.stream.return_value = make_backend_response()
        await client.post(
            "/search/granules.json",
            content="provider=POCLOUD",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        await client.post(
            "/search/granules.json",
            content="provider=POCLOUD",
            headers={"content-type": "application/x-www-form-urlencoded"},
        )
        assert app.state.backend.stream.call_count == 1

    async def test_same_accept_hits_cache(self, client):
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"accept": "application/json"},
        )
        await client.get(
            "/search/granules.json?provider=POCLOUD",
            headers={"accept": "application/json"},
        )
        assert app.state.backend.stream.call_count == 1

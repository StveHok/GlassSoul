"""Unit tests for scripts/alidns_ddns.py (IPv6 selector, Aliyun RPC signing, DDNS sync)."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import sys
import urllib.parse
from pathlib import Path
from typing import Any

import httpx
import pytest

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import alidns_ddns as ddns  # noqa: E402


# ---------------------------------------------------------------------------
# 1. IPv6 Selection Priority & Filtering
# ---------------------------------------------------------------------------


def test_ipv6_priority_dhcp_beats_stable_slaac_beats_random() -> None:
    entries = [
        # Ignored: link-local with zone id, ULA, loopback, deprecated, tentative
        {
            "IPAddress": "fe80::5522:485:1dc:cf8a%8",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "WellKnown",
            "SuffixOrigin": "Link",
            "AddressState": "Preferred",
        },
        {
            "IPAddress": "fd12:3456:789a::1",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "Manual",
            "SuffixOrigin": "Manual",
            "AddressState": "Preferred",
        },
        {
            "IPAddress": "::1",
            "InterfaceAlias": "Loopback",
            "PrefixOrigin": "WellKnown",
            "SuffixOrigin": "WellKnown",
            "AddressState": "Preferred",
        },
        {
            "IPAddress": "2403:d400:1221:3fb::99",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "Dhcp",
            "SuffixOrigin": "Dhcp",
            "AddressState": "Deprecated",
        },
        {
            "IPAddress": "2403:d400:1221:3fb::88",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "Dhcp",
            "SuffixOrigin": "Dhcp",
            "AddressState": "Tentative",
        },
        # Tier 3: Temporary privacy address
        {
            "IPAddress": "2403:d400:1221:3fb:fdad:f549:6eef:24ab",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "RouterAdvertisement",
            "SuffixOrigin": "Random",
            "AddressState": "Preferred",
        },
        # Tier 2: Stable SLAAC
        {
            "IPAddress": "2403:d400:1221:3fb:6be4:bf22:d199:fed9",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "RouterAdvertisement",
            "SuffixOrigin": "Link",
            "AddressState": "Preferred",
        },
        # Tier 0: Stable DHCPv6
        {
            "IPAddress": "2403:d400:1221:3fb::175",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "Dhcp",
            "SuffixOrigin": "Dhcp",
            "AddressState": "Preferred",
        },
    ]

    ranked = ddns.rank_ipv6_candidates(entries)
    assert [c.address for c in ranked] == [
        "2403:d400:1221:3fb::175",
        "2403:d400:1221:3fb:6be4:bf22:d199:fed9",
        "2403:d400:1221:3fb:fdad:f549:6eef:24ab",
    ]
    assert ranked[0].tier_label == "dhcpv6"
    assert ranked[1].tier_label == "stable-slaac"
    assert ranked[2].tier_label == "temporary-random"

    best = ddns.select_best_ipv6(entries)
    assert best is not None
    assert best.address == "2403:d400:1221:3fb::175"


def test_ipv6_priority_stable_slaac_beats_random_when_no_dhcp() -> None:
    entries = [
        {
            "IPAddress": "2403:d400:1221:3fb:fdad:f549:6eef:24ab",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "RouterAdvertisement",
            "SuffixOrigin": "Random",
            "AddressState": "Preferred",
        },
        {
            "IPAddress": "2403:d400:1221:3fb:6be4:bf22:d199:fed9",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "RouterAdvertisement",
            "SuffixOrigin": "Link",
            "AddressState": "Preferred",
        },
    ]
    best = ddns.select_best_ipv6(entries)
    assert best is not None
    assert best.address == "2403:d400:1221:3fb:6be4:bf22:d199:fed9"
    assert best.tier_label == "stable-slaac"


def test_ipv6_supports_powershell_integer_enum_codes() -> None:
    # PowerShell 5.1 ConvertTo-Json serializes enums as ints unless converted to string.
    entries = [
        {
            "IPAddress": "2403:d400:1221:3fb:aaaa::1",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": 4,  # RouterAdvertisement
            "SuffixOrigin": 5,  # Random
            "AddressState": 4,  # Preferred
        },
        {
            "IPAddress": "2403:d400:1221:3fb:bbbb::2",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": 3,  # Dhcp
            "SuffixOrigin": 3,  # Dhcp
            "AddressState": 3,  # Deprecated -> MUST ignore
        },
        {
            "IPAddress": "2403:d400:1221:3fb::175",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": 3,  # Dhcp
            "SuffixOrigin": 3,  # Dhcp
            "AddressState": 4,  # Preferred -> MUST win
        },
    ]
    best = ddns.select_best_ipv6(entries)
    assert best is not None
    assert best.address == "2403:d400:1221:3fb::175"
    assert best.prefix_origin == "Dhcp"
    assert best.address_state == "Preferred"


def test_ipv6_ignores_non_global_and_special_ranges() -> None:
    entries = [
        {"IPAddress": "fe80::1%12", "AddressState": "Preferred"},
        {"IPAddress": "fc00::1", "AddressState": "Preferred"},
        {"IPAddress": "fd00:1234::1", "AddressState": "Preferred"},
        {"IPAddress": "::1", "AddressState": "Preferred"},
        {"IPAddress": "::", "AddressState": "Preferred"},
        {"IPAddress": "ff02::1", "AddressState": "Preferred"},
        {"IPAddress": "2001:db8::1", "AddressState": "Preferred"},  # Documentation
        {"IPAddress": "2001:0::1", "AddressState": "Preferred"},    # Teredo
        {"IPAddress": "2002:c000:0204::1", "AddressState": "Preferred"},  # 6to4
        {"IPAddress": "not-an-ip", "AddressState": "Preferred"},
    ]
    assert ddns.select_best_ipv6(entries) is None


def test_ipv6_deprioritizes_virtual_adapter_in_same_tier() -> None:
    entries = [
        {
            "IPAddress": "2403:d400:1221:3fb::10",
            "InterfaceAlias": "vEthernet (WSL)",
            "PrefixOrigin": "Dhcp",
            "SuffixOrigin": "Dhcp",
            "AddressState": "Preferred",
        },
        {
            "IPAddress": "2403:d400:1221:3fb::200",
            "InterfaceAlias": "WLAN",
            "PrefixOrigin": "Dhcp",
            "SuffixOrigin": "Dhcp",
            "AddressState": "Preferred",
        },
    ]
    best = ddns.select_best_ipv6(entries)
    assert best is not None
    assert best.address == "2403:d400:1221:3fb::200"


# ---------------------------------------------------------------------------
# 2. Domain Splitting & Aliyun RPC Percent-Encoding + HMAC-SHA1 Signing
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("fqdn", "base_domain", "expected"),
    [
        ("glasses.example.com", "", ("glasses", "example.com")),
        ("a.b.example.com", "", ("a.b", "example.com")),
        ("example.com", "", ("@", "example.com")),
        ("glasses.example.com.cn", "", ("glasses", "example.com.cn")),
        ("sub.glasses.example.com", "example.com", ("sub.glasses", "example.com")),
    ],
)
def test_split_domain(fqdn: str, base_domain: str, expected: tuple[str, str]) -> None:
    assert ddns.split_domain(fqdn, base_domain=base_domain) == expected


def test_aliyun_percent_encode_rfc3986_rules() -> None:
    # Unreserved chars stay unencoded; space -> %20, * -> %2A, ~ stays ~, : -> %3A
    assert ddns.percent_encode("ABCabc123-_.~") == "ABCabc123-_.~"
    assert ddns.percent_encode("hello world*test/a:b+c") == "hello%20world%2Atest%2Fa%3Ab%2Bc"
    assert ddns.percent_encode("2403:d400:1221:3fb::175") == "2403%3Ad400%3A1221%3A3fb%3A%3A175"


def test_aliyun_rpc_hmac_sha1_signature_determinism() -> None:
    params = {
        "Action": "DescribeSubDomainRecords",
        "Format": "JSON",
        "Version": "2015-01-09",
        "AccessKeyId": "testid",
        "SignatureMethod": "HMAC-SHA1",
        "Timestamp": "2026-12-09T08:00:00Z",
        "SignatureVersion": "1.0",
        "SignatureNonce": "fixed-nonce-12345",
        "SubDomain": "glasses.example.com",
        "Type": "AAAA",
    }
    secret = "testsecret"
    sig1, query1 = ddns.sign_aliyun_rpc(params, secret, "GET")
    sig2, query2 = ddns.sign_aliyun_rpc(dict(reversed(list(params.items()))), secret, "GET")

    # Deterministic regardless of dict insertion order
    assert sig1 == sig2
    assert query1 == query2

    # Independent verification against Aliyun RPC HMAC-SHA1 formula
    expected_canonical = (
        "AccessKeyId=testid"
        "&Action=DescribeSubDomainRecords"
        "&Format=JSON"
        "&SignatureMethod=HMAC-SHA1"
        "&SignatureNonce=fixed-nonce-12345"
        "&SignatureVersion=1.0"
        "&SubDomain=glasses.example.com"
        "&Timestamp=2026-12-09T08%3A00%3A00Z"
        "&Type=AAAA"
        "&Version=2015-01-09"
    )
    assert query1 == expected_canonical
    string_to_sign = f"GET&%2F&{urllib.parse.quote(expected_canonical, safe='-_.~')}"
    expected_sig = base64.b64encode(
        hmac.new((secret + "&").encode("utf-8"), string_to_sign.encode("utf-8"), hashlib.sha1).digest()
    ).decode("ascii")
    assert sig1 == expected_sig


# ---------------------------------------------------------------------------
# 3. Describe -> Add / Update / No-op Flows (MockTransport)
# ---------------------------------------------------------------------------


def _make_mock_client(handler) -> ddns.AlidnsClient:
    transport = httpx.MockTransport(handler)
    http_client = httpx.Client(transport=transport)
    return ddns.AlidnsClient(
        "LTAI5tTestKeyId",
        "TestSecretKeyValue",
        http_client=http_client,
        timestamp_fn=lambda: "2026-12-09T08:30:00Z",
        nonce_fn=lambda: "nonce-001",
    )


def test_sync_aaaa_adds_record_when_missing() -> None:
    calls: list[dict[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        qs = dict(urllib.parse.parse_qsl(request.url.query.decode("utf-8")))
        calls.append(qs)
        assert "Signature" in qs and qs["Signature"]
        if qs["Action"] == "DescribeSubDomainRecords":
            assert qs["SubDomain"] == "glasses.example.com"
            assert qs["Type"] == "AAAA"
            return httpx.Response(200, json={"DomainRecords": {"Record": []}})
        if qs["Action"] == "AddDomainRecord":
            assert qs["DomainName"] == "example.com"
            assert qs["RR"] == "glasses"
            assert qs["Type"] == "AAAA"
            assert qs["Value"] == "2403:d400:1221:3fb::175"
            assert qs["TTL"] == "600"
            return httpx.Response(200, json={"RecordId": "rec-new-001"})
        raise AssertionError(f"Unexpected action: {qs['Action']}")

    client = _make_mock_client(handler)
    res = ddns.sync_aaaa_record(client, "glasses.example.com", "2403:d400:1221:3fb::175")

    assert [c["Action"] for c in calls] == ["DescribeSubDomainRecords", "AddDomainRecord"]
    assert res.action == "added"
    assert res.ipv6 == "2403:d400:1221:3fb::175"
    assert res.record_id == "rec-new-001"


def test_sync_aaaa_updates_record_when_ipv6_changed() -> None:
    calls: list[dict[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        qs = dict(urllib.parse.parse_qsl(request.url.query.decode("utf-8")))
        calls.append(qs)
        if qs["Action"] == "DescribeSubDomainRecords":
            return httpx.Response(
                200,
                json={
                    "DomainRecords": {
                        "Record": [
                            {
                                "RecordId": "rec-existing-42",
                                "RR": "glasses",
                                "Type": "AAAA",
                                "Value": "2403:d400:1221:3fb::100",
                            }
                        ]
                    }
                },
            )
        if qs["Action"] == "UpdateDomainRecord":
            assert qs["RecordId"] == "rec-existing-42"
            assert qs["RR"] == "glasses"
            assert qs["Type"] == "AAAA"
            assert qs["Value"] == "2403:d400:1221:3fb::175"
            return httpx.Response(200, json={"RecordId": "rec-existing-42"})
        raise AssertionError(f"Unexpected action: {qs['Action']}")

    client = _make_mock_client(handler)
    res = ddns.sync_aaaa_record(client, "glasses.example.com", "2403:d400:1221:3fb::175")

    assert [c["Action"] for c in calls] == ["DescribeSubDomainRecords", "UpdateDomainRecord"]
    assert res.action == "updated"
    assert res.previous_ipv6 == "2403:d400:1221:3fb::100"
    assert res.ipv6 == "2403:d400:1221:3fb::175"
    assert res.record_id == "rec-existing-42"


def test_sync_aaaa_noop_when_ipv6_unchanged_even_noncanonical_format() -> None:
    calls: list[dict[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        qs = dict(urllib.parse.parse_qsl(request.url.query.decode("utf-8")))
        calls.append(qs)
        if qs["Action"] == "DescribeSubDomainRecords":
            return httpx.Response(
                200,
                json={
                    "DomainRecords": {
                        "Record": [
                            {
                                "RecordId": "rec-same-7",
                                "RR": "glasses",
                                "Type": "AAAA",
                                # Non-compressed form of the exact same IPv6
                                "Value": "2403:d400:1221:03fb:0000:0000:0000:0175",
                            }
                        ]
                    }
                },
            )
        raise AssertionError(f"Should not mutate DNS on no-op, got: {qs['Action']}")

    client = _make_mock_client(handler)
    res = ddns.sync_aaaa_record(client, "glasses.example.com", "2403:d400:1221:3fb::175")

    assert [c["Action"] for c in calls] == ["DescribeSubDomainRecords"]
    assert res.action == "noop"
    assert res.ipv6 == "2403:d400:1221:3fb::175"


def test_sync_aaaa_rejects_non_global_ipv6() -> None:
    client = _make_mock_client(lambda _req: httpx.Response(200, json={}))
    with pytest.raises(ValueError, match="non-global"):
        ddns.sync_aaaa_record(client, "glasses.example.com", "fe80::1")


# ---------------------------------------------------------------------------
# 4. Clean Error Reporting & CLI Modes
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("code", "expected_substr"),
    [
        ("InvalidDomainName.NoExist", "clientHold"),
        ("DomainNotExist", "实名认证"),
        ("Forbidden.RAM", "RAM"),
        ("InvalidAccessKeyId.NotFound", "AccessKey"),
    ],
)
def test_alidns_error_chinese_hints(code: str, expected_substr: str) -> None:
    def handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            403,
            json={"Code": code, "Message": "Simulated error", "RequestId": "req-1"},
        )

    client = _make_mock_client(handler)
    with pytest.raises(ddns.AlidnsError) as exc_info:
        client.describe_subdomain_records("glasses.example.com")

    assert exc_info.value.code == code
    hint = exc_info.value.chinese_hint("glasses.example.com")
    assert expected_substr in hint


def test_run_once_missing_credentials_graceful(monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]) -> None:
    monkeypatch.setattr(
        ddns,
        "detect_local_ipv6",
        lambda: ddns.IPv6Candidate(address="2403:d400:1221:3fb::175", tier_label="dhcpv6"),
    )
    cfg = ddns.DdnsConfig(
        public_domain="glasses.example.com",
        aliyun_access_key_id="",
        aliyun_access_key_secret="",
    )
    rc = ddns.run_once(cfg)
    out = capsys.readouterr().out
    assert rc == 2
    assert "ALIYUN_ACCESS_KEY_ID" in out
    assert "ALIYUN_RAM_SETUP.md" in out


def test_check_only_prints_clienthold_hint_and_json(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(
        ddns,
        "detect_local_ipv6_candidates",
        lambda: [
            ddns.IPv6Candidate(
                address="2403:d400:1221:3fb::175",
                interface_alias="WLAN",
                prefix_origin="Dhcp",
                suffix_origin="Dhcp",
                tier_label="dhcpv6",
            )
        ],
    )
    monkeypatch.setattr(
        ddns,
        "check_public_dns_aaaa",
        lambda domain: {
            "domain": domain,
            "resolved": False,
            "aaaa_records": [],
            "error": "getaddrinfo failed",
        },
    )
    cfg = ddns.DdnsConfig(public_domain="glasses.example.com")

    rc_text = ddns.run_check_only(cfg, as_json=False)
    out_text = capsys.readouterr().out
    assert rc_text == 0
    assert "2403:d400:1221:3fb::175" in out_text
    assert "clientHold" in out_text

    rc_json = ddns.run_check_only(cfg, as_json=True)
    out_json = capsys.readouterr().out
    assert rc_json == 0
    data = json.loads(out_json)
    assert data["local_ipv6"] == "2403:d400:1221:3fb::175"
    assert data["dns_resolved"] is False
    assert data["ready_for_public_https"] is False

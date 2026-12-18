"""Phone / LAN access helpers: secret key, self-signed HTTPS certificate, QR code.

Phones only allow microphone access on HTTPS pages, so LEO serves a second, HTTPS
listener (port + 1) for the LAN. The desktop window keeps using plain http://127.0.0.1.
Every non-local request must carry LEO's secret key (QR code / link in Settings).
"""

from __future__ import annotations

import datetime as dt
import ipaddress
import json
import secrets
import socket
import ssl
from pathlib import Path

from .config import DATA_DIR, LeoConfig, save_config

CERT_PATH = DATA_DIR / "lan_cert.pem"
KEY_PATH = DATA_DIR / "lan_key.pem"
CERT_META = DATA_DIR / "lan_cert.json"


def ensure_token(cfg: LeoConfig) -> str:
    """Return the phone-access secret, creating and saving one on first use."""
    if len(cfg.remote_token) < 16:
        cfg.remote_token = secrets.token_urlsafe(24)
        save_config(cfg)
    return cfg.remote_token


def regenerate_token(cfg: LeoConfig) -> str:
    cfg.remote_token = secrets.token_urlsafe(24)
    save_config(cfg)
    return cfg.remote_token


def lan_ips() -> list[str]:
    """Private IPv4 addresses of this PC (primary route first)."""
    found: list[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))  # no packet is sent
            found.append(s.getsockname()[0])
    except OSError:
        pass
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            if ip not in found:
                found.append(ip)
    except OSError:
        pass
    good = []
    for ip in found:
        try:
            addr = ipaddress.ip_address(ip)
        except ValueError:
            continue
        if addr.is_loopback or addr.is_link_local:
            continue
        good.append(ip)
    return good


def ensure_lan_cert(ips: list[str]) -> ssl.SSLContext | None:
    """Create (or reuse) a self-signed certificate valid for this PC's LAN IPs."""
    try:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import rsa
        from cryptography.x509.oid import NameOID
    except ImportError:
        return None

    wanted = sorted(set(ips) | {"127.0.0.1"})
    reuse = False
    if CERT_PATH.exists() and KEY_PATH.exists() and CERT_META.exists():
        try:
            meta = json.loads(CERT_META.read_text(encoding="utf-8"))
            reuse = set(wanted) <= set(meta.get("ips", []))
        except Exception:
            reuse = False

    if not reuse:
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "LEO AI Agent")])
        san = [x509.DNSName("localhost")] + [x509.IPAddress(ipaddress.ip_address(i)) for i in wanted]
        now = dt.datetime.now(dt.timezone.utc)
        cert = (
            x509.CertificateBuilder()
            .subject_name(name)
            .issuer_name(name)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - dt.timedelta(days=1))
            .not_valid_after(now + dt.timedelta(days=825))
            .add_extension(x509.SubjectAlternativeName(san), critical=False)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .sign(key, hashes.SHA256())
        )
        KEY_PATH.write_bytes(
            key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.TraditionalOpenSSL,
                serialization.NoEncryption(),
            )
        )
        CERT_PATH.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        CERT_META.write_text(json.dumps({"ips": wanted}), encoding="utf-8")

    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(CERT_PATH), str(KEY_PATH))
    return ctx


def qr_svg(text: str) -> str:
    """Inline SVG QR code (needs the optional `segno` package; empty string if missing)."""
    try:
        import segno

        return segno.make(text, error="m").svg_inline(scale=5, dark="#38e2ff", light="#050a14", border=2)
    except Exception:
        return ""

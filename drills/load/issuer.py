#!/usr/bin/env python3
"""A throwaway OIDC issuer for load tests (drills/README.md).

Load tests need thousands of customer tokens, and Keycloak's login is a browser flow. This serves just enough of an
issuer for the backend's resource server (a discovery document and a JWKS) with a key made for this run, and writes
customer tokens signed by it, in the shape Keycloak issues for the escrow realm (docs/IDENTITY.md).

Only for a backend started with --identity.issuer-uri pointing here, on a test database. Never point a real
deployment at it: anyone with this key is every customer.

    python3 issuer.py --tokens 2000 --out tokens.json      # then keeps serving on :8199 until stopped
"""
import argparse
import base64
import json
import os
import subprocess
import tempfile
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8199)
    parser.add_argument("--tokens", type=int, default=1000)
    parser.add_argument("--hours", type=int, default=2, help="token lifetime")
    parser.add_argument("--out", default="tokens.json")
    args = parser.parse_args()

    issuer = f"http://localhost:{args.port}"
    workdir = tempfile.mkdtemp(prefix="drill-issuer-")
    key = os.path.join(workdir, "key.pem")
    subprocess.run(["openssl", "genrsa", "-out", key, "2048"], check=True, capture_output=True)
    modulus = subprocess.run(["openssl", "rsa", "-in", key, "-noout", "-modulus"], check=True, capture_output=True, text=True)
    n = bytes.fromhex(modulus.stdout.strip().split("=", 1)[1])
    jwks = {"keys": [{"kty": "RSA", "kid": "drill", "use": "sig", "alg": "RS256", "n": b64url(n), "e": b64url((65537).to_bytes(3, "big"))}]}

    header = b64url(json.dumps({"alg": "RS256", "typ": "JWT", "kid": "drill"}).encode())
    now = int(time.time())
    tokens = []
    for _ in range(args.tokens):
        claims = {
            "iss": issuer,
            "sub": str(uuid.uuid4()),
            "aud": "escrow-api",
            "azp": "escrow-web",
            "iat": now - 5,
            "exp": now + args.hours * 3600,
            "typ": "Bearer",
            "realm_access": {"roles": ["customer"]},
        }
        signing_input = f"{header}.{b64url(json.dumps(claims).encode())}"
        signature = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", key], input=signing_input.encode(), check=True, capture_output=True
        ).stdout
        tokens.append(f"{signing_input}.{b64url(signature)}")
    with open(args.out, "w") as f:
        json.dump(tokens, f)
    print(f"{len(tokens)} customer tokens in {args.out}, valid {args.hours}h; issuer {issuer}", flush=True)

    discovery = {"issuer": issuer, "jwks_uri": f"{issuer}/jwks", "id_token_signing_alg_values_supported": ["RS256"]}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            body = {"/.well-known/openid-configuration": discovery, "/jwks": jwks}.get(self.path)
            self.send_response(200 if body else 404)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(body or {}).encode())

        def log_message(self, *_: object) -> None:
            pass

    ThreadingHTTPServer(("127.0.0.1", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()

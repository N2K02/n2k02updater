"""Synthetic HTTPS fixture, scoped to emulator host loopback; never serves a real product APK."""
import hashlib
import http.server
import json
import pathlib
import re
import ssl
import sys

directory = pathlib.Path(sys.argv[1])
asset = (directory / "update.apk").read_bytes()
assert 0 < len(asset) < 512 * 1024 * 1024
digest = hashlib.sha256(asset).hexdigest()
etag = '"' + digest + '"'
manifest = json.dumps({"tag": "v2", "versionCode": 2, "notes": ["Synthetic test fixture"],
                       "apkUrl": "https://10.0.2.2:18443/update.apk", "apkSize": len(asset),
                       "sha256": digest}).encode()

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def respond(self, status, body, headers=None):
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Content-Encoding", "identity")
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/stable.json":
            self.respond(200, manifest, {"Content-Type": "application/json"})
            # Only these fixed, synthetic client names are logged. The actual app
            # request must be distinct from the instrumentation TLS preflight.
            agent = self.headers.get("User-Agent", "")
            if agent == "N2K02Updater-Android":
                print("FIXTURE_MANIFEST_OK client=updater", flush=True)
            elif agent == "ARNE-smoke-preflight":
                print("FIXTURE_MANIFEST_OK client=preflight", flush=True)
            return
        if self.path != "/update.apk":
            self.respond(404, b"")
            return
        match = re.fullmatch(r"bytes=(\d+)-(\d+)", self.headers.get("Range", ""))
        if not match:
            # An ordinary fallback must fail; only the real range path may pass.
            self.respond(400, b"")
            return
        start, end = map(int, match.groups())
        if not 0 <= start <= end < len(asset):
            self.respond(416, b"")
            return
        if self.headers.get("If-Match", etag) != etag or self.headers.get("If-Range", etag) != etag:
            self.respond(412, b"")
            return
        self.respond(206, asset[start:end + 1], {
            "ETag": etag, "Content-Range": f"bytes {start}-{end}/{len(asset)}",
            "Accept-Ranges": "bytes", "Content-Type": "application/vnd.android.package-archive"
        })
        print(f"FIXTURE_RANGE_OK {start} {end}", flush=True)

server = http.server.ThreadingHTTPServer(("127.0.0.1", 18443), Handler)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain(directory / "server.pem", directory / "server.key")
server.socket = context.wrap_socket(server.socket, server_side=True)
server.serve_forever()

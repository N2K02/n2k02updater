"""Synthetic HTTPS fixture, scoped to emulator host loopback; never serves a real product APK."""
import hashlib
import http.server
import json
import pathlib
import os
import re
import ssl
import sys

directory = pathlib.Path(sys.argv[1])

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
        if self.path == "/repos/example/arne-smoke.invalid/releases/latest":
            self.respond(200, manifest, {"Content-Type": "application/json"})
            # Only these fixed, synthetic client names are logged. The actual app
            # request must be distinct from the instrumentation TLS preflight.
            agent = self.headers.get("User-Agent", "")
            if agent == "N2K02Updater-Android":
                print("FIXTURE_MANIFEST_OK client=updater", flush=True)
            elif agent == "ARNE-smoke-preflight":
                print("FIXTURE_MANIFEST_OK client=preflight", flush=True)
            return
        if self.path == "/auto-update.apk":
            # Separate path: the automatic fixture uses the ordinary verified APK transfer.
            # Never weaken the original range-only ARNE test endpoint.
            self.respond(200, asset, {"ETag": etag, "Content-Type": "application/vnd.android.package-archive"})
            print("FIXTURE_AUTO_APK_OK", flush=True)
            return
        if self.path == "/visual-permission.apk":
            self.respond(200, asset, {"ETag": etag, "Content-Type": "application/vnd.android.package-archive"})
            print("FIXTURE_VISUAL_PERMISSION_APK_OK", flush=True)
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
        # Exact published core contract: one-byte proof has no validator.
        # All real segments must carry the learned strong If-Range; mismatches
        # are rejected. Ordinary un-ranged fallback remains forbidden.
        proof = start == end == 0 and self.headers.get("If-Range") is None
        if not proof and self.headers.get("If-Range") != etag:
            self.respond(412, b"")
            return
        self.respond(206, asset[start:end + 1], {
            "ETag": etag, "Content-Range": f"bytes {start}-{end}/{len(asset)}",
            "Accept-Ranges": "bytes", "Content-Type": "application/vnd.android.package-archive"
        })
        if proof:
            print("FIXTURE_PROBE_OK", flush=True)
        else:
            print(f"FIXTURE_RANGE_OK {start} {end}", flush=True)

# Production core permits only standard TLS port 443. The isolated CI process
# binds loopback only, then immediately drops temporary bind privileges back to
# the runner before reading the synthetic APK/certificates or handling requests.
server = http.server.ThreadingHTTPServer(("127.0.0.1", 443), Handler)
if os.geteuid() == 0:
    uid, gid = int(os.environ["SUDO_UID"]), int(os.environ["SUDO_GID"])
    assert uid != 0 and gid != 0
    os.setgroups([])
    os.setgid(gid)
    os.setuid(uid)
    assert os.geteuid() == uid and os.getegid() == gid
asset = (directory / "update.apk").read_bytes()
assert 0 < len(asset) < 512 * 1024 * 1024
digest = hashlib.sha256(asset).hexdigest()
etag = '"' + digest + '"'
manifest = json.dumps({"tag_name": "v2", "draft": False, "prerelease": False,
                       "body": "Version code: 2\nSynthetic test fixture",
                       "assets": [{"name": "update.apk",
                                   "browser_download_url": "https://github.com/example/arne-smoke.invalid/releases/download/v2/update.apk",
                                   "size": len(asset), "digest": "sha256:" + digest}]}).encode()
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain(directory / "server.pem", directory / "server.key")
server.socket = context.wrap_socket(server.socket, server_side=True)
server.serve_forever()

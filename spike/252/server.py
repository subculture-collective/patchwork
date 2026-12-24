"""Loopback server for the iOS spike test: ranges, a log of requests, and a place to save results.

usage: server.py DATA_DIR OUT_DIR
"""
import json, re, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

data, out = Path(sys.argv[1]), Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
log, state = {}, {"stage": "none", "down": False}

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *_): pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        action, _, name = self.path.strip("/").partition("/")
        if action == "__stage": state["stage"] = name
        elif action in ("__down", "__up"): state["down"] = action == "__down"
        elif action == "__shot": (out / f"{name}.png").write_bytes(body)
        elif action == "__report": (out / f"{name}.txt").write_bytes(body)
        (out / "requests.json").write_text(json.dumps(log, indent=1))
        self.send_response(204); self.send_header("Content-Length", "0"); self.end_headers()

    def do_GET(self):
        asked = self.headers.get("Range")
        entry = {"path": self.path, "range": asked, "agent": self.headers.get("User-Agent")}
        log.setdefault(state["stage"], []).append(entry)
        if state["down"]:
            entry["status"] = "closed"
            self.close_connection = True
            return
        file = data / self.path.rsplit("/", 1)[-1]
        if not file.is_file():
            entry["status"] = 404
            self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers()
            return
        body, tiles = file.read_bytes(), "/tiles/" in self.path
        total = len(body)
        match = re.fullmatch(r"bytes=(\d+)-(\d+)", asked or "") if tiles and not self.path.startswith("/norange") else None
        if match:
            first, last = int(match[1]), min(int(match[2]), total - 1)
            body = body[first:last + 1]
            self.send_response(206); self.send_header("Content-Range", f"bytes {first}-{last}/{total}")
        else:
            self.send_response(200)
        entry.update(status=206 if match else 200, bytes=len(body))
        self.send_header("Content-Length", str(len(body)))
        self.send_header("ETag", '"spike"')
        self.send_header("Cache-Control", "public, max-age=31536000, immutable" if tiles else "no-cache, no-store, must-revalidate")
        self.end_headers()
        self.wfile.write(body)

ThreadingHTTPServer(("127.0.0.1", 8252), Handler).serve_forever()

#!/usr/bin/env python3
"""Tiny mock ASR server for end-to-end tests of the patched Gboard."""
import json
import re
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

LOG = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("gboard/work/mock_asr.log")
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 8000
COUNTER = {"n": 0}


class Handler(BaseHTTPRequestHandler):
    server_version = "MockASR/1.0"

    def log_message(self, fmt, *args):
        pass

    def _log(self, msg):
        with LOG.open("a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S ") + msg + "\n")

    def do_POST(self):
        n = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(n)
        COUNTER["n"] += 1
        ctype = self.headers.get("Content-Type", "")
        info = {
            "n": COUNTER["n"],
            "path": self.path,
            "content_type": ctype,
            "content_length": len(body),
            "authorization": self.headers.get("Authorization"),
            "x_api_key": self.headers.get("X-API-Key"),
        }
        if "multipart/form-data" in ctype:
            m = re.search(r"boundary=([^;]+)", ctype)
            if m:
                boundary = m.group(1).strip('"').encode()
                parts = []
                for chunk in body.split(b"--" + boundary):
                    if b"\r\n\r\n" not in chunk:
                        continue
                    head, data = chunk.split(b"\r\n\r\n", 1)
                    nm = re.search(br'name="([^"]+)"', head)
                    if nm:
                        parts.append((nm.group(1).decode(), len(data.rstrip(b"\r\n")), data[:12]))
                info["parts"] = [(a, b) for a, b, _ in parts]
                info["wav_header"] = next((c.hex() for a, b, c in parts if a == "file"), "")
                info["fields"] = {}
                # Parse text fields for diagnostics
                for chunk in body.split(b"--" + boundary):
                    if b"\r\n\r\n" not in chunk:
                        continue
                    head, data = chunk.split(b"\r\n\r\n", 1)
                    nm = re.search(br'name="([^"]+)"', head)
                    if nm and b"filename=" not in head:
                        info["fields"][nm.group(1).decode()] = data.rstrip(b"\r\n").decode("utf-8", "replace")
        elif "json" in ctype:
            try:
                j = json.loads(body.decode("utf-8"))
                info["json_keys"] = sorted(j.keys())
                info["audio_base64_len"] = len(j.get("audio_base64", ""))
            except Exception as e:
                info["json_error"] = str(e)
        self._log(json.dumps(info, ensure_ascii=False))
        if self.path.rstrip("/").endswith("/v1/tools/asr"):
            # DeepSeek ASR 响应格式：request_id / text / duration_ms
            resp = {"request_id": "mock-deepseek-%d" % COUNTER["n"], "text": "语音识别测试成功", "duration_ms": 1000}
        else:
            resp = {"text": "语音识别测试成功"}
        data = json.dumps(resp, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    LOG.parent.mkdir(parents=True, exist_ok=True)
    if LOG.exists():
        LOG.unlink()
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()

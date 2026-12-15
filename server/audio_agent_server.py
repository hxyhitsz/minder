#!/usr/bin/env python3
"""
AudioAgent 本地转录服务（Python 标准库，无第三方依赖）。

架构：
    Android App --(HTTP, token)--> 本服务 :8765 --(HTTP, localhost)--> whisper-server :8766

为什么套一层代理：
  * whisper-server 每次启动才加载模型，常驻后响应很快；但它没有鉴权，且返回格式固定。
  * 这里统一成我们自己的契约，以后换引擎（端侧/云端）只改这一个文件，App 不用动。

接口：
    GET  /api/v1/health
    POST /api/v1/transcribe?language=zh      （multipart: file=<wav>，或直接发 audio/wav 字节）
    鉴权头：X-AudioAgent-Token: <server/.token 里的值>
"""

import argparse
import json
import logging
import os
import re
import secrets
import socket
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
# 所有"状态"都放在这个目录里：换机器时整个拷走即可，代码与数据分离
DATA_DIR = Path(os.environ.get("AUDIOAGENT_DATA", "~/AudioAgent")).expanduser()
INBOX_DIR = DATA_DIR / "inbox"
TOKEN_FILE = BASE_DIR / ".token"
MAX_BODY_BYTES = 200 * 1024 * 1024          # 单个上传上限 200 MB
UPSTREAM_TIMEOUT = 600                       # 单次转录最长等待 10 分钟
STARTED_AT = time.time()

log = logging.getLogger("audioagent")
# whisper-server 是串行推理的，这里也串行化，避免并发把机器打满
transcribe_lock = threading.Lock()


def load_token() -> str:
    token = os.environ.get("AUDIOAGENT_TOKEN", "").strip()
    if token:
        return token
    if TOKEN_FILE.exists():
        token = TOKEN_FILE.read_text(encoding="utf-8").strip()
        if token:
            return token
    token = secrets.token_hex(16)
    TOKEN_FILE.write_text(token + "\n", encoding="utf-8")
    TOKEN_FILE.chmod(0o600)
    log.info("已生成新的访问 token，保存在 %s", TOKEN_FILE)
    return token


def parse_multipart(body: bytes, content_type: str) -> dict:
    """极简 multipart 解析：只取表单字段，足够 App 使用。"""
    m = re.search(r"boundary=(?:\"([^\"]+)\"|([^;]+))", content_type or "")
    if not m:
        return {}
    boundary = ("--" + (m.group(1) or m.group(2))).encode()
    fields = {}
    for part in body.split(boundary):
        if b"\r\n\r\n" not in part:
            continue
        head, _, data = part.partition(b"\r\n\r\n")
        if data.endswith(b"\r\n"):
            data = data[:-2]
        name_match = re.search(rb'name="([^"]+)"', head)
        if not name_match:
            continue
        fields[name_match.group(1).decode()] = data
    return fields


def upstream_ready(upstream: str) -> bool:
    m = re.match(r"http://([^:/]+):(\d+)", upstream)
    if not m:
        return False
    try:
        with socket.create_connection((m.group(1), int(m.group(2))), timeout=1):
            return True
    except OSError:
        return False


def call_upstream(upstream: str, wav_path: Path, language: str) -> dict:
    """把 wav 转发给 whisper-server 的 /inference，拿 verbose_json。"""
    boundary = "----AudioAgent" + uuid.uuid4().hex
    parts = []
    for name, value in (("response_format", "verbose_json"),
                        ("language", language),
                        ("temperature", "0")):
        parts.append(
            (f"--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n"
             f"{value}\r\n").encode()
        )
    parts.append(
        (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; "
         f"filename=\"{wav_path.name}\"\r\nContent-Type: audio/wav\r\n\r\n").encode()
    )
    parts.append(wav_path.read_bytes())
    parts.append(f"\r\n--{boundary}--\r\n".encode())
    body = b"".join(parts)

    req = urllib.request.Request(
        upstream.rstrip("/") + "/inference",
        data=body,
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=UPSTREAM_TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8", "replace"))


def normalize_upstream(raw: dict) -> dict:
    """whisper-server verbose_json -> 我们的稳定契约。"""
    segments = []
    for seg in raw.get("segments") or []:
        text = (seg.get("text") or "").strip()
        if not text:
            continue
        segments.append({
            "start": round(float(seg.get("start") or 0.0), 2),
            "end": round(float(seg.get("end") or 0.0), 2),
            "text": text,
        })
    return {
        "text": (raw.get("text") or "").strip(),
        "segments": segments,
        "language": raw.get("language") or "",
        "duration": segments[-1]["end"] if segments else 0.0,
    }


def write_inbox_note(stem: str, wav_bytes: bytes, result: dict, language: str) -> Path:
    """把一次转录落成"原始笔记"：inbox/<stem>.wav + inbox/<stem>.md（front-matter + 正文 + 分段）。"""
    INBOX_DIR.mkdir(parents=True, exist_ok=True)
    safe = re.sub(r"[^A-Za-z0-9_.-]", "_", stem) or "note"
    wav_path = INBOX_DIR / f"{safe}.wav"
    md_path = INBOX_DIR / f"{safe}.md"
    wav_path.write_bytes(wav_bytes)

    created = ""
    m = re.match(r"(\d{8})_(\d{6})", safe)
    if m:
        d, t = m.group(1), m.group(2)
        created = f"{d[0:4]}-{d[4:6]}-{d[6:8]}T{t[0:2]}:{t[2:4]}:{t[4:6]}+08:00"

    seg_lines = []
    for seg in result.get("segments", []):
        start = int(seg["start"])
        seg_lines.append(f"- {start // 60:02d}:{start % 60:02d}  {seg['text']}")
    body = result.get("text", "").strip()
    segments = "\n".join(seg_lines) if seg_lines else "- （无分段）"

    md = f"""---
id: {safe}
type: voice-note
created: {created}
duration_s: {round(result.get('audio_ms', 0) / 1000, 1)}
asr: whisper.cpp/{result.get('model', '')}
lang: {language}
audio: {wav_path.name}
source: phone
---

{body}

## segments

{segments}
"""
    md_path.write_text(md, encoding="utf-8")
    return md_path


class Handler(BaseHTTPRequestHandler):
    server_version = "AudioAgentASR/1.0"
    protocol_version = "HTTP/1.1"

    # ---- 基础工具 ----
    def _json(self, code: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _authorized(self) -> bool:
        if self.headers.get("X-AudioAgent-Token", "") == self.server.token:
            return True
        self._json(401, {"error": "invalid token"})
        return False

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return b""
        if length > MAX_BODY_BYTES:
            raise ValueError("body too large")
        return self.rfile.read(length)

    # ---- 路由 ----
    def do_GET(self):
        if self.path.split("?")[0] == "/api/v1/health":
            if not self._authorized():
                return
            ok = upstream_ready(self.server.upstream)
            self._json(200 if ok else 503, {
                "ok": ok,
                "engine": "whisper.cpp",
                "model": self.server.model_name,
                "upstream": self.server.upstream,
                "uptime_s": int(time.time() - STARTED_AT),
            })
        elif self.path.split("?")[0] in ("/", "/api/v1"):
            self._json(200, {"service": "AudioAgent ASR", "endpoints": [
                "GET /api/v1/health", "POST /api/v1/transcribe"]})
        else:
            self._json(404, {"error": "not found"})

    def _part_filename(self, content_type: str) -> str:
        body = getattr(self, "_raw_body", b"")
        m = re.search(rb'filename="([^"]+)"', body[:2048])
        return m.group(1).decode("utf-8", "replace") if m else ""

    def do_POST(self):
        if self.path.split("?")[0] != "/api/v1/transcribe":
            self._json(404, {"error": "not found"})
            return
        if not self._authorized():
            return
        started = time.time()
        client = self.client_address[0]
        try:
            body = self._read_body()
            self._raw_body = body
            if not body:
                self._json(400, {"error": "empty body"})
                return

            query = dict(urllib.parse.parse_qsl(self.path.split("?", 1)[1])) \
                if "?" in self.path else {}
            content_type = self.headers.get("Content-Type", "")

            language = query.get("language", "zh")
            if "multipart/form-data" in content_type:
                fields = parse_multipart(body, content_type)
                wav = fields.get("file") or fields.get("audio")
                lang_part = fields.get("language")
                if lang_part:
                    language = lang_part.decode("utf-8", "replace").strip() or language
            else:                                    # 直接发 wav 字节
                wav = body

            if not wav:
                self._json(400, {"error": "missing 'file' part"})
                return
            if not wav[:4] == b"RIFF":
                self._json(415, {"error": "expect 16k mono PCM WAV (RIFF)"})
                return

            tmp_dir = BASE_DIR / "tmp"
            tmp_dir.mkdir(exist_ok=True)
            wav_path = tmp_dir / f"{uuid.uuid4().hex}.wav"
            wav_path.write_bytes(wav)

            try:
                with transcribe_lock:
                    raw = call_upstream(self.server.upstream, wav_path, language)
            finally:
                wav_path.unlink(missing_ok=True)

            result = normalize_upstream(raw)
            result.update({
                "engine": "whisper.cpp",
                "model": self.server.model_name,
                "elapsed_ms": int((time.time() - started) * 1000),
                "audio_ms": int(len(wav) / 32),       # 16k*16bit*mono = 32 B/ms
            })
            log.info("%s 转录完成 %.1fs 音频 -> %d 字，耗时 %d ms",
                     client, result["audio_ms"] / 1000, len(result["text"]),
                     result["elapsed_ms"])

            # 顺手落成原始笔记，供后面的 agent 编译（M1 收件箱）
            try:
                stem = Path(self._part_filename(content_type) or f"note_{int(time.time())}").stem
                md_path = write_inbox_note(stem, wav, result, language)
                result["inbox"] = str(md_path)
                log.info("写入收件箱 %s", md_path)
            except Exception as e:  # noqa: BLE001 - 落盘失败不影响转录结果
                log.warning("写入收件箱失败: %s", e)

            self._json(200, result)
        except urllib.error.URLError as e:
            log.error("上游 whisper-server 不可用: %s", e)
            self._json(502, {"error": f"asr backend unavailable: {e}"})
        except Exception as e:  # noqa: BLE001 - 需要把错误回给客户端
            log.exception("转录失败")
            self._json(500, {"error": str(e)})

    def log_message(self, fmt, *args):
        log.debug("%s - %s", self.address_string(), fmt % args)


def main() -> int:
    ap = argparse.ArgumentParser(description="AudioAgent 本地转录服务")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址（默认 0.0.0.0，局域网可访问）")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--upstream", default="http://127.0.0.1:8766",
                    help="whisper-server 地址")
    ap.add_argument("--model-name", default="large-v3-turbo",
                    help="写进健康检查与响应里的模型名")
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s",
        stream=sys.stdout,
    )

    token = load_token()
    httpd = ThreadingHTTPServer((args.host, args.port), Handler)
    httpd.token = token
    httpd.upstream = args.upstream
    httpd.model_name = args.model_name
    httpd.daemon_threads = True

    log.info("AudioAgent ASR 监听 %s:%d -> %s", args.host, args.port, args.upstream)
    log.info("访问 token: %s", token)
    if not upstream_ready(args.upstream):
        log.warning("上游 %s 还没就绪，首次请求可能失败", args.upstream)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        log.info("收到中断，退出")
    return 0


if __name__ == "__main__":
    sys.exit(main())

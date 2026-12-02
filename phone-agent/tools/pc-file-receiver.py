# -*- coding: utf-8 -*-
"""
CodePlant PC 局域网 QQ 文件直传接收端（零第三方依赖，Python 3.8+ 通用）

用法：
    python pc-file-receiver.py --port 18899 --out ./qq_received_files --token 可选密钥

启动后把终端打印的 http://<电脑局域网IP>:18899 填入手机端 CodePlant：
「设置 -> MISC -> QQ 机器人与文件抓取控制台 -> 电脑/群配置 -> 电脑接收地址」即可一键/自动秒传。
"""
import argparse
import datetime
import json
import os
import re
import socket
import urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer


def safe_name(raw: str, fallback: str = "unnamed_file") -> str:
    s = urllib.parse.unquote(raw or "").strip()
    s = re.sub(r'[\\/:*?"<>|\r\n]+', "_", s)
    return s[:140] or fallback


def get_lan_ips():
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip:
            ips.append(ip)
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


def append_index_md(out_dir: str, entry: dict):
    idx_path = os.path.join(out_dir, "qq_files_index.md")
    need_header = not os.path.exists(idx_path)
    with open(idx_path, "a", encoding="utf-8") as fh:
        if need_header:
            fh.write("# CodePlant 电脑端接收到的 QQ 文件台账\n\n")
            fh.write("| 接收时间 | 文件名 | 格式 | 来源联系人/群 | 发送者 | 保存路径 |\n")
            fh.write("| :--- | :--- | :---: | :--- | :--- | :--- |\n")
        fh.write(
            f"| {entry['time']} | {entry['fileName']} | `{entry['fileExt']}` | "
            f"{entry['sourceChat']} | {entry['sourceSender']} | `{entry['savedPath']}` |\n"
        )


def make_handler(out_dir: str, auth_token: str):
    class Handler(BaseHTTPRequestHandler):
        def _check_auth(self) -> bool:
            if not auth_token:
                return True
            got = self.headers.get("X-Auth-Token", "").strip()
            return got == auth_token

        def _send_json(self, code: int, payload: dict):
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if self.path == "/health":
                return self._send_json(200, {"ok": True, "service": "codeplant-pc-qq-receiver"})
            self._send_json(200, {"ok": True, "hint": "POST /upload or /report from CodePlant Android"})

        def do_POST(self):
            if not self._check_auth():
                return self._send_json(401, {"ok": False, "error": "Invalid X-Auth-Token"})

            length = int(self.headers.get("Content-Length", "0") or "0")
            body = self.rfile.read(length) if length > 0 else b""
            now_str = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

            if self.path == "/upload":
                fname = safe_name(self.headers.get("X-File-Name", ""), f"qq_{int(datetime.datetime.now().timestamp())}.bin")
                fext = (self.headers.get("X-File-Ext", "") or os.path.splitext(fname)[1].lstrip(".").upper() or "FILE")
                source_chat = safe_name(self.headers.get("X-Source-Chat", ""), "QQ文件")
                source_sender = safe_name(self.headers.get("X-Source-Sender", ""), "")

                sub_dir = os.path.join(out_dir, source_chat)
                os.makedirs(sub_dir, exist_ok=True)
                dst = os.path.join(sub_dir, fname)
                if os.path.exists(dst):
                    stem, ext = os.path.splitext(fname)
                    ts = datetime.datetime.now().strftime("%H%M%S")
                    dst = os.path.join(sub_dir, f"{stem}_{ts}{ext}")
                with open(dst, "wb") as f:
                    f.write(body)

                entry = {
                    "time": now_str,
                    "fileName": fname,
                    "fileExt": fext,
                    "sourceChat": source_chat,
                    "sourceSender": source_sender or "-",
                    "savedPath": os.path.relpath(dst, out_dir),
                }
                append_index_md(out_dir, entry)
                print(f"[{now_str}] ✅ 接收文件：{fname} ({len(body)} bytes) ← {source_chat} -> {dst}")
                return self._send_json(200, {"ok": True, "savedPath": dst, "bytes": len(body)})

            if self.path == "/report":
                meta = json.loads(body.decode("utf-8") or "{}")
                entry = {
                    "time": now_str,
                    "fileName": meta.get("fileName", "未命名"),
                    "fileExt": meta.get("fileExt", "未知"),
                    "sourceChat": meta.get("sourceChat", "QQ"),
                    "sourceSender": meta.get("sourceSender", "-") or "-",
                    "savedPath": "(仅通知元数据，尚未下载实体)",
                }
                append_index_md(out_dir, entry)
                print(f"[{now_str}] 📝 接收文件汇报：{entry['fileName']} [{entry['fileExt']}] ← {entry['sourceChat']}")
                return self._send_json(200, {"ok": True, "logged": True})

            return self._send_json(404, {"ok": False, "error": "Unknown endpoint"})

    return Handler


def main():
    parser = argparse.ArgumentParser(description="CodePlant PC LAN QQ File Receiver")
    parser.add_argument("--host", default="0.0.0.0", help="Listen host")
    parser.add_argument("--port", type=int, default=18899, help="Listen port (default 18899)")
    parser.add_argument("--out", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "qq_received_files"), help="Output directory")
    parser.add_argument("--token", default="", help="Optional X-Auth-Token")
    args = parser.parse_args()

    os.makedirs(args.out, exist_ok=True)
    server = HTTPServer((args.host, args.port), make_handler(args.out, args.token))
    print("=" * 60)
    print("🚀 CodePlant 电脑端 QQ 文件直传接收器已启动")
    print(f"📂 文件保存目录: {os.path.abspath(args.out)}")
    for ip in get_lan_ips():
        print(f"🌐 手机端填入地址: http://{ip}:{args.port}")
    if args.token:
        print("🔐 已启用 X-Auth-Token 密钥校验")
    print("按 Ctrl+C 停止服务")
    print("=" * 60)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止接收服务。")


if __name__ == "__main__":
    main()

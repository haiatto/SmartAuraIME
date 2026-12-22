"""テスト用: この PC の 127.0.0.1:47651 を Aura（Tailscale の住所）へそのまま中継する。
Windows の tailscale serve は、自分の Tailscale 網の先にある機器へ直接は中継できなかったため、間に挟む。
止め方: このプロセスを終了する（PC を再起動しても止まる）。
"""
import asyncio
import pathlib
import re
import time

import sys

# 使い方: python aura_relay.py <Aura の Tailscale アドレス>
TARGET = (sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1", 47650)

LOG = pathlib.Path(__file__).with_name("aura_relay.log")

def note(data, extra=""):
    """届いたかどうかの確認用に、時刻・パス・ブラウザの種類だけ残す（合言葉や本文は残さない）"""
    m = re.match(rb"(GET|POST|HEAD) ([^ ?]*)", data)
    if not m:
        return
    ua = re.search(rb"(?i)\r\nuser-agent: ([^\r]*)", data)
    with LOG.open("a", encoding="utf-8") as f:
        f.write(f"{time.strftime('%m-%d %H:%M:%S')} {m[1].decode()} {m[2].decode('latin1')} | {ua[1].decode('latin1') if ua else '-'}{extra}\n")

async def pipe(r, w, log=False):
    try:
        while data := await r.read(65536):
            if log:
                note(data)
            w.write(data)
            await w.drain()
    except OSError:
        pass
    finally:
        w.close()

async def handle(r, w):
    try:
        r2, w2 = await asyncio.wait_for(asyncio.open_connection(*TARGET), 10)
    except (OSError, asyncio.TimeoutError):
        # Aura に届かない時も、スマホからここまでは来たことを残し、白い画面でなく理由を見せる
        try:
            note(await asyncio.wait_for(r.read(65536), 5), " [Aura に届かず]")
            body = "Aura に届きません。Aura の Tailscale がオンか確かめてください。".encode()
            w.write(b"HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain; charset=utf-8\r\n"
                    b"Connection: close\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            await w.drain()
        except (OSError, asyncio.TimeoutError):
            pass
        w.close()
        return
    await asyncio.gather(pipe(r, w2, log=True), pipe(r2, w))

async def main():
    server = await asyncio.start_server(handle, "127.0.0.1", 47651)  # この PC の中からだけ
    async with server:
        await server.serve_forever()

asyncio.run(main())

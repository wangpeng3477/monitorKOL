"""临时 mock：校验钉钉报文格式 + 加签正确性 + errcode 检测。用完即删。"""
import base64
import hashlib
import hmac
import json
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer

SECRET = "SECtest1234567890"
NOW = int(time.time() * 1000)
CALLS = {"n": 0}

BASE = [{
    "symbol": "BTCUSDT", "side": "BUY", "type": "MARKET", "positionSide": "SHORT",
    "executedQty": 1.0, "avgPrice": 63000.0, "totalPnl": 100.0,
    "orderTime": NOW - 7200_000,
}]
NEW = {
    "symbol": "ETHUSDT", "side": "SELL", "type": "MARKET", "positionSide": "SHORT",
    "executedQty": 5.0, "avgPrice": 1890.0, "totalPnl": 0,
    "orderTime": NOW - 60_000,
}


def expected_sign(ts):
    s = "%s\n%s" % (ts, SECRET)
    h = hmac.new(SECRET.encode(), s.encode(), hashlib.sha256).digest()
    return base64.b64encode(h).decode()


class H(BaseHTTPRequestHandler):
    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("content-length", 0)))
        path, _, query = self.path.partition("?")

        if "robot/send" in path:
            q = urllib.parse.parse_qs(query)
            ts = q.get("timestamp", [""])[0]
            got = q.get("sign", [""])[0]
            print("\n>>> 钉钉收到推送", flush=True)
            print("    timestamp = %s" % ts, flush=True)
            ok = (ts and got == expected_sign(ts))
            print("    加签校验  = %s" % ("通过" if ok else "失败 got=%s" % got), flush=True)
            try:
                p = json.loads(raw)
                print("    顶层字段  = %s" % sorted(p.keys()), flush=True)
                print("    msgtype   = %s" % p.get("msgtype"), flush=True)
                inner = p.get("text", {})
                print("    text 内层 = %s" % sorted(inner.keys()), flush=True)
                print("    content 首行 = %s" % inner.get("content", "").split("\n")[0], flush=True)
            except Exception as e:
                print("    报文解析失败: %s" % e, flush=True)

            # 第一次返回成功，第二次返回 errcode 非 0 验证检测
            CALLS["n"] += 1
            if CALLS["n"] == 1:
                body = json.dumps({"errcode": 0, "errmsg": "ok"}).encode()
            else:
                body = json.dumps({"errcode": 310000,
                                   "errmsg": "sign not match"}).encode()
        else:
            rows = list(BASE) + [NEW]
            body = json.dumps({"code": "000000", "success": True,
                               "data": {"total": len(rows), "list": rows}}).encode()

        self.send_response(200)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


print("mock 已启动，SECRET=%s" % SECRET, flush=True)
HTTPServer(("127.0.0.1", 8855), H).serve_forever()

"""供三种 Java 连接器联调的只读 HTTPS 服务。Python 3.10+，只使用标准库。"""
import argparse
import hmac
import json
import os
import ssl
from decimal import Decimal, InvalidOperation
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SOURCE = "TRAINING-LIMIT-01"
INPUT = {"type": "object", "properties": {
    key: {"type": "string", "description": label} for key, label in (
        ("amount", "目标头寸市值"), ("total", "组合总市值"), ("limit", "限额百分数"))
}, "additionalProperties": False}


def concentration(args):
    """用交叉相乘判断超限，展示权重时才舍入。省略参数时使用教学估值快照。"""
    if not isinstance(args, dict) or set(args) - INPUT["properties"].keys():
        raise ValueError("invalid fields")
    try:
        amounts = [Decimal(str(args.get(k, v))) for k, v in (
            ("amount", "300.04"), ("total", "1000"), ("limit", "30"))]
        if any(not x.is_finite() or abs(x) > 10**15 or x.as_tuple().exponent < -6 for x in amounts):
            raise ValueError("invalid precision")
        amount, total, limit = amounts
        if not 0 <= amount <= total or total <= 0 or not 0 <= limit <= 100:
            raise ValueError("invalid amount")
        return {"weightPct": str((amount * 100 / total).quantize(Decimal(".01"))),
                "overLimit": amount * 100 > total * limit, "source": SOURCE}
    except InvalidOperation as exc:
        raise ValueError("invalid decimal") from exc


def retrieve(query):
    rules = [
        ("集中度 权重 限额", "集中度限额按未舍入市值权重严格大于阈值判断。", "§2"),
        ("审批 复核", "申请人与复核人须为不同人员。", "§3"),
    ]
    if not isinstance(query, str) or not query.strip():
        raise ValueError("missing query")
    return {"hits": [dict(title="教学复核制度", text=s, source=SOURCE + section, score=1, tags=["复核"])
                     for keywords, s, section in rules if any(k in query for k in keywords.split())]}


def dispatch(path, req):
    if path == "/authorize":
        return 200, {"allowed": req.get("agent") in {"assistant", "researcher", "checker", "editor", "todo"}}
    if path == "/api/limits":
        return 200, concentration(req)
    if path == "/scripts/run" and req.get("scriptId") == "check_limit":
        return 200, concentration(req.get("input", {}))
    if path == "/kb":
        return 200, retrieve(req.get("query"))
    if path != "/mcp":
        return 404, {"code": "UNKNOWN_RESOURCE"}
    if req.get("jsonrpc") != "2.0":
        raise ValueError("invalid RPC")
    method = req.get("method")
    if method == "notifications/initialized":
        return 202, None
    if method == "initialize":
        result = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}},
                  "serverInfo": {"name": "ledgerlens-research-example", "version": "2.0"}}
    elif method == "tools/list":
        result = {"tools": [{"name": "check_limit", "description": "复算教学集中度", "inputSchema": INPUT}]}
    elif method == "tools/call" and req.get("params", {}).get("name") == "check_limit":
        reply = concentration(req["params"].get("arguments", {}))
        result = {"structuredContent": reply, "content": [{"type": "text", "text": json.dumps(reply)}]}
    else:
        return 200, {"jsonrpc": "2.0", "id": req.get("id"), "error": {"code": -32601, "message": "Unknown operation"}}
    return 200, {"jsonrpc": "2.0", "id": req.get("id"), "result": result}


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        if not hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + self.server.token):
            return self.reply(401, {"code": "AUTH_REQUIRED"})
        if (self.headers.get("X-Ledger-Tenant") != self.server.tenant
                or "research" not in self.headers.get("X-Ledger-Scopes", "").split()
                or not self.headers.get("X-Ledger-Subject")):
            return self.reply(403, {"code": "ACCESS_DENIED"})
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 65536:
                return self.reply(413, {"code": "SIZE"})
            data = json.loads(self.rfile.read(length))
            if not isinstance(data, dict):
                raise ValueError("object required")
            status, result = dispatch(self.path, data)
        except (ValueError, TypeError, KeyError, AttributeError):
            status, result = 400, {"code": "INVALID_INPUT"}
        self.reply(status, result)

    def reply(self, status, value):
        raw = b"" if value is None else json.dumps(value, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--port", type=int, default=9443)
    opts = parser.parse_args()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(opts.cert, opts.key)
    with ThreadingHTTPServer(("127.0.0.1", opts.port), Handler) as server:
        server.token = os.environ["RESEARCH_SERVICE_TOKEN"]
        server.tenant = os.environ["RESEARCH_TENANT"]
        if not server.token.strip() or not server.tenant.strip():
            parser.error("RESEARCH_SERVICE_TOKEN and RESEARCH_TENANT are required")
        server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()

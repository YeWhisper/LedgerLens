"""此文件由 Java 从受信 JAR 部署到一次性容器。接口只接受输入文件和已发布的复核操作。"""
import base64
import json
import os
import re
import signal
import sys
import tempfile
from decimal import Decimal, localcontext
from pathlib import Path

ROOT = Path("/work")
FILENAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,46}\.(?:json|txt|csv)")


def execute(request, root=ROOT):
    operation = request["operation"]
    files = request["files"]
    if operation not in {"sync", "limits"} or not isinstance(files, dict) or len(files) > 8:
        raise ValueError("invalid request")
    # 并发调用分别读取自己的快照，临时工作目录随后回收。源文件由服务端数据库保存。
    with tempfile.TemporaryDirectory(dir=root) as temp:
        for name, encoded in files.items():
            if not FILENAME.fullmatch(name):
                raise ValueError("invalid name")
            data = base64.b64decode(encoded, validate=True)
            if len(data) > 24576:
                raise ValueError("file too large")
            (Path(temp)/name).write_bytes(data)
        (root/".alive").touch()
        if operation == "sync":
            return {"files": sorted(files)}
        name = request["file"]
        if name not in files:
            raise ValueError("missing input")
        record = json.loads((Path(temp)/name).read_bytes())
        with localcontext() as ctx:
            ctx.prec = 42
            values = [Decimal(str(record[k])) for k in ("amount", "total", "limit")]
            if any(not v.is_finite() or abs(v) > 10**15 or v.as_tuple().exponent < -6 for v in values):
                raise ValueError("invalid precision")
            amount, total, limit = values
            if not 0 <= amount <= total or total <= 0 or not 0 <= limit <= 100:
                raise ValueError("invalid amounts")
            return {"file": name, "weightPct": str((amount*100/total).quantize(Decimal(".01"))),
                    "overLimit": amount*100 > total*limit}


if __name__ == "__main__":
    signal.alarm(6)
    try:
        print(json.dumps(execute(json.load(sys.stdin))))
    except (ArithmeticError, KeyError, TypeError, ValueError, OSError):
        print(json.dumps({"error": "INVALID_SANDBOX_INPUT"}))
        sys.exit(2)

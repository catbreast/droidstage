#!/usr/bin/env python3
"""pcall.py -- call droidstage app tools from inside the phone container.

Talks to commd's LOCAL leg (127.0.0.1:18711), the same dispatch the
sandbox reaches over tailnet. Auth token comes from /root/commd/commd.json
(local_token). Tools commd owns run in commd; everything else is
forwarded to the droidstage app and the response comes back here.

Usage:
    pcall.py <tool> [args-json] [--timeout SECS] [--show N] [--out FILE]
    pcall.py ping '{}'
    pcall.py status '{}'
    pcall.py shell '{"cmd": "id"}'
    pcall.py vscreen.see '{}' --out /tmp/see.jpg

Rules (same as the sandbox drivers):
- fresh uuid per call: commd's ledger caches results by id.
- vscreen.see / a11y.see return chunked base64 {"part": i, "parts": n,
  "data": "..."}; part i is fetched with {"part": i}. Parts are
  assembled here; with --out the bytes are written to FILE and only a
  short summary is printed (so a screenshot does not flood the caller),
  otherwise the assembled data is printed (utf-8 decoded when possible).
- app-forward calls cap ~15s server-side; commd shell calls cap ~60s.
- prints one JSON envelope; exit 0 only when status == "ok".
"""
import argparse
import base64
import hashlib
import json
import socket
import sys
import uuid

HOST, PORT = "127.0.0.1", 18711
CFG = "/root/commd/commd.json"


def load_token():
    with open(CFG) as f:
        return json.load(f)["local_token"]


def call(tool, args, timeout=70):
    s = socket.create_connection((HOST, PORT), timeout=10)
    s.settimeout(timeout)
    f = s.makefile("rw", encoding="utf-8", newline="\n")
    f.write(json.dumps({"type": "auth", "token": load_token()}) + "\n")
    f.flush()
    line = f.readline()
    if "auth_ok" not in line:
        raise RuntimeError("AUTH FAIL: " + line[:200])
    cid = uuid.uuid4().hex[:12]
    f.write(json.dumps({"id": cid, "tool": tool, "args": args}) + "\n")
    f.flush()
    while True:
        line = f.readline()
        if not line:
            raise RuntimeError("EOF waiting result")
        try:
            msg = json.loads(line)
        except Exception:
            continue
        if msg.get("id") == cid:
            return msg


def assemble(tool, args, timeout):
    """One call; if the result is chunked, fetch the remaining parts."""
    first = call(tool, args, timeout)
    res = first.get("result") or {}
    if not isinstance(res, dict) or "parts" not in res:
        return first
    n = res["parts"]
    chunks = [res.get("data", "")]
    for i in range(1, n):
        part_args = dict(args)
        part_args["part"] = i
        msg = call(tool, part_args, timeout)
        if msg.get("status") != "ok":
            raise RuntimeError("part %d failed: %s" % (i, msg))
        chunks.append((msg.get("result") or {}).get("data", ""))
    res["data"] = "".join(chunks)
    return first


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("tool")
    ap.add_argument("args", nargs="?", default="{}")
    ap.add_argument("--timeout", type=int, default=70)
    ap.add_argument("--show", type=int, default=0, help="truncate printed JSON to N chars (0 = full)")
    ap.add_argument("--out", help="write assembled chunked bytes to FILE, print summary only")
    ns = ap.parse_args()
    args = json.loads(ns.args)
    try:
        msg = assemble(ns.tool, args, ns.timeout)
    except Exception as e:
        print(json.dumps({"status": "error", "error": str(e)}, ensure_ascii=False))
        return 1
    res = msg.get("result") or {}
    if ns.out and isinstance(res, dict) and "data" in res:
        raw = base64.b64decode(res["data"])
        with open(ns.out, "wb") as fh:
            fh.write(raw)
        out = dict(msg)
        out["result"] = {
            k: v for k, v in res.items() if k != "data"
        }
        out["result"]["file"] = ns.out
        out["result"]["bytes"] = len(raw)
        out["result"]["sha256"] = hashlib.sha256(raw).hexdigest()
        text = json.dumps(out, ensure_ascii=False)
    else:
        if isinstance(res, dict) and "data" in res:
            try:
                res["data"] = base64.b64decode(res["data"]).decode("utf-8")
            except Exception:
                pass
        text = json.dumps(msg, ensure_ascii=False)
    if ns.show:
        text = text[: ns.show]
    print(text)
    return 0 if msg.get("status") == "ok" else 1


if __name__ == "__main__":
    sys.exit(main())

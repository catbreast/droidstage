// droidstage Cloudflare Worker: Durable Object (WebSocket Hibernation) + MCP Streamable HTTP
// Zero external dependencies. Designed for Cloudflare Workers Free Plan (SQLite-backed DO).

const PROTOCOL_VERSION = "2025-03-26";
const SERVER_INFO = { name: "droidstage-relay", version: "0.1.0" };
const DEFAULT_CALL_TIMEOUT_MS = 50_000;
const MAX_CHUNKS = 1024;
const MAX_REASSEMBLED_BYTES = 16 * 1024 * 1024; // 16 MiB safety cap

// 默认拒绝的高危工具；仅当 env.ALLOW_DANGEROUS === "1" 时放行
const DANGEROUS_TOOLS = new Set([
  "shell",
  "linux.exec",
  "files.write",
  "files.delete",
]);

const MCP_TOOLS = [
  {
    name: "phone_call",
    description:
      "Call a droidstage commd tool on the connected Android device and wait synchronously for its result (timeout 50s).",
    inputSchema: {
      type: "object",
      properties: {
        tool: {
          type: "string",
          description: "commd tool name, e.g. ping, status, vscreen.see, a11y.status, curtain.status, lock.unlock",
        },
        args: {
          type: "object",
          description: "Optional JSON object of arguments passed to the commd tool.",
          additionalProperties: true,
        },
        device: {
          type: "string",
          description: "Optional target device ID (defaults to DEFAULT_DEVICE).",
        },
      },
      required: ["tool"],
      additionalProperties: false,
    },
  },
  {
    name: "phone_status",
    description:
      "Check whether the droidstage device is currently connected to the relay and return its latest telemetry.",
    inputSchema: {
      type: "object",
      properties: {
        device: {
          type: "string",
          description: "Optional target device ID (defaults to DEFAULT_DEVICE).",
        },
      },
      additionalProperties: false,
    },
  },
];

// 常量时间字符串比对，防时序侧信道；任一侧为空则 fail-closed 返回 false
function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length === 0 || b.length === 0) {
    return false;
  }
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  if (ab.byteLength !== bb.byteLength) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < ab.byteLength; i++) {
    diff |= ab[i] ^ bb[i];
  }
  return diff === 0;
}

function jsonResponse(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...extraHeaders,
    },
  });
}

function rpcOk(id, result) {
  return { jsonrpc: "2.0", id, result };
}

function rpcError(id, code, message, data) {
  const err = { code, message };
  if (data !== undefined) err.data = data;
  return { jsonrpc: "2.0", id: id ?? null, error: err };
}

function mcpToolResult(payload, isError = false) {
  const res = {
    content: [{ type: "text", text: typeof payload === "string" ? payload : JSON.stringify(payload) }],
  };
  if (isError) res.isError = true;
  return res;
}

function normalizeDevice(device, env) {
  const raw = typeof device === "string" && device.trim() ? device.trim() : (env.DEFAULT_DEVICE || "default").trim();
  return raw || "default";
}

function getDeviceStub(env, device) {
  const id = env.DEVICE_RELAY.idFromName(device);
  return env.DEVICE_RELAY.get(id);
}

// ---------------- Worker 入口 ----------------

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const { pathname } = url;

    if (pathname === "/health" && request.method === "GET") {
      return jsonResponse({ ok: true, service: SERVER_INFO.name, version: SERVER_INFO.version });
    }

    // 1. 手机 commd 出站 WSS 接入
    if (pathname === "/ws") {
      if (request.method !== "GET") {
        return jsonResponse({ ok: false, error: "method_not_allowed" }, 405);
      }
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return jsonResponse({ ok: false, error: "expected_websocket_upgrade" }, 426);
      }
      const token = request.headers.get("X-Token") || "";
      if (!timingSafeEqual(token, env.DEVICE_TOKEN)) {
        return jsonResponse({ ok: false, error: "unauthorized" }, 401);
      }
      const device = normalizeDevice(request.headers.get("X-Device"), env);
      const stub = getDeviceStub(env, device);
      return stub.fetch(request);
    }

    // 2. MCP Streamable HTTP (JSON-RPC 2.0)
    if (pathname === "/mcp") {
      if (request.method === "OPTIONS") {
        return new Response(null, { status: 204 });
      }
      if (request.method !== "POST") {
        return jsonResponse({ ok: false, error: "method_not_allowed" }, 405, { Allow: "POST, OPTIONS" });
      }
      const auth = request.headers.get("Authorization") || "";
      const bearer = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
      if (!timingSafeEqual(bearer, env.MCP_TOKEN)) {
        return jsonResponse(
          { ok: false, error: "unauthorized" },
          401,
          { "WWW-Authenticate": 'Bearer realm="droidstage-mcp"' }
        );
      }
      return handleMcpPost(request, env);
    }

    return jsonResponse({ ok: false, error: "not_found" }, 404);
  },
};

async function handleMcpPost(request, env) {
  let msg;
  try {
    msg = await request.json();
  } catch {
    return jsonResponse(rpcError(null, -32700, "Parse error: invalid JSON"), 400);
  }

  if (!msg || typeof msg !== "object" || Array.isArray(msg) || msg.jsonrpc !== "2.0" || typeof msg.method !== "string") {
    return jsonResponse(rpcError(msg?.id ?? null, -32600, "Invalid Request: expected JSON-RPC 2.0 object"), 400);
  }

  const { id, method, params } = msg;

  // JSON-RPC 通知（无 id，如 notifications/initialized）按 Streamable HTTP 规范回 202
  if (method === "notifications/initialized" || (id === undefined && method.startsWith("notifications/"))) {
    return new Response(null, { status: 202 });
  }

  if (method === "initialize") {
    const clientVersion = typeof params?.protocolVersion === "string" ? params.protocolVersion : PROTOCOL_VERSION;
    return jsonResponse(
      rpcOk(id, {
        protocolVersion: clientVersion,
        capabilities: { tools: {} },
        serverInfo: SERVER_INFO,
      })
    );
  }

  if (method === "ping") {
    return jsonResponse(rpcOk(id, {}));
  }

  if (method === "tools/list") {
    return jsonResponse(rpcOk(id, { tools: MCP_TOOLS }));
  }

  if (method === "tools/call") {
    const toolName = params?.name;
    const toolArgs = params?.arguments && typeof params.arguments === "object" ? params.arguments : {};

    if (toolName === "phone_status") {
      const device = normalizeDevice(toolArgs.device, env);
      const stub = getDeviceStub(env, device);
      const resp = await stub.fetch("https://do.internal/status", {
        headers: { "X-Device": device },
      });
      const data = await resp.json();
      return jsonResponse(rpcOk(id, mcpToolResult(data, false)));
    }

    if (toolName === "phone_call") {
      const commdTool = typeof toolArgs.tool === "string" ? toolArgs.tool.trim() : "";
      if (!commdTool) {
        return jsonResponse(
          rpcOk(id, mcpToolResult({ ok: false, error: "invalid_arguments", message: "Missing required string parameter: tool" }, true))
        );
      }

      // 工具白名单/黑名单策略：默认拒绝高危工具
      if (DANGEROUS_TOOLS.has(commdTool.toLowerCase()) && env.ALLOW_DANGEROUS !== "1") {
        return jsonResponse(
          rpcOk(
            id,
            mcpToolResult(
              {
                ok: false,
                error: "tool_denied",
                tool: commdTool,
                message: `Tool "${commdTool}" is blocked by default policy. Set ALLOW_DANGEROUS="1" in Worker env to enable.`,
              },
              true
            )
          )
        );
      }

      const commdArgs =
        toolArgs.args && typeof toolArgs.args === "object" && !Array.isArray(toolArgs.args)
          ? toolArgs.args
          : {};
      const device = normalizeDevice(toolArgs.device, env);
      const stub = getDeviceStub(env, device);

      const resp = await stub.fetch("https://do.internal/call", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Device": device,
        },
        body: JSON.stringify({
          tool: commdTool,
          args: commdArgs,
          timeoutMs: DEFAULT_CALL_TIMEOUT_MS,
        }),
      });
      const data = await resp.json();
      return jsonResponse(rpcOk(id, mcpToolResult(data, !data.ok)));
    }

    return jsonResponse(rpcError(id, -32602, `Unknown tool: ${String(toolName)}`));
  }

  return jsonResponse(rpcError(id, -32601, `Method not found: ${method}`));
}

// ---------------- Durable Object: DeviceRelay ----------------

export class DeviceRelay {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    // 活跃请求期间 DO 不会休眠，内存 Map 足够追踪在途命令与大结果分片
    this.pendingCalls = new Map(); // id -> { resolve, timer }
    this.chunkBuffers = new Map(); // id -> { chunks: Map<seq, string>, bytes: number, startedAt: number }
  }

  // 获取当前存活的设备 WebSocket（按连接模型同一 device 仅保留 1 条最新连接）
  getActiveSocket() {
    const sockets = this.ctx.getWebSockets();
    return sockets.length > 0 ? sockets[sockets.length - 1] : null;
  }

  getAttachment(ws) {
    try {
      return ws.deserializeAttachment() || {};
    } catch {
      return {};
    }
  }

  setAttachment(ws, patch) {
    const next = { ...this.getAttachment(ws), ...patch };
    try {
      ws.serializeAttachment(next);
    } catch {
      // 忽略已关闭 socket 的序列化异常
    }
    return next;
  }

  safeSend(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
      return true;
    } catch {
      return false;
    }
  }

  failAllPending(errorCode, message) {
    for (const [id, entry] of this.pendingCalls.entries()) {
      clearTimeout(entry.timer);
      entry.resolve({ ok: false, id, error: errorCode, message });
    }
    this.pendingCalls.clear();
    this.chunkBuffers.clear();
  }

  async fetch(request) {
    const url = new URL(request.url);

    // 1. 设备 WebSocket 接入：同 device 新连接踢旧连接
    if (url.pathname === "/ws" && request.headers.get("Upgrade")?.toLowerCase() === "websocket") {
      const device = request.headers.get("X-Device") || "default";
      const role = request.headers.get("X-Role") || "root";
      const capsHeader = (request.headers.get("X-Caps") || "")
        .split(",")
        .map((s) => s.trim())
        .filter(Boolean);

      // 踢掉旧连接
      for (const oldWs of this.ctx.getWebSockets()) {
        try {
          oldWs.close(1000, "replaced by new connection");
        } catch {
          // ignore
        }
      }

      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);

      this.ctx.acceptWebSocket(server, [device]);
      const now = Date.now();
      this.setAttachment(server, {
        device,
        role,
        caps: capsHeader,
        connectedAt: now,
        lastSeenMs: now,
        tele: null,
      });

      return new Response(null, { status: 101, webSocket: client });
    }

    // 2. 内部状态查询（供 phone_status）
    if (url.pathname === "/status") {
      const device = request.headers.get("X-Device") || "default";
      const ws = this.getActiveSocket();
      if (!ws) {
        return jsonResponse({
          ok: true,
          online: false,
          device,
          tele: null,
          connectedAt: null,
          lastSeenMs: null,
        });
      }
      const meta = this.getAttachment(ws);
      return jsonResponse({
        ok: true,
        online: true,
        device: meta.device || device,
        role: meta.role || "root",
        caps: meta.caps || [],
        connectedAt: meta.connectedAt || null,
        lastSeenMs: meta.lastSeenMs || null,
        tele: meta.tele || null,
      });
    }

    // 3. 内部同步调用（供 phone_call）
    if (url.pathname === "/call" && request.method === "POST") {
      const device = request.headers.get("X-Device") || "default";
      const ws = this.getActiveSocket();
      if (!ws) {
        return jsonResponse({
          ok: false,
          error: "device_offline",
          device,
          message: `Device "${device}" is offline (no active relay WebSocket).`,
        });
      }

      const body = await request.json();
      const tool = body.tool;
      const args = body.args ?? {};
      const timeoutMs = Number(body.timeoutMs) > 0 ? Number(body.timeoutMs) : DEFAULT_CALL_TIMEOUT_MS;

      const id = `cf-${Date.now()}-${crypto.randomUUID().slice(0, 8)}`;
      const issuedMs = Date.now();
      const cmd = {
        id,
        tool,
        args,
        issued_ms: issuedMs,
        deadline_ms: issuedMs + timeoutMs,
        hop: "relay",
      };

      const result = await new Promise((resolve) => {
        const timer = setTimeout(() => {
          this.pendingCalls.delete(id);
          this.chunkBuffers.delete(id);
          resolve({
            ok: false,
            id,
            device,
            error: "timeout",
            message: `Command "${tool}" timed out after ${Math.round(timeoutMs / 1000)}s.`,
          });
        }, timeoutMs);

        this.pendingCalls.set(id, { resolve, timer });

        if (!this.safeSend(ws, cmd)) {
          clearTimeout(timer);
          this.pendingCalls.delete(id);
          resolve({
            ok: false,
            id,
            device,
            error: "device_offline",
            message: `Failed to send command to device "${device}".`,
          });
        }
      });

      return jsonResponse(result);
    }

    return jsonResponse({ ok: false, error: "not_found" }, 404);
  }

  // WebSocket Hibernation 回调：处理 commd 发来的所有文本帧
  async webSocketMessage(ws, message) {
    if (typeof message !== "string") return;

    let frame;
    try {
      frame = JSON.parse(message);
    } catch {
      return;
    }
    if (!frame || typeof frame !== "object") return;

    const now = Date.now();

    switch (frame.type) {
      case "hello": {
        const clientCaps = Array.isArray(frame.caps) ? frame.caps : [];
        const negotiated = clientCaps.includes("chunk1") ? ["chunk1"] : [];
        this.setAttachment(ws, {
          device: typeof frame.device === "string" ? frame.device : this.getAttachment(ws).device,
          role: typeof frame.role === "string" ? frame.role : "root",
          caps: negotiated,
          lastSeenMs: now,
          tele: frame.tele ?? null,
        });
        this.safeSend(ws, { type: "hello_ack", caps: negotiated });
        break;
      }

      case "ping": {
        this.setAttachment(ws, {
          lastSeenMs: now,
          tele: frame.tele ?? this.getAttachment(ws).tele ?? null,
        });
        // 回 pong 刷新 commd 的 last_rx_ms（防 60s 读空闲断连）
        this.safeSend(ws, { type: "pong", ts: now });
        break;
      }

      case "cmd_ack": {
        this.setAttachment(ws, { lastSeenMs: now });
        break;
      }

      case "result": {
        this.setAttachment(ws, { lastSeenMs: now });
        const payload = frame.result;
        if (payload && typeof payload === "object" && typeof payload.id === "string") {
          this.deliverResult(ws, payload);
        }
        break;
      }

      case "result_chunk": {
        this.setAttachment(ws, { lastSeenMs: now });
        const { id, seq, data } = frame;
        if (typeof id !== "string" || typeof seq !== "number" || typeof data !== "string") break;

        let buf = this.chunkBuffers.get(id);
        if (!buf) {
          buf = { chunks: new Map(), bytes: 0, startedAt: now };
          this.chunkBuffers.set(id, buf);
        }
        if (buf.chunks.size >= MAX_CHUNKS) {
          this.chunkBuffers.delete(id);
          this.resolvePending(id, { ok: false, id, error: "result_too_large", message: "Too many result chunks" });
          this.safeSend(ws, { type: "result_ack", id });
          break;
        }
        const chunkBytes = new TextEncoder().encode(data).byteLength;
        if (buf.bytes + chunkBytes > MAX_REASSEMBLED_BYTES) {
          this.chunkBuffers.delete(id);
          this.resolvePending(id, { ok: false, id, error: "result_too_large", message: "Result exceeds 16 MiB limit" });
          this.safeSend(ws, { type: "result_ack", id });
          break;
        }
        if (!buf.chunks.has(seq)) {
          buf.chunks.set(seq, data);
          buf.bytes += chunkBytes;
        }
        break;
      }

      case "result_end": {
        this.setAttachment(ws, { lastSeenMs: now });
        const { id, bytes } = frame;
        if (typeof id !== "string") break;

        const buf = this.chunkBuffers.get(id);
        this.chunkBuffers.delete(id);

        if (!buf) {
          // 可能是重连重发的孤立 end 帧，忽略不 ack 以免误清 outbox
          break;
        }

        const seqs = Array.from(buf.chunks.keys()).sort((a, b) => a - b);
        const fullText = seqs.map((s) => buf.chunks.get(s)).join("");
        const actualBytes = new TextEncoder().encode(fullText).byteLength;

        if (typeof bytes === "number" && actualBytes !== bytes) {
          // 分片不完整，不回 result_ack（等待重传或超时），直接报错给等待方
          this.resolvePending(id, {
            ok: false,
            id,
            error: "chunk_size_mismatch",
            message: `Expected ${bytes} bytes, got ${actualBytes} bytes`,
          });
          break;
        }

        let parsed;
        try {
          parsed = JSON.parse(fullText);
        } catch {
          this.safeSend(ws, { type: "result_ack", id });
          this.resolvePending(id, { ok: false, id, error: "invalid_result_json", message: "Failed to parse reassembled result JSON" });
          break;
        }

        this.deliverResult(ws, parsed);
        break;
      }

      default:
        break;
    }
  }

  deliverResult(ws, payload) {
    const id = payload.id;
    // 无论当前是否有等待方（含离线重连 flush 的历史 outbox 结果），都必须回 result_ack 让 commd 清理 outbox
    this.safeSend(ws, { type: "result_ack", id });

    const meta = this.getAttachment(ws);
    const response = payload.ok
      ? { ok: true, id, device: meta.device || "default", result: payload.result ?? null }
      : { ok: false, id, device: meta.device || "default", error: payload.error || "command_failed" };

    this.resolvePending(id, response);
  }

  resolvePending(id, response) {
    const entry = this.pendingCalls.get(id);
    if (!entry) return;
    clearTimeout(entry.timer);
    this.pendingCalls.delete(id);
    entry.resolve(response);
  }

  async webSocketClose(ws) {
    // 若已无其他活跃连接（非被新连接替换），立刻结束所有在途等待
    const remaining = this.ctx.getWebSockets().filter((s) => s !== ws);
    if (remaining.length === 0) {
      this.failAllPending("device_disconnected", "Device WebSocket closed while command was in flight.");
    }
  }

  async webSocketError(ws) {
    const remaining = this.ctx.getWebSockets().filter((s) => s !== ws);
    if (remaining.length === 0) {
      this.failAllPending("device_disconnected", "Device WebSocket errored while command was in flight.");
    }
  }
}

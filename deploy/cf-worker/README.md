# Zero-VPS relay: Cloudflare Worker + MCP

For the common case where the only always-on machine is the
assistant itself (e.g. Gemini on the web, whose sandbox is
short-lived and cannot join a tailnet) and there is no VPS.

The phone dials out; the assistant calls in over HTTPS:

```
assistant ──MCP/HTTPS──▶ Cloudflare Worker (free tier)
                              │  Durable Object per device
phone commd ──WSS outbound──▶ ┘
```

- The phone needs no public IP, no tailnet, no port forwarding.
  commd's existing relay transport connects out to the Worker and
  reconnects by itself; the guard keeps it alive.
- The assistant registers the Worker as a Custom MCP server and
  gets two tools: `phone_call` (run one commd tool, wait for the
  result) and `phone_status` (is the phone connected).
- Cost: Cloudflare Workers free tier is plenty for personal
  automation. No domain required — a `*.workers.dev` subdomain
  works.

## Deploy

```sh
cd deploy/cf-worker
npx wrangler deploy
npx wrangler secret put DEVICE_TOKEN   # long random; phone proves itself with it
npx wrangler secret put MCP_TOKEN      # long random; assistant proves itself with it
```

Then point the phone at it — in the container's `commd.json`:

```json
{
  "base": "https://droidstage-relay.<your-subdomain>.workers.dev",
  "token": "<DEVICE_TOKEN>",
  "device": "my-phone"
}
```

Restart commd (or reboot; the guard relaunches it). Finally add
`https://droidstage-relay.<your-subdomain>.workers.dev/mcp` as a
Custom MCP server in your assistant, with header
`Authorization: Bearer <MCP_TOKEN>`.

## Security defaults

This puts a phone-control endpoint on the public internet, so the
defaults are conservative:

- Two independent long random tokens: the phone's `DEVICE_TOKEN`
  and the assistant's `MCP_TOKEN`. Neither goes in a chat.
- Dangerous tools (`shell`, `linux.exec`, `files.write`,
  `files.delete`) are **refused** unless you set
  `ALLOW_DANGEROUS=1` in `wrangler.toml` vars and redeploy.
- The blackout curtain still applies: `lock.unlock` raises it by
  default, so remote control does not expose the screen locally.
- Kill switch: `npx wrangler secret put DEVICE_TOKEN` with a new
  value (or delete the Worker) cuts the phone off instantly;
  rotating `MCP_TOKEN` cuts the assistant off.

## Limits vs. a tailnet/VPS setup

- No redundancy: phone offline = tools return `device_offline`.
- One synchronous call waits at most ~50 s; long jobs should be
  started and polled. Screenshots are chunked automatically.
- Latency is higher than a direct tailnet connection. Check-ins,
  coupon grabs, notification alarms: fine. Interactive browsing:
  use a tailnet.

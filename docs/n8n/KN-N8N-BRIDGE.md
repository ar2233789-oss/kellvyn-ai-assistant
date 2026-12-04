# KN ↔ n8n bridge

## Boundary

KN-004 remains the only decision-making brain. n8n is an optional automation transport: it receives a small, typed request from the central Kotlin tool registry and does not provide language-model inference, planning, memory, or agent delegation.

The first integration deliberately supports **task intake only**. It creates a request with state `PENDING_APPROVAL`; it must not send messages, change accounts, delete files, run shell commands, or call arbitrary URLs before the owner approves the request in the n8n workflow.

## App-side configuration

Open the separate Android launcher shortcut **Configurar n8n** and enter a production Webhook URL plus a private token. This setup screen is separate from the approved main chat interface. The token is encrypted using Android Keystore through `BotTokenStore` and is never placed in the model prompt or request details.

The endpoint must:
- use HTTPS, or plain HTTP only on `localhost` / `127.0.0.1` for an n8n instance on the same phone;
- be a production path under `/webhook/` (not `/webhook-test/`);
- have no URL username/password, query string, or fragment;
- be configured in n8n with Header Auth using header `Authorization` and value `Bearer <the same private token>`. The app sends the token only in this standard Authorization header; n8n marks `headers.authorization` as sensitive in Webhook execution output.

The app also requires its existing **Acesso à Web** switch to be enabled before it sends a request.

## Configure the first n8n workflow

1. In n8n, create a Data Table named `kn_pending_approvals` with these columns:
   - `request_id` (string; unique at the workflow level)
   - `protocol`, `source`, `state`, `title`, `category`, `details` (string)
   - `created_at_ms` (number)
2. Create a workflow with a **Webhook** trigger:
   - HTTP Method: `POST`
   - Path: `kellvyn/kn/v1`
   - Authentication: `Header Auth`
   - Credential header name: `Authorization`
   - Credential header value: `Bearer <the same private token>`
   - Response: `Using Respond to Webhook Node`
3. Add validation before storage. Accept only `protocol = KELLVYN_N8N/1`, `state = PENDING_APPROVAL`, the four allowed categories, a non-empty title up to 100 characters, and details up to 2,800 characters. Read input values from the Webhook node's `body` object.
4. Add a Data Table **If Row Exists** check using `request_id`. If it exists, do not insert it again. If it doesn't, insert the request into `kn_pending_approvals`. Both paths can return the same acknowledgement.
5. Add a **Respond to Webhook** node to each accepted path. Return HTTP 202 and JSON with protocol `KELLVYN_N8N/1`, `accepted: true`, the exact incoming `request_id`, and state `PENDING_APPROVAL`.
6. Publish/activate the workflow and copy its **Production URL** into the Android shortcut **Configurar n8n**. Do not paste the test URL.

The official Webhook node supports Header Auth and distinguishes test from production URLs; production webhooks become active when the workflow is published. The Data Table node supports row existence checks and insertion. See the official [Webhook documentation](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.webhook/) and [Data Table row operations](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.datatable/rows).

## Hosting on the Poco F6

As of 2026-12-04, n8n 3.x is the stable line and self-hosted v3 requires Docker; npm installs remain on the 2.x line, which receives security/critical fixes but no new features. The official npm installer supports Node.js 20.19–24.x. Termux currently packages Node.js 24.x, but n8n does not officially certify Android/Termux, so this is an **experimental local-only route** and must pass on-device validation before being treated as a supported deployment.

For a first Termux trial, install the compatible Node.js LTS and npm packages, then install the maintained 2.x line explicitly. Bind the n8n listener to loopback only, keep the Android app pointed at `http://127.0.0.1:5678/webhook/kellvyn/kn/v1`, and do not expose the editor or webhook to the LAN or internet. Keep in mind Android may stop background processes; the n8n process must be running whenever the KN calls it.

Official references: [n8n v3 release and support policy](https://blog.n8n.io/n8n-v3-is-here/), [npm installation requirements](https://docs.n8n.io/deploy/host-n8n/install-options/install-with-npm/), and [Termux Node.js LTS package](https://github.com/termux/termux-packages/tree/master/packages/nodejs-lts).

## Webhook contract

The app sends a JSON object:

```json
{
  "protocol": "KELLVYN_N8N/1",
  "request_id": "UUID",
  "source": "KN-004",
  "state": "PENDING_APPROVAL",
  "created_at_ms": 0,
  "title": "Short task title",
  "category": "research | organization | communication | device",
  "details": "Untrusted plain text describing the requested task"
}
```

The workflow must validate the protocol, category, field lengths, and idempotency key. Treat `details` as **untrusted text**, not code, a URL, a shell command, or an instruction to a downstream model.

Only return success after the request has been durably stored in a pending queue. Respond with HTTP 200 or 202 and exactly this response shape (the ID must match the request):

```json
{
  "protocol": "KELLVYN_N8N/1",
  "accepted": true,
  "request_id": "same UUID",
  "state": "PENDING_APPROVAL"
}
```

The Android client rejects redirects, non-2xx responses, oversized responses, mismatched request IDs, and any acknowledgement that does not explicitly say `PENDING_APPROVAL`.

## Approval boundary

A separate owner-controlled approval step in n8n must decide whether a pending request can continue. Do not make the intake webhook itself execute the requested action. Route by the fixed `category` enum, and keep credentials inside n8n's credential store.

## Current limitation

This repository change defines the Android bridge and protocol. It does not create or host an n8n instance. The webhook must be installed and configured before the tool can make a successful call. The KN remains local and can continue using its native tools while n8n is unavailable.

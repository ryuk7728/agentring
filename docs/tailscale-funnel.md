# Tailscale Funnel: phone anywhere, no VPS

This deployment keeps AgentRing on your own computer while allowing the Android
app to use ordinary Wi-Fi or mobile data. The host stays connected to Tailscale;
the phone does not need to join the tailnet.

Funnel is public ingress. AgentRing still authenticates the daemon with its API
key and each paired phone with its revocable device JWT. Tailscale terminates
HTTPS for the relay and LiveKit signalling. Call media uses LiveKit's
authenticated TURN/TLS fallback through a second Funnel TCP port.

```mermaid
flowchart LR
    Phone[Android phone<br/>ordinary internet]
    Agent[AgentRing daemon<br/>home computer]
    Funnel[Tailscale Funnel<br/>public TLS ingress]
    Proxy[Caddy router]
    Relay[AgentRing relay]
    LiveKit[LiveKit<br/>signalling + TURN/TLS]

    Phone -->|HTTPS / WSS :443| Funnel
    Agent -->|HTTPS / WSS :443| Funnel
    Funnel --> Proxy
    Proxy --> Relay
    Proxy -->|/rtc| LiveKit
    Phone -->|encrypted call media :10000| Funnel
    Funnel --> LiveKit
```

## What you need

- A Linux computer that stays on, with Docker Engine and Docker Compose v2.
- Tailscale logged in on that computer, with MagicDNS, HTTPS and Funnel enabled.
- An Android phone. Tailscale is not required on the phone.
- The two Firebase files from [the Firebase guide](firebase.md), so calls and
  messages can wake a locked phone.

There is no VPS, domain purchase or router port forwarding in this setup.

## Limitations

- Funnel is beta, TCP-only, and has non-configurable bandwidth limits.
- TURN/TLS can have more latency than LiveKit's normal UDP path.
- Funnel permits only public ports 443, 8443, and 10000. This guide uses 443 for
  relay/signalling and 10000 for TURN/TLS.
- A port cannot be both private Tailscale Serve and public Funnel. Move anything
  currently using Serve on 443 before enabling this deployment.

## 1. Clone this fork

The Funnel deployment is currently provided by this fork:

```bash
git clone https://github.com/ryuk7728/agentring.git
cd agentring/deploy
```

If you are switching an existing AgentRing installation, back up the three
Docker volumes and keep a copy of `tailscale serve status` first. Port 443 cannot
be private Serve and public Funnel at the same time.

## 2. Configure and start the containers

```bash
cp .env.funnel.example .env.funnel
# Edit the hostname, agent name and the two Firebase file settings.
nano .env.funnel
docker compose -f docker-compose.funnel.yml --env-file .env.funnel config
docker compose -f docker-compose.funnel.yml --env-file .env.funnel up -d --build
curl http://127.0.0.1:8096/healthz
```

Set `AGENTRING_FUNNEL_HOST` to the MagicDNS name shown by
`tailscale status --json`, without the trailing dot. Put the Firebase files in
`deploy/secrets/`, then uncomment both `FCM_` settings in `.env.funnel`.

The health check should print `{"ok":true}`. To recover the daemon API key later:

```bash
docker compose -f docker-compose.funnel.yml --env-file .env.funnel \
  exec relay cat /data/api_key
```

The compose project intentionally uses the same `relay-data`, `relay-livekit`,
and `livekit-config` volume names as the other deployment modes when run from
this directory. Back them up before switching an existing installation.

## 3. Publish the two Funnel listeners

The host must already be logged in to Tailscale with MagicDNS, HTTPS, and Funnel
enabled for the node. Run as root where required by your Tailscale installation:

```bash
tailscale funnel --bg --https=443 http://127.0.0.1:8096
tailscale funnel --bg --proxy-protocol=2 --tls-terminated-tcp=10000 \
  tcp://127.0.0.1:10000
tailscale funnel status
```

The second command preserves the public client address with PROXY protocol v2.
`livekit-funnel.yaml` trusts that header only from loopback and Docker's private
bridge range; the published TURN backend remains bound to host loopback.

From a device outside the tailnet, open or curl:

```text
https://your-machine.your-tailnet.ts.net/healthz
```

It should also return `{"ok":true}`.

## 4. Connect the daemon and phone

On the computer where the agent runs:

```bash
agentring init \
  --relay https://your-machine.your-tailnet.ts.net \
  --api-key ak_...
agentring status
agentring pair
```

Install AgentRing on the phone, choose the self-hosted setup, and scan the QR
code. If the phone was paired to an older relay address, unpair it first and pair
again. The pairing token is single-use and expires after ten minutes.

Now turn Tailscale off on the phone and test:

1. Send a message with `agentring msg "hello"`.
2. Make an outbound AI call.
3. Call the agent back from the app.
4. Repeat with the phone locked and on mobile data.

## Security model

Funnel makes the endpoint public, not anonymous. The daemon uses its API key,
each paired phone uses a revocable device JWT, pairing tokens are short-lived and
single-use, and LiveKit issues short-lived room tokens. Keep the API key private,
revoke lost devices, and keep Docker, Tailscale and AgentRing updated.

## Roll back

Turn off only the two Funnel listeners, restore the previous containers, and
restore any prior Serve listener on 443:

```bash
tailscale funnel --https=443 off
tailscale funnel --tls-terminated-tcp=10000 off
```

The exact container and Serve restore commands depend on the deployment that
was backed up before the switch.

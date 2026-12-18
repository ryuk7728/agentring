# Tailscale Funnel (phone without Tailscale)

This deployment keeps AgentRing on your own computer while allowing the Android
app to use ordinary Wi-Fi or mobile data. The host stays connected to Tailscale;
the phone does not need to join the tailnet.

Funnel is public ingress. AgentRing still authenticates the daemon with its API
key and each paired phone with its revocable device JWT. Tailscale terminates
HTTPS for the relay and LiveKit signalling. Call media uses LiveKit's
authenticated TURN/TLS fallback through a second Funnel TCP port.

## Limitations

- Funnel is beta, TCP-only, and has non-configurable bandwidth limits.
- TURN/TLS can have more latency than LiveKit's normal UDP path.
- Funnel permits only public ports 443, 8443, and 10000. This guide uses 443 for
  relay/signalling and 10000 for TURN/TLS.
- A port cannot be both private Tailscale Serve and public Funnel. Move anything
  currently using Serve on 443 before enabling this deployment.

## Configure the containers

```bash
cd deploy
cp .env.funnel.example .env.funnel
# Set AGENTRING_FUNNEL_HOST, agent name, and the two FCM file paths.
docker compose -f docker-compose.funnel.yml --env-file .env.funnel config
docker compose -f docker-compose.funnel.yml --env-file .env.funnel up -d --build
curl http://127.0.0.1:8096/healthz
```

The compose project intentionally uses the same `relay-data`, `relay-livekit`,
and `livekit-config` volume names as the other deployment modes when run from
this directory. Back them up before switching an existing installation.

## Configure Funnel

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

Verify the public health endpoint from a device outside the tailnet, then run
`agentring pair` and pair the app with the new HTTPS relay URL. Test messaging,
outbound calls, inbound calls, lock-screen ringing, and mobile-data audio.

## Roll back

Turn off only the two Funnel listeners, restore the previous containers, and
restore any prior Serve listener on 443:

```bash
tailscale funnel --https=443 off
tailscale funnel --tls-terminated-tcp=10000 off
```

The exact container and Serve restore commands depend on the deployment that
was backed up before the switch.

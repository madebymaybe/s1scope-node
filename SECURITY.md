# Security policy

S1Scope Node is a community beta. Its LAN API uses plain HTTP on port `8765`
on a trusted local network; never expose it to the internet or forward the
port from your router. The relay uses TLS and authenticated device streams,
but payload-level end-to-end encryption is not implemented yet. See the
[user guide](https://madebymaybe.github.io/ola-ha-companion/) and
[FAQ](https://madebymaybe.github.io/ola-ha-companion/faq#privacy-and-safety)
for current limits.

Keep API keys, pairing codes, relay private keys, and release keys private.
Do not paste them into public issues or logs.

## Reporting a vulnerability

Please report security problems privately through GitHub's private vulnerability
reporting:

https://github.com/madebymaybe/s1scope-node/security/advisories/new

Do not open a public issue with exploit details or sensitive data. For
non-security bugs, use the [issue tracker](https://github.com/madebymaybe/s1scope-node/issues).

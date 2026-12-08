# Security Policy

## Reporting Security Issues

We take the security of Cursorly seriously. If you believe you have discovered a vulnerability, please report it responsibly:

1. **Do not open a public issue.**
2. Report the vulnerability privately via **GitHub Security Advisories** (**Security -> Advisories -> Report a vulnerability** on `https://github.com/mhsatgit/Cursorly`) with details, reproduction steps, and potential impact.
3. Allow the maintainers reasonable time to investigate and address the vulnerability before public disclosure.

## Security Scope Note

Cursorly receives touch and keyboard input over HTTP/WebSocket on TCP port `8080` and Bluetooth RFCOMM. It uses UDP port `41234` for discovery. The WebSocket endpoint accepts input from clients that can reach it without application-level authentication. Use trusted private networks, USB tethering links, or paired Bluetooth devices, and keep the host ports off the public internet.

Thank you for helping keep Cursorly safe for everyone!

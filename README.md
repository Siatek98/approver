# Approver

[![CI](https://github.com/Siatek98/approver/actions/workflows/ci.yml/badge.svg)](https://github.com/Siatek98/approver/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[Wersja polska](README.pl.md)

Approver puts a human in the loop for `sudo`. When a process on a Linux machine, such as an AI coding
agent, needs root, a phone shows the exact command. The password is typed on the phone and handed
straight to `sudo`, so the process that asked for root never has to know it.

## Architecture

```mermaid
sequenceDiagram
    participant A as Agent / script
    participant S as sudo -A
    participant K as approver-askpass
    participant D as Approver server
    participant P as Android app
    A->>S: approver-sudo <command>
    S->>K: run SUDO_ASKPASS
    K->>D: Unix socket (0600)
    Note over D: SO_PEERCRED: same uid<br/>parent is root-owned sudo<br/>command read from /proc
    P->>D: long poll over WireGuard, pairing token
    D-->>P: command, directory, retry count
    P->>D: approve + password, or deny
    D-->>K: password or reason
    K-->>S: password on stdout
```

## Features

- The server has no dependencies beyond the Python standard library.
- The command and working directory are read from `/proc`, not supplied by the caller.
- Requests expire after two minutes and can be decided only once.
- A wrong password leads to a new request marked as a retry.
- The Android app (Kotlin, Jetpack Compose) listens in the background, starts after a reboot,
  blocks screenshots with `FLAG_SECURE` and does not store the password.

## Security model

| Layer | Control |
|---|---|
| Local socket | Mode `0600`, peer uid check, parent process must be `sudo` with effective uid 0 |
| Network | Binds to one address; clients outside `APPROVER_NET` get 403 |
| Phone | 256-bit pairing token compared in constant time; 10 bad tokens block an address for 10 minutes |
| Password | Held in memory until delivered; not logged or written to disk by the server |

Transport is plain HTTP and relies on WireGuard for encryption. Do not bind the server to an
untrusted network.

Known limits:

- A program running as the same user can call `sudo -A` with its own askpass helper. It can then receive
  the password once the request is approved. Approve only commands you expect.
- `sudo` caches a successful authentication (`timestamp_timeout`).
- Commands are written to the service journal and cut to 2000 characters. Deny any request
  whose end you cannot see.

## Quick Start

Requires Linux, Python 3.11+, `sudo` and a WireGuard tunnel to the phone.

1. Clone the repository into `~/Projects/approver`, or adjust the path in `approver.service`.
2. Create the configuration:

   ```bash
   mkdir -p ~/.config/approver
   install -m 600 approver.env.example ~/.config/approver/env
   ```

   ```ini
   APPROVER_HOST=10.0.0.1
   APPROVER_PORT=8750
   APPROVER_NET=10.0.0.0/24
   ```

   Without this file the server listens on `127.0.0.1` only.
3. Install the service and commands:

   ```bash
   cp approver.service ~/.config/systemd/user/
   systemctl --user enable --now approver
   ln -s "$PWD/bin/approver-sudo" "$PWD/bin/approver-askpass" ~/.local/bin/
   ```

4. Build the Android app (JDK 17, Android SDK 34, Gradle 8.9). The token is created on first start in
   `~/.config/approver/token`.

   ```bash
   cd android
   cp secrets.properties.example secrets.properties   # set the server address and token
   gradle assembleRelease
   ```

   The address in `secrets.properties` is the only host the app may reach over plain HTTP. The APK contains
   the pairing token: do not publish a build made with your own `secrets.properties`. Release builds are
   signed with the debug key and meant for sideloading.
5. Try it: `approver-sudo id`

## Tests

```bash
pip install pytest ruff
ruff check server tests bin/approver-askpass
pytest
```

## Screenshots

Add to `docs/screenshots/` and link here:

1. `request.png`: a pending request with a harmless command, such as `systemctl restart nginx`.
   The app blocks screenshots, so use a temporary debug build without `FLAG_SECURE`.
2. `notification.png`: the notification.
3. `terminal.png`: `approver-sudo id` waiting in a terminal, with the hostname and username hidden.

## License

[MIT](LICENSE)

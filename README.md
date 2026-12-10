# ServerActivity

A lightweight **Paper** plugin that keeps your Discord channel up to date with two live cards, using a single webhook: no bot to host.

- **Server Activity** card: online or sleeping/offline, list of online players, optional banner image
- **Server Info** card: server IP, version, peak players (today and all-time), TPS and RAM

Built for small servers on hosts that put the server to sleep: when the server stops, the cards turn red/grey and say *Server is sleeping or offline*.

## Features

- Two messages that are **edited in place**: no spam, no duplicates, even after restarts
- Hidden and vanished players are not shown and not counted in the peaks
- Daily peak resets at midnight in your time zone, the all-time peak is saved on disk
- Optional 16:9 banners for the online and offline states
- Automatic retries with backoff and Discord rate-limit handling
- Fast, safe shutdown: both offline cards are sent at the same time, within about 3.5 seconds
- Fully configurable texts, and every part of the info card can be switched off

## Requirements

- Paper 26.3
- Java 25 (required by Paper 26.x)
- A Discord webhook URL

## Installation

1. Download the latest jar from the [Releases](../../releases) page.
2. Put it into your server's `plugins/` folder and start the server.
3. In the **server console** run:
   ```
   /activity load <your-webhook-url>
   ```
4. Optional: show your address in the info card:
   ```
   /activity ip play.example.com
   ```

## Commands

All commands require the `serveractivity.admin` permission (default: OP).

| Command | Description |
|---|---|
| `/activity update` | Force a refresh of both cards |
| `/activity reload` | Reload `config.yml` |
| `/activity ip` | Show the current server IP |
| `/activity ip <address>` | Set the IP shown in the cards (host or IPv4, optional `:port`) |
| `/activity ip clear` | Remove the IP line |
| `/activity load <webhook>` | Save the webhook URL (**console only**, the URL contains a secret token) |
| `/activity clear` | Remove the webhook URL and saved message IDs, pausing updates |

## Permissions

| Permission | Default | Description |
|---|---|---|
| `serveractivity.admin` | OP | Use `/activity` |
| `serveractivity.hide` | nobody | Hide a player from the online list and the peaks |

> If you use a permissions plugin with a wildcard (`*`), an admin may also receive `serveractivity.hide` and disappear from the list. Deny it explicitly, for example with LuckPerms:
> `/lp user <name> permission set serveractivity.hide false`

## Configuration

`plugins/ServerActivity/config.yml`:

```yaml
webhook-url: ""
interval-seconds: 60
heartbeat-seconds: 300   # 0 = off, minimum 60. Also refreshes TPS/RAM in the info card.

# Text of the red card shown when the server stops or goes to sleep
offline-text: "Server is sleeping or offline"
offline-note: "Join the server to wake it up. Status data may be inaccurate."

# Time zone used to reset "Peak today" at midnight, e.g. "Europe/Kyiv" or "UTC".
# Empty = the server's own time zone.
timezone: ""

# Address shown as "Server IP:" (host or IPv4, optional :port).
# Set it with: /activity ip <address>   Leave "" to hide.
server-ip: ""

# Second message under the main card (same webhook, same channel).
info-card:
  enabled: true
  show-version: true
  show-peak: true            # Peak today
  show-all-time-peak: true   # All-time peak
  show-performance: true     # TPS and RAM

# Banner images shown inside the main Discord embed.
# Direct http(s) link to an image (16:9 recommended). Leave "" to disable.
banners:
  online: ""
  offline: ""
```

## Good to know

- **TPS** is the 1-minute average and is refreshed with the heartbeat, so it can lag by a few minutes.
- **RAM** shows the memory used by the Java process, not the whole host.
- A crash, a killed process or a frozen host can't send the "offline" cards. In that case the *Updated* time simply stops refreshing.
- Vanish/unvanish changes are picked up on the next periodic check (`interval-seconds`).
- The server IP is visible to everyone who can see the Discord channel.
- Keep your webhook URL private: anyone who has it can post to your channel.

## Building from source

Requires JDK 25 and Maven:

```
mvn package
```

The jar appears in `target/`.

## Files created by the plugin

In `plugins/ServerActivity/`: `config.yml`, `message-id.txt`, `info-message-id.txt` (IDs of the two Discord messages) and `peak.txt` (peak records).

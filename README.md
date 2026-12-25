# Baritone MCP

A local MCP (Model Context Protocol) server embedded in the Baritone Fabric mod for Minecraft 26.3. It lets an AI agent execute Baritone commands, craft, smelt, equip, eat, place blocks and fight, and read or change gameplay settings while Minecraft is running.

This is a fork of [MelvinMod/baritone-mcp](https://github.com/MelvinMod/baritone-mcp). It adds the player actions, requires a token, and refuses requests from web pages.

The server uses the JDK's built-in HTTP server and Gson. No extra runtime dependencies are required.

## Build

Requirements: Java 25 and an installed Minecraft 26.3 client. The game jars are only used to compile and are not included.

```bash
./gradlew build -PminecraftClasspath=/path/minecraft-client-26.3.jar:/path/other-game-library.jar
```

List the client jar and the libraries it needs, separated like a Java classpath.

The merged mod jar is written to:

```text
build/libs/baritone-fabric-26.3-mcp.jar
```

The build takes the original `libs/baritone-fabric-26.3.jar`, keeps all of its classes, assets, mixins, and the nested nether-pathfinder jar, and adds the MCP classes and a merged `fabric.mod.json`. The mod ID stays `baritone`, so the original Baritone jar must not be present at the same time.

## Install

To install manually, put `baritone-fabric-26.3-mcp.jar` in the instance's `mods` folder and remove any other Baritone jar.

## Configuration

On first launch the mod creates:

```text
<game directory>/config/baritone-mcp.json
```

Default contents:

```json
{
  "enabled": true,
  "host": "127.0.0.1",
  "port": 8080,
  "requestTimeoutSeconds": 30,
  "allowMultiplayerActions": false,
  "token": "<generated on first launch>"
}
```

- `enabled`: set to `false` to disable the server without removing the mod.
- `host`: keep `127.0.0.1` unless remote access is intentionally required.
- `port`: HTTP port.
- `requestTimeoutSeconds`: default maximum wait for the Minecraft main thread.
- `allowMultiplayerActions`: player actions such as `craft` and `attack` only work in single-player unless this is `true`. Many servers ban this kind of automation.
- `token`: secret that clients must send as `Authorization: Bearer <token>`. Keep it private.

The enabled flag, host, and port can be overridden with the system properties `baritone.mcp.enabled`, `baritone.mcp.host`, and `baritone.mcp.port`.

The server starts automatically when the Minecraft client initializes. Look for this line in the game log:

```text
Baritone MCP listening on http://127.0.0.1:8080/mcp
```

## Endpoints

- `POST http://127.0.0.1:8080/mcp`: MCP Streamable HTTP endpoint.
- `GET http://127.0.0.1:8080/sse`: legacy MCP SSE stream.
- `POST http://127.0.0.1:8080/message?sessionId=...`: legacy MCP message endpoint.
- `GET http://127.0.0.1:8080/health`: health and initialization status.

The server speaks JSON-RPC 2.0 and supports `initialize`, `tools/list`, `tools/call`, `ping`, and the usual empty `resources/list` and `prompts/list` responses. Both JSON and SSE responses are supported for Streamable HTTP.

## MCP client example

For clients with native HTTP MCP support:

```json
{
  "mcpServers": {
    "baritone": {
      "type": "http",
      "url": "http://127.0.0.1:8080/mcp",
      "headers": { "Authorization": "Bearer <token>" }
    }
  }
}
```

For clients that only support stdio, bridge through `mcp-remote`:

```json
{
  "mcpServers": {
    "baritone": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "http://127.0.0.1:8080/mcp", "--header", "Authorization: Bearer <token>"]
    }
  }
}
```

Some clients use `"transport": "streamable-http"` or `"transport": "sse"` instead of `"type": "http"`. Use the form your client documents.

## Tools

### `execute_command`

Executes a Baritone command on the Minecraft main thread. The command is passed without the chat prefix.

Examples: `goto 100 64 -200`, `mine diamond_ore`, `farm`, `build`, `follow Steve`, `explore 500`, `stop`.

The Baritone `set`, `settings`, `reset`, `modified`, and `mod` commands are disabled over MCP so the setting policy cannot be bypassed. Use `get_settings` and `set_setting` for the exposed gameplay settings.

### `get_status`

Returns whether the player is in a world, position, health, dimension, whether pathing is active, the current goal, estimated ticks to the goal, the active Baritone process, and a few key settings.

### `get_settings`

Lists the exposed gameplay settings with their current value, type, and a short description where available. Pass `names` to request specific settings.

### `set_setting`

Changes one exposed setting and saves it to Baritone's `settings.txt`.

Examples:

```json
{"name": "allowBreak", "value": false}
{"name": "maxFallHeightNoWater", "value": 3}
{"name": "allowPlace", "value": true}
{"name": "autoTool", "value": false}
```

Lists can be passed as JSON arrays, maps as JSON objects, and vectors as three-element arrays.

### `list_commands`

Returns every Baritone command with its aliases, short description, and help text.

### Player actions

| Tool | What it does |
|---|---|
| `get_inventory` | Items, equipment, durability, food and health |
| `scan` | Nearby mobs, and positions of chosen blocks, with their states if asked |
| `craft` | Crafts an item, using or placing a crafting table when needed |
| `smelt`, `collect_furnace` | Loads a furnace and takes the result |
| `check_container`, `take_from_container`, `put_in_container` | Lists and moves items in chests, barrels and shulker boxes |
| `equip`, `eat` | Wears armor, holds items, eats |
| `break_blocks`, `place_blocks` | Break or place many blocks in reach. They give way when a hostile mob comes close |
| `respawn` | Respawns after dying |
| `break_block` | Breaks one block in reach, sneaking if asked, for servers where that fells a whole tree |
| `read_chat`, `send_chat` | Reads recent chat and says something in public chat. Commands are refused |
| `place_block`, `use_on_block`, `use_item`, `interact_entity` | Right-click actions, including beds, buckets and portals |
| `attack` | Hunts one type of mob and stops at low health |
| `set_guard` | Fights hostile mobs in reach and eats when hungry while other work runs |
| `wait` | Waits for Baritone to finish, or returns early if health drops |

`attack` and the guard never target players, tamed animals or named mobs. The Baritone `stop` command also stops a running action. The guard cannot prevent every death: it does not handle lava, falls or ranged attackers.

## Setting policy

Only gameplay-behavior settings are exposed. The allowlist is explicit and a denylist rejects visual, camera, chat, rendering, and anti-cheat settings. The Baritone commands that read or change settings directly are blocked so the policy cannot be bypassed through `execute_command`.

Excluded settings include `smoothLook`, `freeLook`, `legitMine`, `antiCheatCompatibility`, `renderGoal`, `renderPath`, `chatControl`, path and goal rendering colors, selection rendering, notifications, and chat prefixes. Attempting to read or set anything outside the allowlist returns an error.

## Security

The server binds to `127.0.0.1` by default. Every endpoint except `/health` requires the token. Requests that carry an `Origin` header or an unknown `Host` are refused, so web pages cannot control the game. Traffic is not encrypted, so do not bind the server to a public interface.

## Project layout

- `src/main/java/baritonemcp/`: MCP server, JSON-RPC handling, tool definitions, setting policy, and the reflection bridge to Baritone and Minecraft.
- `src/main/resources/fabric.mod.json`: merged mod metadata with the client entrypoint.
- `libs/baritone-fabric-26.3.jar`: original Baritone jar used as the merge base.
- `libs/fabric-loader-0.20.1.jar`, `libs/gson-2.14.0.jar`: compile-only dependencies.
- `baritone/`: original decompiled sources, kept for reference.

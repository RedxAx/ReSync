<!-- Shot: resync-hero -->

# ReSync

**A visual game engine for servers. Design gameplay, content, and worlds in Studio, then watch them run live on your server.**

[Download](https://restudiomc.net/resync/download) · [Docs](https://restudiomc.net/docs/resync/index) · [Discord](https://discord.restudiomc.net) · [restudiomc.net](https://restudiomc.net/resync)

ReSync runs on your Paper or Purpur server and turns server features into things you design, not config files you hand edit. You build in ReSync Studio, which lives inside [Remotely](https://restudiomc.net/remotely) on desktop, in Minecraft, and in the browser. Save, and the change is live on your server.

## Build Behavior Visually

- **Flows**: Connect events to actions and pass values between nodes. Search for nodes, or drop a wire on empty space to see only the nodes that fit.
- **Functions And Commands**: Build typed, reusable functions and your own commands, then call them from anywhere.
- **Custom Events**: Define your own events and fire them from any flow.
- **Variables**: Keep values per flow, player, entity, server, or whole network, with values that persist.
- **Timers And Schedules**: Run work after a delay, at a date, on repeat, or on a cron schedule, with clear rules for overlaps, failures, missed runs, and offline players.
- **Step Debugger**: Set breakpoints on a live server, pause a run, and step through it node by node.

<!-- Shot: resync-debugger -->

## Design Content

- **Items, Armor, Blocks, And Projectiles**: Pick an appearance, add components, and connect events to behavior. Content built on vanilla needs no mod on the player side. Custom models need a matching resource pack.
- **Component Builders**: Save a set of item components as a template and apply it from a flow.
- **Menus**: Lay out inventory menus and decide what each slot does.
- **Recipes And Loot Tables**: Build recipes and weighted loot, including vault loot.
- **NPCs And Trades**: Player-style NPCs with skins, equipment, live previews, dialogs, and trade offers.
- **Dialogs And Advancements**: Interactive dialogs with text, inputs, and buttons, and full advancement trees.
- **Holograms**: Interactive, animated holograms with pages, styling, and click actions. Players need no mod.
- **Nametags**: Reusable nametag styles for your players.
- **Chat, Scoreboards, And The Player List**: Style chat, scoreboard lines, the tab list, and reusable text with previews.
- **Server List And Message Rules**: Design your server list entry and rewrite or react to chat messages.
- **Your Own Assets**: Server pack textures, Nexo items, and font glyphs show up in Studio pickers and previews.

<!-- Shot: resync-hologram -->

<!-- Shot: resync-npc -->

<!-- Shot: resync-menu -->

## Shape Worlds

- **World Management**: Manage worlds, spawns, rules, access, and portals.
- **Visual World Generation**: Build terrain and biomes as a node graph and preview the result in Studio.
- **Datapack Export**: Turn a world generation project into a vanilla datapack.
- **Structures**: Save structures and place them in generated worlds.

<!-- Shot: resync-worldgen -->

## Run A Network

The same ReSync file also runs on a Velocity proxy. Connect your servers to it to route players, share variables and events across the network, move players between servers with recovery if a transfer is interrupted, and keep resources and player state in sync. Studio can reach every backend server through the proxy.

<!-- Shot: network -->

## Build It Together With ReCollab

Edit the same flow, designer, or hologram with your team. ReCollab shows who is there, their cursors and selections, and every change as it lands. Chat without leaving Studio. If two people change the same thing, you choose what to keep, and dropped sessions pick back up on their own.

<!-- Shot: recollab-studio -->

## Safe By Design

Studio checks your work before it saves and tells you what to fix. Flows compile into fast, cached plans on the server. Saves are durable, and your data upgrades on its own when ReSync updates.

## Works With

PlaceholderAPI, Vault, LuckPerms, ProtocolLib, and Nexo, when they are installed.

## Get Started

1. [Download ReSync](https://restudiomc.net/resync/download) and put the file in your server's `plugins` folder. For a network, put the same file on your Velocity proxy too.
2. Get [Remotely](https://restudiomc.net/remotely/download) and [connect your server](https://restudiomc.net/docs/resync/getting-started/first-connection).
3. Open ReSync Studio from Remotely, or press Alt+G in game with the Remotely mod.
4. Follow the [Studio guide](https://restudiomc.net/docs/remotely/studio/index) to build your first flow.

## Requirements

- A Paper or Purpur server running on Java 21 or newer.
- Remotely to open ReSync Studio.
- Optional: a Velocity proxy for networks.

Questions, ideas, and bugs are welcome in the [ReStudio Discord](https://discord.restudiomc.net).

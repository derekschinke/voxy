# Voxy for Minecraft 26.4

Voxy keeps terrain visible beyond Minecraft’s render distance. As you explore,
it saves simplified versions of chunks at several levels of detail. You can
still see a mountain after Minecraft unloads its chunks.

This unofficial fork of [MCRcortex’s Voxy](https://github.com/MCRcortex/voxy)
combines OpenGL and Vulkan in one Fabric mod for Minecraft 26.4. It includes
optional Iris shader support and native libraries for Apple silicon.

The [26.4 parity report](docs/parity/README.md) lists tested builds, known rendering differences and remaining hardware checks.

## What this fork changes

- **Graphics settings** in Minecraft determine which renderer Voxy uses.
  On Vulkan, Voxy shares Minecraft’s graphics device. On Macs running
  OpenGL 4.1, Voxy builds terrain meshes on the CPU.
- **Distant terrain** retains more detail near the edge of loaded chunks. The
  renderers adjust foliage, water and lighting to make the transition less
  visible as you move.
- **Iris shaders** can apply a compatible pack’s lighting and shadows to distant
  terrain. Voxy also builds shadows from terrain it has saved, so a ridge beyond
  Minecraft’s render distance can shade a distant valley.
- **Nether and End fog** have separate distance controls. Each accepts 1 to 128
  chunks or **Vanilla** to follow Minecraft’s settings.

## Settings recovery

Sodium resets Voxy controls to the values captured when it built the menu.
On startup, Voxy moves a malformed ordinary `voxy-config.json` to a unique
`voxy-invalid-*.bak` before writing fresh defaults. To keep a malformed file
in place and use factory reset targets, launch with `-Dvoxy.upstreamConfig=false`.
Per-world storage configuration errors always leave the file untouched.

## Multiplayer terrain caches

Voxy keeps each dimension in its own folder. Ordinary servers keep their existing
folders under `.voxy/saves`. Realms use the Realm ID and the active world slot
or minigame. Voxy leaves old shared `realms` and `UNKNOWN` data in place because
those folders can contain terrain from several worlds.

If a proxy switches between worlds on the same address with the same dimension
names, Voxy cannot tell them apart automatically. With Minecraft closed, set
`"worldId": "survival"` in the server’s `config.json` and choose a different
value before joining another world. Changing this value selects a separate cache.

If you use two saved server entries with the same address, you can assign each
one a cache by adding the following field to that server’s existing configuration.

```json
"worldIdsByServerName": {"My Survival": "survival", "My Creative": "creative"}
```

Names match the multiplayer list exactly. When the map is nonempty, Voxy
leaves the cache closed for unlisted entries. Each mapping takes precedence
over `worldId` and `biomeSeed`. Change its value after a world reset. The map
cannot detect an in-session proxy switch that keeps the same server name and
dimension. Invalid storage configurations now leave the original file untouched.
Correct the file and reconnect.

To reuse a cache from before 26.4, leave `worldId` unset and set `biomeSeed`
to the old **obfuscated** biome seed if you know it. The server no longer sends
this number at login. Keep a backup and leave both fields unset if you cannot
confirm which world owns an older cache.

A server that supplies a stable identity in its configuration report can
rotate the cache automatically. Set `"worldIdReportKey": "server:world"`
using the operator’s actual key. Missing or invalid values leave storage
closed. [World reset checks](docs/parity/multiplayer-checks.md) describe
the required signal and the limits of vanilla 26.4.

For a new cache using the upstream 26.4 dimension and level folders, add
`"upstreamWorldPaths": true` to the per-world `config.json` while disconnected.
This also changes the section key format. The default keeps earlier hashed
folders and their format. No existing database is converted by this switch.
An explicit alias, legacy seed or server report continues to select its own
cache. Custom storage paths and Redis prefixes must include
`{world_identifier}` in the new mode. The separate `{world_dimension}` and
`{world_key}` tokens are available in either mode. Back up existing data
before changing storage paths.

## Pregenerate terrain with Chunky

In singleplayer, enable Voxy and terrain ingestion before running a Chunky
generation task. Voxy receives completed chunks from the integrated server,
including chunks beyond your render distance. Allow Voxy’s ingestion queue to
finish before leaving the world. A remote client cannot access another server’s
generation tasks. Chunky is optional.

## Build and install

Use Java Development Kit (JDK) 25. The [build configuration](gradle.properties)
targets Minecraft 26.4 with Fabric Loader 0.20.1, Fabric API 0.169.3+26.4
and Sodium 0.9.4. The build uses Iris 1.12.4. If you install Iris,
[Voxy requires version 1.12.3 or later](src/main/resources/fabric.mod.json).

1. **Build the mod** from the root of this repository with `./gradlew build`
   on macOS or Linux, or `.\gradlew.bat build` in Windows PowerShell.
2. **Set up Minecraft** with Fabric Loader. Put the Minecraft 26.4 versions
   of Fabric API and Sodium in your instance’s `mods` folder. Add Iris if you
   want to use shader packs.
3. **Install Voxy** by copying the JAR from `build/libs/` into the same folder.
   Its name starts with `voxy-0.2.21-beta`. Keep only one copy of Voxy in `mods`.

## Configure distant terrain

In **Options > Video Settings > General > Graphics API**, choose **Prefer Vulkan**
or **Prefer OpenGL**. Select **Apply** and restart Minecraft.

Under **Voxy > Rendering**, set **Render distance** higher than Minecraft’s
render distance. In a new world, explore first so Voxy has terrain to draw.

To change **Nether fog distance** or **End fog distance**,
select **Fog only** or **Fog and fade**. Choose **Vanilla** on either slider to
restore the game’s fog distance for that dimension.

The [Iris integration](docs/VULKAN_PORT.md#iris-on-vulkan-and-mac-opengl-41)
reads the pack’s Voxy configuration on Vulkan and Mac OpenGL 4.1.
The pack supplies the terrain and water shaders and chooses the output buffers.
Packs without Voxy support use Voxy’s own lighting. The graphics driver
must also support the features that Iris and the pack request.

## Import terrain from Distant Horizons

Voxy reads full-detail terrain from [Distant Horizons database formats 1, 2
and 3](https://gitlab.com/distant-horizons-team/distant-horizons-core/-/raw/main/core/src/main/java/com/seibel/distanthorizons/core/sql/dto/FullDataSourceV2DTO.java) with XZ or Zstandard compression.

1. Close Minecraft and copy the dimension’s `DistantHorizons.sqlite` file to
   your Minecraft instance folder.
2. Open the matching world and dimension with Voxy enabled. The import can
   replace terrain in Voxy’s cache at the same coordinates.
3. Run `/voxy import distant_horizons DistantHorizons.sqlite` in chat.
   Voxy opens the database read-only. The game log reports how many chunks
   Voxy wrote and how many sections failed. Voxy merges partial chunks column by column.
   Missing columns retain the existing terrain. Imported columns replace the
   terrain at those positions.

## Credits

[MCRcortex and the Voxy contributors](https://github.com/MCRcortex/voxy)
created the original mod. This fork combines work from two lines of Vulkan
development with the OpenGL renderer.

- **[Flomaster7/vulxy](https://github.com/Flomaster7/vulxy)** added
  [Vulkan drawing inside Minecraft’s render passes](https://github.com/derekschinke/voxy/commit/1f36834294515ff1bcaa23da9ed5096b169aaacf)
  and shader compilation for Vulkan.
- **[cochcoder’s Vulkan and Mac port](https://github.com/MCRcortex/voxy/pull/614)**
  provided the starting point for [vistaero/Voxyrium](https://github.com/vistaero/Voxyrium).
  Voxyrium contributed the Vulkan renderer, model processing, buffers and shaders.
- **[PandaRouxGK/vulxy](https://github.com/PandaRouxGK/vulxy)** built on
  Flomaster7’s fork, integrated Voxyrium’s renderer and ported it to Minecraft
  26.4. That [Vulkan port](docs/VULKAN_PORT.md#provenance--license) forms the
  base of this branch.
- **[Derek Schinke](https://github.com/derekschinke/voxy/commit/f8a33ac323e4dcdf35e90ed5212ae08ab6127c22)**
  combined the OpenGL and Vulkan ports, added the Mac OpenGL 4.1 renderer
  and adapted Iris lighting, shadows and fog for both renderers.

## License

Copyright 2025 MCRcortex. All rights reserved. Do not redistribute.
See [LICENSE.md](LICENSE.md) for the full terms.

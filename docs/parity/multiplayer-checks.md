# Multiplayer cache checks

The [Fabric client fixture](../../tools/MultiplayerCompatibility.java) passed on packaged candidate `a0d0e20d`. It repeated the [previous run](../../../closure/multiplayer/pass05/sessions.log) on `f5b5abcd`. The [session log](../../../closure/multiplayer/a0d0e20d-long/sessions.log) records 23 loopback logins, five respawns and 21 completed instance shutdowns. Two intentionally unmapped proxy entries stopped before opening storage. The runner requires exactly those two error reports and checks the count of RocksDB databases. The [input hashes](../../../closure/multiplayer/a0d0e20d-long/mods.sha256) identify the candidate, Fabric API and Sodium JARs.

The [first attempt](../../../closure/multiplayer/a0d0e20d/sessions.log) and [retry](../../../closure/multiplayer/a0d0e20d-retry/sessions.log) hit five-second loopback connection timeouts under [high host load](../../../closure/multiplayer/host-check.log). After [independent socket checks](../../../closure/multiplayer/loopback-check.log) succeeded, the fixture completed with a 30-second socket allowance, a larger listen backlog and direct loopback connections. The game and mod JARs were unchanged.

The test sent 26.4 login and respawn payloads and encoded chunk sections over TCP on two ephemeral ports bound to `127.0.0.1`. It wrote 11 distinct terrain markers to the same coordinates under different identities. On 15 read visits it checked all 61,440 block and light samples and all four parent levels per visit. One visit returned to the Overworld within a session. The other 14 followed a disconnect and database reopen.

| Cases | Result |
| --- | --- |
| in12, in14 | The transformed login callback preserved an active instance on duplicate delivery. The Overworld, Nether and End retained separate markers through disconnect, reconnect and respawn in a different order. |
| in17 | A closed test database placed under the 26.3 folder for biome seed 123456789 reopened only with that seed configured. Restoring the default reopened a separate marker. The [storage comparison](storage-checks.md) covers the separate test of database files written by 26.3. |
| in18, in19 | Renaming a saved entry retained its cache. Two ports on one IP stayed separate. A missing server entry without an alias map used the socket address. |
| in12, in17, in18 | Two saved names at one address selected different configured worlds. Changing one ID selected fresh terrain. Restoring the previous ID restored its marker. An unmapped name and a missing entry both failed closed despite a fallback ID. |
| in20 | Vanilla Realms metadata and the transformed `toServerData` callback kept two slots and one minigame separate, and recovered each cache on a different port. |

## World resets at the same server address, in15

In Minecraft 26.4, `ClientboundLoginPacket` and `ClientboundRespawnPacket` carry a `CommonPlayerSpawnInfo` with a dimension key, dimension type, game modes, flat-world flag, last death location, portal cooldown and sea level. None of these records or `ClientLevel.ClientLevelData` carries the old biome seed or a persistent world UUID. In the local 26.4 bytecode the seed passed to the biome resolver belongs to `ServerLevel`. The vanilla login handshake uses the same literal server ID for different worlds. Dimension names, server branding, changing game time and observed terrain cannot reliably distinguish a reset.

**For a server that supplies its own stable world ID**, edit the existing per-server `config.json` under `.voxy/saves` while disconnected. Add `"worldIdReportKey": "server:world"` alongside its current fields. Use the actual key agreed with the server operator. The server or proxy must include that exact entry in its 26.4 `ClientboundCustomReportDetailsPacket` during configuration, before login. For example, the value might be `season1`, then `season2` after a reset. Keep it stable across restarts. This optional source uses a public report field, so avoid secrets. Stock servers supply no such world identifier.

The [login hook](../../src/main/java/me/cortex/voxy/client/mixin/minecraft/session/MixinClientPacketListener.java) captures the report before opening storage. Later updates cannot redirect an active session. Report keys and IDs must each have 1 to 64 ASCII characters. They start with a letter, digit or underscore and may also contain a colon, period or hyphen afterward. If a configured report key or value is missing or invalid, the cache stays closed. Removing the option restores the previous selection. No remote value becomes a file path or literal error message.

The [selection code](../../src/main/java/me/cortex/voxy/client/ServerCachePath.java) separates the server directory, chosen local alias or legacy seed, report key and value. Each reported world has a separate `r-` directory per dimension. The prefix cannot match a legacy hexadecimal directory. This mode requires the storage template to retain `{world_identifier}`, as the default does. Flashback records the scope digest so playback can choose the original cache without a live report. Reusing a server ID deliberately selects the earlier cache. The server controls identity within its own configured namespace.

**For a server without a stable signal**, leave `worldIdReportKey` unset. Add `"worldId": "season1"` to the per-server configuration and choose a new value after each reset. If using `worldIdsByServerName`, change the corresponding saved entry instead. Restoring an old value selects its earlier cache. A proxy switch with no new login and no new identity remains undetectable.

## Reproduction

The expanded fixture keeps the original 23 sessions and adds 17 visits for world identity. It sends the report packet through its actual 26.4 codec on the loopback socket and calls the vanilla report handler on the test listener before the login callback. It checks manual rotation, changing and restoring IDs on a shared address, a second server advertising the same ID, two dimensions, a renamed listing, late updates and missing, malformed or oversized values. The expected totals are 40 logins, seven respawns, 17 independent caches and 94,208 reopened voxel checks. Two unmapped entries and five missing or invalid reports must leave storage closed.

Use Java 25 with the 26.4 runtime kit, a package built from the updated source and a new output directory. The earlier run used Fabric Loader 0.20.1, Fabric API 0.169.4+26.4.1 and Sodium 0.9.4+mc26.4. From the source checkout run

```sh
python3 -B tools/check-multiplayer.py ../../runtime \
  "$JAR" \
  ../../../../vulkanium/testdriver/run/iris-124/mods \
  ../closure/multiplayer/recheck
```

The [runner](../../tools/check-multiplayer.py) initializes Fabric's client class loader and mixins. It supplies minimal client, listener and level objects and invokes the transformed login, world identity and disconnect callbacks directly. The candidate creates and closes its normal client instances and storage. The fixture supplies lighting and Realm metadata locally. It skips the vanilla connection handshake, authenticated login, rendering and external services. No dedicated server ran and no terms were accepted.

A live Realm, an actual proxy and a dedicated client-server session still require separate verification. No automatic reset is possible if the server presents exactly the same identity before and after a reset.

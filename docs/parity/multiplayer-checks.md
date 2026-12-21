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

## Reproduction

Use Java 25 with the 26.4 runtime kit and a new output directory. This run used Fabric Loader 0.20.1, Fabric API 0.169.4+26.4.1 and Sodium 0.9.4+mc26.4. From the source checkout run

```sh
python3 -B tools/check-multiplayer.py ../../runtime \
  ../closure/combined/voxy-26.4-a0d0e20d.jar \
  ../../../../vulkanium/testdriver/run/iris-124/mods \
  ../closure/multiplayer/recheck
```

The [runner](../../tools/check-multiplayer.py) initializes Fabric's client class loader and mixins. It supplies minimal client, listener and level objects and invokes the transformed login, world identity and disconnect callbacks directly. The candidate creates and closes its normal client instances and storage. The fixture supplies lighting and Realm metadata locally. It skips the vanilla connection handshake, authenticated login, rendering and external services. No dedicated server ran and no terms were accepted.

A live Realm, an actual proxy and a dedicated client-server session still require separate verification. A remote reset that preserves both address and world identity has no signal in these 26.4 packets. The test demonstrates recovery by changing the configured world ID.

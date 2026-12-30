# Windows settings, commands and storage

These checks use generated worlds only. The Windows client runs on Temurin JDK 25. The 26.3 reference is `1db539c05e86e9d655f4ba4af1a349ef239c938f`. Upstream 26.4 `62d5ef5d1c7b9120595c85d3d42fbd846db37a1b` supplies additional source requirements. Its integrated client did not compile, so it supplies no paired runtime observations.

## Packaged results

The [manifest](windows-storage-results.json) records candidate `a2ae41305b4d13758f085905b7323b201fac8b66`, SHA-256 `4075a6d25dff17e86188563f029218032febd061af247cd81a3573e2d762fbfb`. Both clients logged the NVIDIA GeForce RTX 5090 as their graphics device. This is functional evidence for the listed fixtures. The two runs used different layout settings and cannot establish comparative performance.

| Fixture | Observed result |
| --- | --- |
| 26.3 storage writer, 26.4 migration and second reopen | Three identical logical images of 90,810,216 bytes. Each contains 300 generated sections across RocksDB and LMDB with 9,830,400 voxels, 166 states and four biomes. |
| 26.3 region comparison | After migration, zero state, light or biome mismatches in the comparison below. Original and copied region hashes stayed unchanged. |
| OpenGL title screen, Iris absent | Both reset modes matched all eleven bindings. Nine opening values differed from factory settings. |
| OpenGL live commands, legacy cache | 18 dispatcher calls, 607 occupied sections on reopen, 1,367 chunks from the open world and three orderly instance shutdowns. |
| Vulkan live commands, upstream dimension/key cache | 18 dispatcher calls, 607 occupied sections on reopen, 1,097 chunks from the open world and three orderly instance shutdowns. |
| Both command runs | World, raw, Bobby directory, default ZIP and explicit ZIP each imported the same 380 chunks. A sparse DH fixture wrote one chunk and kept the SQLite input unchanged. Both runs rejected an overlapping job, cancelled a job, reloaded during another job, ran top-level mask verification and reopened storage. The Bobby check uses a directory fixture without the optional mod. |
| Loopback multiplayer | 40 logins, seven respawns, 17 writes and 94,208 reopened voxels. Two missing aliases and five absent or invalid reports left the cache closed. |
| Redis 8.0.5 | 768 sections and 1,536 reads per server, with and without authentication. Both instances shut down. |

Raw Windows evidence lives outside Git under the workspace’s `storage-check/{run4,menu3,multi3,rd2}` and `runs/storage-{3,4}/commands`. The command tests use isolated offline clients. Unauthenticated Minecraft services can log HTTP 401 responses. No authenticated multiplayer or Realms test is inferred.

## Findings

- **co02 and co03** — The port uses the settings present when Sodium builds each option. The previous factory target remains available with `-Dvoxy.upstreamConfig=false`. The default now matches the upstream malformed settings reset for regular files while keeping a unique byte-for-byte backup. The opt-out leaves malformed settings untouched. The six invalid inputs and 256 settings round trips cover ordinary temporary files. Windows ACL denial, symbolic links and concurrent player edits remain separate. Per-world storage validation always fails closed.
- **in13 to in21** — An explicit `upstreamWorldPaths` flag in the per-world configuration selects the new dimension/key directories and 12-bit section key encoding. The port keeps existing caches in the original format by default. A manually assigned name, saved seed or server report takes precedence. The two-argument constructor and JSON lacking a seed select the 26.4 API. Seeded-zero and seedless identities are distinct. Templates can use `{world_dimension}` and `{world_key}`. Device names and path components unsafe on Windows are escaped. The upstream short-name mapping can alias different modded identifiers, so preserve separate backups for custom dimensions.
- **in15** — Neither current upstream nor the port receives the 26.3 login seed. [The report mechanism](multiplayer-checks.md) works when an operator supplies an identifier before login. It cannot distinguish two worlds with identical observable state. The loopback test uses Minecraft packet codecs with a Fabric client listener, simulated Realms metadata and local sockets. It does not exercise authenticated Realms, an external proxy or a deployed server.
- **co18 to co28, da49 to da54** — The importer handles native `NOISE_BIOMES` and signed section Y values from −4096 to 4095. Applying the upstream status rule indiscriminately to 26.3 upgrades admitted 480 unfinished chunks in a 3,481-chunk fixture. Checking the upgrade target restored the expected 1,369 finished chunks and excluded 2,112 unfinished ones. One comparison covers block and light values on 134,578,176 voxels and biomes on 48,851,917 occupied voxels after reopening RocksDB. It does not compare regenerated biome colors.
- **Live import** — `07bafcd0` rejected one final allocation per open region in the generated world. Minecraft can delay sector padding until close. `91903451` accepts complete trailing payloads and rejects eight truncated lengths in the reader regression. Live tests enable the renderer with ingestion disabled, then check that imported terrain survives reload. The imported current-world count can vary because the integrated server continues generating and saving chunks. The frozen 26.3 fixture supplies the independent count oracle.

## Reproduction

Run PowerShell from the port with JDK 25 in `JAVA_HOME` and on `PATH`. The scripts use Python 3.11 or later. Generate the sibling `voxy-cp.txt` and `reference-cp.txt` via `gradlew.bat -I tools/windows/classpath.gradle writeCp` in each repository using the same init script. Use a freshly completed bare OpenGL candidate route and a 26.3 reference route from [run.py](../../tools/windows/run.py). The candidate route needs a generated save with a default Voxy storage configuration. Provide clean output paths on each run. Set `$candidate` and `$reference` to the absolute packaged JAR paths after both builds finish.

```powershell
$route = "../runs/gl2"
$regions = "../runs/ref1/saves/Parity/dimensions/minecraft/overworld/region"
$out = "../storage-check"
python -B tools/windows/storage.py "$out/paired" $reference $candidate --regions $regions
python -B tools/windows/menu.py $route $candidate "$out/menu"
python -B tools/windows/menu.py $route $candidate "$out/gl" --commands $regions
python -B tools/windows/menu.py $route $candidate "$out/vk" --commands $regions --backend vulkan --dimension-paths
python -B tools/check-multiplayer.py $route $candidate "$route/mods" "$out/sessions"
```

For Redis, the client is Windows Java. Ubuntu WSL supplies only the disposable Redis server. The test used Ubuntu 26.04 amd64 and Redis 8.0.5. Extract the packages locally without installing a service.

```powershell
New-Item -ItemType Directory "$out/redis-ubuntu"
Push-Location "$out/redis-ubuntu"
wsl.exe -d Ubuntu --exec apt-get download redis-server redis-tools libjemalloc2 liblzf1
Get-ChildItem *.deb | ForEach-Object { wsl.exe -d Ubuntu --exec dpkg-deb --extract $_.Name root }
Pop-Location
python -B tools/windows/redis.py "$out/redis-ubuntu/root" $candidate "$out/redis"
```

Each server binds to loopback on its own ephemeral port and exits when the test closes its control pipe. Persistence is disabled. These checks cover binary sections, prefix isolation, authentication, reconnects, level enumeration, deletion and bounds. Redis durability under pressure and deployed network behavior remain open.

# Minecraft 26.4 parity work

Local branch `parity/26.4-dfcd3742` starts at the fork tip `dfcd3742`. GitHub returned `1db539c0` for upstream dev and `dfcd3742` for the fork on December 21, 2026. The upstream tip is an ancestor with zero missing commits. Existing sibling checkouts remain untouched. Their local diffs include earlier compositing, water and atlas experiments. See `../../../verification-26.4/parity-implementation/other-worktrees.txt` for the comparison.

## Evidence model

The register preserves all original IDs and source references. Read each case with its parent assessment. The upstream column is the intended reference. Baseline behavior and the original evidence remain immutable. The change history records scoped corrections and associated tests. Case status applies to the named backend and Iris configuration. An untested renderer remains open even if a standalone algorithm passed. The three Iris states are absent, installed with shaders off and active. Hardware-independent tests are recorded once on the parent. Additional findings use IDs starting with x.

The external evidence directory is `../verification-26.4/parity-implementation` relative to the Git root. Original audit assets are in `../verification-26.4/upstream-dfcd3742`. The supplied wrapper reads pinned Git objects. It always tests the original fork. Use `tools/offline-26.4.py` to test a candidate from a fresh checkout of a specific local commit.

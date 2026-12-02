# Copper Golem Sort

**English** | [简体中文](README.zh-CN.md) | [![Release](https://img.shields.io/github/v/release/rayadesune/copper-golem-sort)](https://github.com/rayadesune/copper-golem-sort/releases)

A Paper plugin that gives Copper Golems a **persistent memory** of what each chest holds, lets them **share it with each other**, deposits items **by category** instead of by exact type, and **tidies the chest** afterwards.

> **Two platforms, one repository.** The root is the Paper plugin. [`neoforge/`](neoforge) is the NeoForge 26.3 port of the same feature set — it needs mixins because NeoForge has no `ItemTransportingEntity*` events. Each side builds independently: `./gradlew build` at the root (Paper), `cd neoforge && ./gradlew build` (mod). See [`neoforge/README.md`](neoforge/README.md) for what differs.

> **Independently maintained.** This started as a fork of [Craftekture/Copper-Golem-Patch](https://github.com/Craftekture/Copper-Golem-Patch) 0.2.0 (MIT). Upstream has not been touched since 2026-08-04, so this repository is the active line: fixes, features and new-version support all land here. Original design by Craftekture; see [CHANGELOG.md](CHANGELOG.md) for everything added since.

![Copper Golem Sort](Images/copper-golem-sort.png)

## The problem

In vanilla, a copper golem re-evaluates every chest on every pass: it walks over, examines it for ~3 s, and leaves if the contents don't match. It learns nothing. Worse, if it picks up an item no chest will accept, it holds onto it indefinitely and the whole sorting operation stalls.

## What the plugin does

| Mechanism | Effect |
|---|---|
| **Per-golem memory** | Each golem remembers what it saw in each chest, persisted in its PDC (survives restarts). |
| **Gossip** | Two golems passing each other exchange memories — a golem knows about chests it never visited. |
| **Informed skipping** | A chest known not to match is rejected without the walk and the examine. |
| **Same-category deposits** | A chest holding any wool colour accepts any other wool colour, a chest of oak planks accepts spruce — one destination chest per *category* instead of one per item type. 76 groups cover 986 items out of the box. |
| **Post-deposit tidying** | 2 s after a deposit the chest is compacted: partial stacks of the same item merged into full ones, then stacks ordered by category. Chests you have open are skipped. |
| **Bounded stall breaker** | An item nothing accepts is carried back to a copper chest and put down there — the ordinary delivery trip, watching included. The chest it came from is tried first; if that one is full or unreachable the golem walks on to the next copper chest. Soft deadline 30 s, hard cap 120 s; only when no copper chest can take the load is it parked on the spot. |
| **Pickup list** | Each golem keeps one ordered list of *(item, chest)* pairs and serves the first entry it can reach. A stack that comes back unplaced moves to the end — there is no timer, the rotation is the schedule: when everything ahead of it has been served it is back at the front and gets its second try. New items go to the front, because an item just put into a chest is far more likely to have a home than one that has already been carried around. Golems that pass each other merge their lists, so one storage room converges on a single queue while another base keeps its own. Vanilla's first-non-empty-slot rule never applies, and the chest is never rewritten. |
| **Carry goes back where it came from** | The walk back starts at the copper chest the stack was taken from, not the nearest one — otherwise one chest silently collects everything the others could not deliver, and a stack that appears in a chest the golem never walked to reads as a teleport. |

![Memory](Images/MEMORY.png)
![Gossip](Images/GOSSIP.png)

## Compatibility

| Minecraft | Java required | Status |
|---|---|---|
| 26.3 | 25 | ✅ (verified on a live 26.3 server) |

Support is **26.3 and newer only** as of 0.6.0. The floor moved because same-category deposits need `ItemTransportingEntitySortEvent`, the event that actually decides whether a held item belongs in a container; it was added in 26.3 ([PaperMC/Paper#13811](https://github.com/PaperMC/Paper/pull/13811)). Before it, a plugin could only nudge the golem's choice of container, which produced golems that walked over with a wooden stair, failed to insert, and walked back.

The jar is compiled against the 26.3 API and emits Java 25 bytecode. Every commit is recompiled and tested against the supported version ([CI](../../actions)).

Requires **Paper** — the plugin depends on `ItemTransportingEntitySortEvent` / `ItemTransportingEntityValidateTargetEvent`, Paper APIs, so Spigot and Bukkit will not work. Not Folia-compatible.

## Installation

1. Grab `copper-golem-sort-x.y.z.jar` from the [releases](../../releases).
2. Drop it into `plugins/`.
3. Restart the server. `plugins/CopperGolemSort/config.yml` is generated with defaults that work as-is.

## Commands

`/cgp` — permission `coppergolemsort.admin` (op by default).

| Subcommand | Effect |
|---|---|
| `/cgp reload` | Reloads `config.yml` at runtime. |
| `/cgp info` | Memory state of the nearest golem (within 10 blocks): known chests, age, unplaceable items. |
| `/cgp toggle` | Flips `enabled` and saves. |
| `/cgp tidy [radius]` | Merges and re-sorts every container within `radius` blocks (default 32, max 64). Loaded chunks only, spread over ticks, open containers skipped. |

## Configuration

Every setting is documented inline in [config.yml](src/main/resources/config.yml). The main ones:

| Key | Default | Purpose |
|---|---|---|
| `enabled` | `true` | Kill switch: `false` restores vanilla behaviour without uninstalling. |
| `gossip.enabled` | `true` | Memory sharing between golems. |
| `gossip.radius` | `12.0` | Max distance (blocks) for an exchange. |
| `gossip.interval-ticks` | `30` | Check frequency (20 ticks = 1 s). |
| `memory.max-entries-per-golem` | `32` | Chests remembered per golem. |
| `memory.entry-ttl-seconds` | `1800` | Forget a chest that is never revisited. |
| `similar-items.enabled` | `true` | Same-category deposits. `groups` holds the categories; a chest accepts an item from the same group as what it already stores. |
| `similar-items.require-empty-slot` | `true` | Only deposit into a chest that still has a free slot — two different items cannot stack, so a full chest would mean a wasted trip. |
| `tidy.enabled` | `true` | Post-deposit compaction. `merge` folds partial stacks together, `sort` orders by category. |
| `tidy.delay-ticks` | `40` | Wait before tidying, so vanilla's own insertion finishes first. |
| `tidy.skip-viewed` | `true` | Skip chests a player has open. **Do not set this to `false`** — it races with dragging items around. |
| `give-up.fallback-to-any-container` | `true` | When no copper chest can take the item back, try nearby chests and barrels before dropping it. |
| `give-up.hold-timeout-ticks` | `600` | Soft deadline (30 s) for a golem holding an item no chest accepted. The hard cap is 4× this. |

## Good to know

Vanilla's rule: a storage chest accepts an item only if it is **empty**, or **already contains that item type**. Free slots alone are not enough — a chest holding a single stone will not accept dirt.

This fork widens that one rule and leaves the rest alone: a chest also accepts an item that belongs to the **same category** as something it already holds (`similar-items.groups`). With `similar-items.enabled: false` you get exact upstream behaviour back — plan roughly one destination chest per item type. With it on, one chest per category is enough, which is usually four or five times fewer chests.

Pickups are governed by one ordered list per golem: *(item, chest)* pairs, easiest first. The golem serves the first entry it can reach and takes that stack; a stack it had to carry back unplaced moves to the very end. That single rule replaces what used to be three (a demotion pass over the chest, a separate registry of unplaceable items, and a skip decision on top), and it produces the behaviour one would ask for in a sentence: a batch drains front to back, the stacks with nowhere to go collect at the end, and once everything ahead of them has been served they come round again. There is no rest period to tune — the length of the list is the retry delay. A player putting something new into a chest gets it served first, because new entries go to the front.

The list is per golem and travels by gossip, not through a world-wide object: golems working the same room merge until they agree, while a golem in another base never inherits that queue. A merge trusts, per chest, whichever golem looked inside it most recently, so an item a player removed stays removed instead of being resurrected by a neighbour's older copy. The list is only ever written when a golem is standing at a chest.

When even the walk back fails — the origin chest filled up while the golem was away — it does not teleport the load anywhere: it walks on to the next copper chest and puts it there. Parking the stack where the golem stands is what happens only when no copper chest can take it at all.

## Upgrading from Copper Golem Patch

0.5.0 renamed the plugin. That is a breaking change for three identifiers:

| What | Before | After |
|---|---|---|
| Plugin name / data folder | `CopperGolemPatch` | `CopperGolemSort` |
| Permission node | `coppergolempatch.admin` | `coppergolemsort.admin` (the old node is still declared, as an alias, so existing permission setups keep working) |
| PDC key namespace | `coppergolempatch` | `coppergolemsort` |

```bash
# 1. stop the server
# 2. remove the old jar
rm plugins/copper-golem-patch-*.jar
# 3. carry your configuration over
mkdir -p plugins/CopperGolemSort
mv plugins/CopperGolemPatch/config.yml plugins/CopperGolemSort/config.yml
# 4. drop in the new jar and start
```

**Golem memory resets**: PDC data written under the old namespace is ignored, so golems start learning from scratch. **No items are lost** — memory is only a cache; the worst case is a few extra trips during the first minutes.

## Development

The default build is the floor build, and it is the distributable artifact:

```bash
./gradlew build
```

Compile and test against another version (once one is back in the matrix):

```bash
./gradlew build -PmcVersion=26.3
```

Run a test server (world isolated in `run/<version>/`, never committed):

```bash
./gradlew runServer -PserverVersion=26.3
```

> Worlds are not backward compatible: a world opened in a newer version will not reopen in an older one. Hence one run directory per version.

### Adding a version to the matrix

One line in `supportedVersions` in [build.gradle.kts](build.gradle.kts), plus the matching entry in the matrix in [ci.yml](.github/workflows/ci.yml). If CI passes, the version is covered with no code change.

> The CI job names double as the required status check names in the branch ruleset. Renaming one silently invalidates the configured requirement — update the ruleset alongside.

### Branches

`main` is always releasable and protected. Everything goes through a short-lived branch (`feat/…`, `fix/…`) and a pull request validated by CI.

No per-Minecraft-version branches: a single source covers the whole matrix, and CI proves it on every commit. Per-version branches would duplicate the code for no benefit.

### Cutting a release

```bash
git tag v0.5.0 && git push origin v0.5.0
```

[release.yml](.github/workflows/release.yml) revalidates the full matrix, builds the floor jar, and creates the GitHub release with the jar attached.

Bump `version` in [build.gradle.kts](build.gradle.kts) **before** tagging — the tag does not set it, and the jar would otherwise ship claiming the previous version.

### End-to-end scripts

`tools/` holds the RCON-driven harness used to validate behaviour on a real server — the kind of thing a unit test cannot see:

| Script | Purpose |
|---|---|
| `tools/cgp_m.py` | Four-scenario matrix: normal deposit + tidy, total rejection, fallback to a nearby chest, nowhere to go. Asserts item conservation across the whole run. |
| `tools/cgp_e.py` / `tools/cgp_f.py` | "Unplaceable" mark lifecycle: TTL expiry, and early release when a reachable chest frees up. |
| `tools/cleanup.py`, `tools/health.py` | Wipe the test area, then verify no leftover entities, dropped items or force-loaded chunks. |
| `tools/pack.py` | Legacy repacker: rebuilds a jar from compiled classes when Gradle is not available (a bare server with only a JDK). Gradle is the normal path. |

They talk to the server over RCON and assume a scratch area far from spawn; read the constants at the top before running.

## Changelog

See [CHANGELOG.md](CHANGELOG.md).

## License

MIT — see [LICENSE](LICENSE). Original work © Craftekture ([upstream](https://github.com/Craftekture/Copper-Golem-Patch)); changes since 0.3.0 © rayadesune.

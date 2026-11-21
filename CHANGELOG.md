# Changelog

## 0.8.1

### Fixed

- **A rejected deposit is now written back as a fresh observation.** Walking to a chest and only then being refused (it filled up on the way, or the category it was remembered for is gone) used to leave the stale memory in place, so the same walk was authorised again on the next trip. The rejection now records what the chest actually holds, which is what stops the repeat.
- **A rejected deposit drops back to the soft deadline.** Any chest that accepted at validate time pinned the carry to the 120s hard cap even if the insert then failed, so a carry with nowhere to go was held for two minutes instead of thirty seconds. Clearing `hasValidTarget` on rejection puts it back on the 30s clock — this was the bulk of a "stuck" carry on a saturated base.
- **Repeat give-ups back off instead of retrying every 20 seconds.** The unplaceable window now doubles per consecutive failure (20s → 40s → 80s → 160s, capped at 300s) and resets the moment a chest can take the type. A first failure still uses the configured value, so a chest placed next to a golem is still noticed on a human timescale. `attempts` is persisted alongside the mark; entries written by 0.8.0 read back as one attempt.

### Changed

- **Copper chests no longer run the generic tidy pass** (`tidy.copper-chests: false`, reversing the 0.8.0 change). Sorting by category puts exactly the stacks the pickup path just demoted back in front, so the two orderings undid each other on every trip.
- **Blocked stacks are demoted as a group, not one slot at a time** (`pickup.demote-blocked: true`). When the front stack has nowhere to go, the whole chest is reordered once — deliverable stacks forward, blocked stacks to the back, relative order preserved within each group. The single-swap version had to be redone on every pickup because each trip removed the front stack and exposed the next blocked one. Set `pickup.demote-blocked: false` to get the old per-trip swap back.
- Reordering still never touches a container someone has open, and an all-blocked chest is left alone rather than rewritten for nothing.
- `similar-items.debug` also logs rejections: `[reject] <type> 走到 (x,y,z) 才被拒（<reason>），已回写记忆并退回软超时`.

## 0.8.0

### Added

- **`/cgp tidy [radius]`** — one-shot sweep that merges and re-sorts every container within `radius` blocks (default 32, capped at 64). Only loaded chunks are visited, and the work is spread over ticks (6 containers per tick) so a base with a hundred chests does not stall the server. Containers someone has open are skipped. This exists because the automatic pass can only reach chests a golem walks up to — the ones it never touches are exactly the ones that pile up.
- **Crop categories.** The old single `蔬菜` group only covered carrot/potato/beetroot, so wheat had no destination anywhere and could never be moved. It is replaced by three groups: `作物` (wheat, carrot, potato, baked/poisonous/golden potato variants, beetroot, pumpkin, melon slice, berries), `种子` (all plantable seeds), `种植材料` (sugar cane, bamboo, kelp, cactus, cocoa beans, nether wart, sea pickle).

### Changed

- **Copper chests get tidied too.** The golem has to walk to one and stop anyway, so a tidy pass is now queued on pickup as well as on deposit. Previously only destination chests were ever touched, which is why a copper chest could sit in fragment order forever.

## 0.7.0

### Fixed

- **A copper chest is no longer disabled by one undeliverable item at its front.** Vanilla only ever picks up the first non-empty slot, so a single stack with no destination blocked everything behind it: the golem kept carrying that one stack, failing, and giving up, while the chest filled up and looked abandoned. The reorder that was supposed to fix this was gated on the give-up registry, which lives for `unplaceable-ttl-seconds` (20s). Between two failures the item looked fine, so promotion almost never ran. Deliverability is now answered from chest memory — "does any remembered chest accept this type right now" — which stays true until a destination actually appears, with the registry kept as an immediate second signal.
- **An item that could not be delivered no longer migrates into another copper chest.** Give-up used to hand the stack to whichever copper chest was nearest, so one chest silently collected everything the other one could not get rid of. The chest the carry was picked from is now tried first.

### Changed

- Chest memory records whether a container still had a free slot when it was last seen (`free_slot` on the golem's persistent data). Entries written by 0.6.x read back as "has room", so an in-place upgrade behaves exactly as before until the golem next observes that chest.
- A copper chest whose front stack just failed is still refused for the next `unplaceable-ttl-seconds`, so the golem does not walk over for nothing. Deliberately *not* extended to "no known destination": refusing on memory alone deadlocks, because a refused chest is never picked up from, so no destination is ever validated again and the memory can never correct itself.
- Debug (`similar-items.debug`) also logs reorders: `[pickup] <type> 无处可放，把 <type> 顶到前排 (x,y,z)`.

## 0.6.0

Support raised to **Minecraft 26.3 only**. This is breaking: the jar is compiled against paper-api 26.3, targets Java 25 bytecode, and declares `api-version: '26.3'`, so older servers will refuse it.

### Fixed

- **Same-category deposits now actually happen.** The plugin only ever hooked `ItemTransportingEntityValidateTargetEvent`, which decides *which* container the golem walks to — not whether the item belongs there. Vanilla's insertion rule is still "empty, or already holds this exact item type", so a golem handed a wooden stair for a chest holding cherry planks was let through, walked over, failed to insert, walked back, and repeated. Nothing on the API could express the answer before 26.3. `ItemTransportingEntitySortEvent` (PaperMC/Paper#13811) is that decision point, and it is now handled: the category match is answered where vanilla asks, so the golem only accepts a container it can really deposit into. Debug lines from this path are tagged `(sort)` so they can be told apart from the target-choice ones.

### Changed

- **Supported versions: 26.3 only.** `supportedVersions` in `build.gradle.kts` is down to one entry; 1.21.9 – 26.2 are dropped rather than kept as a second, less correct code path.
- **Java 25 required**, both to build and to run: paper-api 26.x is class file 69 and the plugin emits `--release 25`.
- `api-version` in `paper-plugin.yml` is now `26.3`.
- CI matrix, release verification loop and both READMEs follow the new range.

## 0.5.0

The project is now maintained independently as **Copper Golem Sort**: upstream `Craftekture/Copper-Golem-Patch` has not been touched since 2026-08-04. No behaviour changed — this release is the rename, and it **is breaking** for anyone upgrading in place.

### Changed

- **Renamed to Copper Golem Sort.** Repository is now [rayadesune/copper-golem-sort](https://github.com/rayadesune/copper-golem-sort).
- **Plugin name** `CopperGolemPatch` → `CopperGolemSort`. The data folder moves with it: `plugins/CopperGolemPatch/` → `plugins/CopperGolemSort/`. Move your `config.yml` across before starting, or the plugin generates a fresh one.
- **Java package** `dev.cgp.coppergolempatch` → `dev.cgp.coppergolemsort`; main class `CopperGolemPatchPlugin` → `CopperGolemSortPlugin`.
- **Permission** `coppergolempatch.admin` → `coppergolemsort.admin`. The old node is still declared as an alias, so permission groups keep working.
- **PDC key namespace** `coppergolempatch` → `coppergolemsort`. Golem memory resets once: the old entries are ignored, not deleted. No items are affected — memory is a cache and rebuilds on its own.
- `/cgp` stays as the command; the chat prefix is now `[Copper Golem Sort]`.

### Added

- `README.zh-CN.md` — full Chinese documentation, linked from both READMEs.

## 0.4.2

### Fixed

- **`/cgp` gossip scan could force-load unloaded chunks.** The unplaceable revalidation loop called `getBlockAt(...).getState()` on remembered chest positions without a `isChunkLoaded` check first, and `getState()` on an unloaded chunk loads it synchronously on the main thread. A golem standing 40 blocks from its owner can legitimately remember chests outside the 96-block view distance, so this was reachable in normal play. Now filtered out, same as the deposit path.
- **Unplaceable marks were never pruned, so the scan above ran forever.** TTL was only consulted on read; the map kept the entries, and the revalidation loop's early exit was "map is empty". A golem that had given up once paid a full 32×32 scan every 1.5 s for the rest of its life. Marks are now pruned before the scan.
- **The config bundled inside the jar was stale.** `saveDefaultConfig` wrote a template that still contained `give-up.after-rejections` (a key 0.4.0 stopped reading) and lacked `fallback-to-any-container` and `hold-timeout-ticks`. Fresh installs got a config that described a plugin which no longer existed.

### Added

- Minecraft **26.3** in the compatibility matrix.

## 0.4.0

The give-up logic had two independent judges: the upstream event-driven rejection counter, and a watchdog added in 0.3.7. They cleared each other's state and suppressed each other's timers. A missing judge fails loudly; two disagreeing judges fail silently, which is exactly what made the bug pattern "sometimes it works".

### Changed

- **One clock instead of two.** Deleted the rejection ledger (`after-rejections`, the rejection set, both timestamps, the scheduled flag) and kept a single time-based rule:
  - **soft** — 30 s (`give-up.hold-timeout-ticks`), only while no chest has ever accepted the item;
  - **hard** — 4× the soft value, unconditional, which catches "a chest accepted it but the golem cannot get there" (blocked path, chest removed, out of reach).
- The watchdog now polls the golem's main hand directly. The event it used to rely on **does not fire when there is no candidate chest at all**, so the old code was blind in precisely the case it existed to handle.
- The deadline is set at pickup and **never refreshed**. Refreshing it on every evaluation made a golem that kept retrying one full chest immortal.
- `Inventory#addItem`'s return value is the leftover; the separate `canAccept()` pre-check was redundant and is gone.

### Added

- Three-step fallback when nothing accepts the item: copper chest → nearby chest/barrel (`give-up.fallback-to-any-container`) → dropped at the golem's feet with a log line.

## 0.3.1

### Added

- **Post-deposit tidying** (`tidy`). Two seconds after a golem deposits into a chest: partial stacks of the same item are merged into full ones, then the stacks are ordered by category. Chests with a player viewing them are skipped. Manual chests are never touched — only ones a golem just deposited into.

## 0.3.0

### Added

- **Same-category deposits** (`similar-items`). Vanilla only accepts into a chest that is empty or already contains the exact same item type, which makes categorised storage useless: a chest of red wool refuses cyan wool. With this on, any item from the same group is accepted — 76 groups covering 986 items ship as defaults. `require-empty-slot: true` keeps this from walking to a chest that has nowhere to put the item.

### Fixed

- Deposit search no longer touches unloaded chunks: `isChunkLoaded` is checked before any block state is read.

## 0.2.0

First public release.

### Compatibility

- Supports Minecraft **1.21.9 through 26.2** on Paper (previously 26.1.2 only).
- **One jar covers the whole range.** It is built against the 1.21.9 API and targets Java 21 bytecode, so the same file loads on Java 21 servers (1.21.9–1.21.11) and Java 25 servers (26.x) alike.
- 1.21.9 is the floor by definition — it is the version that introduced Copper Golems.
- All five supported versions are compiled and unit-tested on every commit.

### Fixed

- **Golems could stand idle for up to 5 minutes, ignoring empty chests placed right next to them.**

  When a golem gave up on an item that no chest would accept, it marked that item type unsortable for 5 minutes and refused to pick anything up until the mark expired. An empty-handed golem is only ever offered copper chests to look at, so it could never notice a storage chest you added in the meantime — and noticing one was the only thing that would have cleared the mark. Adding chests to unblock a stalled setup simply did nothing.

  The retry window is now 20 seconds: a stuck golem retries quickly, discovers newly placed chests, and resumes sorting.

### Changed

- `give-up.unplaceable-ttl-seconds` default: `300` → `20`. This value doubles as the retry interval, which is why it has to stay short. Existing `config.yml` files are never overwritten on update — if you ran an earlier build, change this value by hand to get the fix.

### Notes

- **Paper only.** Will not load on Spigot or Bukkit (it uses a Paper-specific API), and is not Folia-compatible.
- A storage chest accepts an item only if it is **empty**, or **already contains that item type**. Free slots alone are not enough — a chest holding a single stone will not accept dirt. This is vanilla Minecraft's own rule, not something this plugin adds, so plan roughly one destination chest per item type you want sorted. With fewer chests than item types, the leftovers stay in the copper chests.

## 0.1.0

Internal build, never released publicly. Supported Minecraft 26.1.2 only.

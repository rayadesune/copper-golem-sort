# Copper Golem Sort — NeoForge 26.3

Paper 版在仓库根目录，这份是同一功能在 NeoForge 上的移植。原插件的设计说明看根目录 README；
这里只记**移植时必须知道、且和原实现不同**的部分。

## 为什么是 mixin

原插件挂在 Paper 26.3 新加的三个事件上：

| Paper 事件 | NeoForge 侧 |
|---|---|
| `ItemTransportingEntityValidateTargetEvent` | `TransportItemsBetweenContainers#isTargetValidToPick` 的 RETURN |
| `ItemTransportingEntitySortEvent` | `TransportItemsBetweenContainers#matchesLeavingItemsRequirement` 的 RETURN |
| （无对应：靠 watchdog 每秒轮询手持） | `putDownItem` / `pickUpItems` / `addItemsToContainer` 的注入 |

NeoForge 没有这三个事件，`TransportItemsBetweenContainers` 的决策全在 private 方法里。

## 五个注入点（`TransportItemsBetweenContainersMixin`）

1. `matchesLeavingItemsRequirement` RETURN → 同类物品也能投递（`CgpHandler.acceptsDeposit`）
2. `isTargetValidToPick` RETURN → 记录箱子内容；空手时按**取货清单**判断该不该走（`CgpHandler.worthVisiting`）
3. `addItemsToContainer` RETURN → **唯一能观测到投递结果的地方**。手上数量变少 = 投进去了
   （→ 排一次整理 + 清掉该物品的失败计数），数量不变 = 被拒（→ 退回软超时）
4. `pickUpItems` 里 `pickupItemFromContainer` 的重定向 → 按清单决定拿哪一格，而不是"第一个非空格"；
   这一下同时是清单唯一的观察点
5. `pickUpItems` RETURN → 记下这摞物品来自哪个铜箱，放弃时按这个位置往回走

## 与原实现的三个行为差异

- **没有 scheduler**。延迟整理（`tidy.delay-ticks`）、`/cgp tidy` 分片扫、gossip 全部由
  `ServerTickEvent.Post` 驱动（`ContainerTidy.tick` / `GossipTask.tick`）。
- **容器位置要自己带**。`putDownItem` 只拿到 `Container`，双箱是 `CompoundContainer`（没有坐标），
  所以 `isTargetValidToPick` 时把 `BlockPos` 记进 `CgpTargets`（WeakHashMap），投放时再取回。
- **`giveUp` 的触发点变了**。原插件靠 watchdog 轮询手持；这里同样轮询，但"这趟投递成功了"这个
  事实来自 `addItemsToContainer` 的返回值，不是事件流。

## 已实测（2026-11-28，本地服务端 + RCON；1.3–1.5 时期，取货规则已被 1.6.0 的清单取代）

场景：封闭房间，铜箱（`copper_chest`）装满，普通箱只放白羊毛，召唤铜傀儡。

- 同类投放：红羊毛投进了**只含白羊毛**的箱子（原版会拒）—— 日志 `accepted via category 羊毛`
- 投放后整理：`2 stacks -> 2 stacks, wrote 2 slots`（顺序被重排）
- 无处可放：`skips ... no shared category with minecraft:diamond` +
  `gave up on minecraft:diamond`（1.5.0 起是走回原铜箱再放下，日志 `walking ... back to` / `put ... back in`）
- `/cgp reload|toggle|info|tidy` 均可用

## 踩过的坑

- `acceptsDeposit` 里 `hasFreeSlot` 和 `sharedCategory` **必须扫完整箱**。第一版两个判断共用一次
  循环并在命中同类时 `break`，后面的空格看不到 → "有空槽"永远 false → 目标全被拒绝，傀儡原地打转。
- `ChestBlockEntity.getOpenCount(level, pos)` 是判断"有人正在看这个箱子"最省事的入口；
  双箱的 `CompoundContainer` 是新对象，引用比对不可靠，所以非箱子容器才退化成遍历玩家的
  `containerMenu.slots`（`Containers.isViewed`）。
- 26.3 的 `Entity.spawnAtLocation` 第一个参数是 `ServerLevel`，不是无参重载。
- 铜箱 = `CopperChestBlock extends ChestBlock`，block entity 是 `BlockEntityTypes.CHEST`，
  所以它确实会走 `isTargetValidToPick`（那里只认 `ChestBlockEntity`）。

## 配置

`config/cgp-local.toml`（`ModConfig.Type.LOCAL`），78 组相似物品在
`data/cgp/similar_items.json`（TOML 里放 192 个列表项没法读）。

## 两处改正（1.3.0，都是"移植时没跟住原实现"）

1. **give-up 的落点顺序反了。** 原实现 `stowCandidates` 是「原铜箱 → 其他铜箱 → （开关打开时）
   箱子/木桶」，按距离排；移植版先扫"记忆里任何有空位的仓库箱"、再回原铜箱。后果不只是顺序：
   无处可放的物品被塞进**仓库箱**，铜箱永远攒不起来需要手动回收的那一堆，还会让记忆误以为那些
   箱子收这类物品。现按原实现重写（3×3 区块扫描、`isViewed` 跳过、`insert` 先并堆再填空格）。
2. **超时重置点错了。** 原实现的两个期限都从**拿起那一刻**算，`hasValidTarget` 只决定用软的
   （30s）还是硬的（120s）；移植版把期限重置在"最后一次被接受"上，于是只要有一个空箱子在记忆里
   （空箱子按规则接受一切），每次搜索都会刷新接受时间，**抱着的物品永远不会被放弃**。
   现改回原实现语义，并在"到达后被拒"时退回软超时（原实现的 `noteDepositRejected`）。

## 唯一一条取货规则：一张清单（1.7.0）

每只傀儡一份**取货清单**（`PickupLedger`，存在自己的 `cgp_ledger` 数据里），条目是「物品 + 它在哪个
铜箱」：

- **拿第一件**：从清单头往后找第一个"够得着"的条目（同维度、32 格内、区块已加载、方块仍是铜箱），
  走到那个箱子把这一摞拿走。原版的"第一个非空格"不参与，箱子本身不被重写。
- **放不了就沉到底**：放弃时 `noteFailure` 把这件物品移到清单末尾。**没有等待期**——清单本身就是
  排期：前面都轮完了，它会自然回到第一位再试第二次。
- **新物品插到最前面**：玩家刚放进箱子的物品比一路搬不走的那摞更可能有归宿，不该一出生就排在失败
  项后面。
- **只在接触时观察**：只有傀儡站在铜箱前取货那一刻才 `observe`——箱子没有的种类删掉，新出现的插到
  队首。平时不扫箱子。
- **共享范围 = 能 gossip 到的范围**：清单不写进世界存档，而是跟着傀儡走，靠 gossip（默认 12 格）
  合并。同一个储物间里的几只傀儡最终用同一份顺序；隔着半个世界的另一间基地有自己的清单，不会互相
  污染。合并按**每口箱子"谁最后看过"**取信：看得更晚的那份整口箱子覆盖旧的，所以"玩家把物品拿走"
  这种删除不会被邻居的旧清单复活。
- **回程是一条链**：放弃时按"原铜箱 → 其他铜箱（按距离）"生成候选，先按能否装下过滤；某一站满了、
  箱子没了、走不过去，就换下一站。整条链都去不了（没有铜箱在范围内、全满、或逐站被拒）才把物品
  **丢在地上**并广播聊天信息（`[铜傀儡] 所有铜箱都放不下，丢弃了 <物品> ×N，位置 (x, y, z)`）。
  不再往普通箱/木桶里直塞——那会在傀儡没走过去的情况下凭空出现在箱子里。

顺序用数字（`order`）而不是数组下标：插到队首 = 比当前最小值再小一点，沉底 = 比当前最大值再大一点。
下标经不起合并，数字可以。

旧的 `UnplaceableRegistry` / `isStuckNow` / `isDeliverable` / `onlyHoldsStuck` / `skip-stuck-chests`
以及 1.6.0 的"按铜箱分表 + 休息期"全部删掉了，现在只有一个事实来源，判据是"真的失败过一次"。
`/cgp info` 在 `similar-items.debug = true` 时把清单从头打印（`1. soul_soil @ (x,y,z) (2 failed)`）。

> 尚未上线实测（2026-12-03，仅编译通过）。要看的三件事：新物品是否真的排到队首、放不了的物品是否
> 沉到末尾且不再有等待期、新清单在 gossip 合并后两只傀儡是否给出同一个"下一件"。

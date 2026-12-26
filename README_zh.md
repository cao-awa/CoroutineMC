# CoroutineMC

[English](README.md) | [中文](README_zh.md)

CoroutineMC（CMC）是一个 Minecraft 优化模组。它使用 Kotlin 协程（`Dispatchers.Default`）把可 tick 的工作调度到平台线程实现并行，并附带各种细节优化——名字里的 "coroutine" 是历史，不代表只做协程。

核心机制：CMC 收集世界中的实体与方块实体，把它们**均分到每个组**（按数量配平，默认行为）后并发 tick，多维度各自独立并行。按区块分组（`atomic_chunk_tick`）与边界邻近实体合并（`neighbor_entity_tick`）是可选的排序模式——见配置说明。Worker 通过每相位快照（区块、实体空间索引）和相位内方块覆盖层读取世界；必须留在服务器线程的工作（实体追踪器更新、区块状态变更）会被排队，在相位栅栏处重放。部分思路参考了 Folia 与 Leaves。

CMC 也做缓存等其它优化。

## 兼容性

CMC 兼容 [Lithium](https://github.com/caffeinemc/lithium-fabric) 与 [C2ME](https://github.com/RelativityMC/C2ME-fabric)，建议 CMC 与其它模组都使用最新版本。

CMC 还提供可选的 [Carpet Mod](https://github.com/gnembon/fabric-carpet) 集成：安装 Carpet 后会注册 HUD 日志器 `cmcInfo`（用 `/log cmcInfo` 订阅；未安装 Carpet 时该集成不会加载）：

```
CMC L: 10.0ms / W: 18 / G: 18
1.0 / 2.0 / 3.0 / 4.0 / 5.0 / 6.0 / 7.0 / 8.0 / 9.0 / 10.0
11.0 / 12.0 / 13.0 / 14.0 / 15.0 / 16.0 / 17.0 / 18.0
```

`L` 是上一个 tick 中 CMC 分组 tick 的总负载时间，`W` 是参与 tick 工作的 worker 线程数，`G` 是该 tick 各相位中非空组的最大数量。后续行列出每个 worker 的负载时间，单位毫秒（保留一位小数，每行 10 个）。`L` 大于 25ms 变黄、大于 35ms 变红、大于 50ms 变紫；worker 值大于 10ms 变黄、大于 20ms 变红、大于 25ms 变紫。

## 性能

### 实体 tick

实体挤在 3x3 空间内，Intel Ultra 5 125H CPU，仅实体 tick 时间（非服务器总时间）。

| 类型 / 数量 | 450 | 780 |
|-------------|-----|-----|
| 村民 | 原版 9.2ms / CMC 7ms | 原版 42.1ms / CMC 8.4ms* |
| 猪 | N/A | 原版 23.5ms / CMC 7.6ms |

\* 该数据以 `atomic_chunk_tick: false`（默认模式；密集区块拆分到多组——见配置说明）测得。`true` 模式下密集实体按区块串行，成绩约 22.4ms，换来与原版完全一致的区块内顺序。

## 命令

`/coroutinemc enabled <布尔值>` 切换模组启用状态，`false` 将禁用全部异步特性，使用原版 tick。

`/coroutinemc entities <布尔值>` 切换实体异步 tick，`false` 时使用原版 tick。

`/coroutinemc block_entities <布尔值>` 切换方块实体异步 tick，`false` 时使用原版 tick。

`/coroutinemc neighbor_entity_tick <布尔值>` 切换边界实体组合并（需要 `atomic_chunk_tick`，见配置说明）。

`/coroutinemc race_entity_retry <布尔值>` 切换排序竞争降级实体的重 tick（见配置说明）。

裸命令 `/coroutinemc` 显示当前状态，包括被排序竞争丢弃的实体 tick 数——`race_entity_retry` 开启（默认）时被竞争中止的 tick 先重试一次，重试成功不计入；只有重试再次竞争（或关闭重试）才计入丢弃。

## 配置

`enabled` 用于切换模组启用状态。

`coroutine_type` 用于设置使用的协程类型，默认 `default`，可选项：`default` 与 `main`。如果你不知道自己在做什么，就不要改它。

`group_count` 用于设置并行组数，通常为 `0`，表示自动设置（2 倍 CPU 核数）。

`async_entities` 用于切换实体异步 tick，`false` 时使用原版 tick。默认开启。

`async_block_entities` 用于切换方块实体异步 tick，`false` 时使用原版 tick。默认关闭：方块实体经常跨区块共享可变状态（Create / Mekanism / AE2 网络、漏斗链），CMC 对此不做保护。

`atomic_chunk_tick` 控制同一区块的实体是否始终在同一组内 tick。默认 `false`：密集区块按数量配平拆分到多组，让每个 worker 都忙起来，代价是区块内顺序——同区块实体并发 tick，交互顺序不再与原版一致，worker 还可能在 tick 中途观察到邻居实体更新到一半的状态；吞吐比顺序更重要时（刷怪塔）优先选择。`true`（正确性推荐）：同区块交互（推挤、繁殖、同容器存取）保持原版顺序，而密集区块会形成一个超大组——像原版一样串行，并行度较低。`neighbor_entity_tick` 也需要此选项开启。

`neighbor_entity_tick`（需要 `atomic_chunk_tick`）把边界实体 AABB 相交的区块合并进同一个 tick 组。任一对相邻区块只要存在 AABB 相交的实体对即被并入——经连通分量传递合并——每个连通分量作为单一单元按原版顺序 tick，因此 worker 不会在其它 worker 正在 tick 边界邻居时修改它。默认 `false`：密集边界区域会串成一组，略微降低并行度。

`race_entity_retry` 把因并发位置排序竞争（TimSort 的 "Comparison method violates its general contract!"——排序进行时其它 worker 移动了实体）而中止的实体 tick 重新 tick 一次。默认开启：中止的 tick 在同一 worker 上重试一次，通常排序已稳定、tick 得以完成而非静默丢弃；重试再次竞争才会丢弃并计入裸命令 `/coroutinemc` 的统计。`false` 恢复旧的竞争即丢弃行为。

## 注意事项

- tick 顺序在组边界上与原版不同：跨区块交互以不同顺序结算，因此回放与逐 tick 录制不可能与原版完全一致。`atomic_chunk_tick: false` 时区块*内部*的顺序也不同。需要严格原版行为时使用 `/coroutinemc enabled false`。
- 跨区块边界交互即使不开 `neighbor_entity_tick` 也是安全的：它们触碰的共享结构（药水效果、战斗记录、游戏事件监听器注册表）均已单独加锁；该开关是把并发直接消除，而不是容忍它。
- 每个维度开始 tick 后的前 200 tick 走原版串行（稳定窗口），避免登录时的区块流式加载与 worker 的快照读取产生竞争。
- 区块随机 tick 未并行化：原版 26.3 用 ThreadingDetector 守护共享的世界级随机源。

# 计数器

![](https://count.getloli.com/@@cao-awa.coroutinemc?name=%40cao-awa.coroutinemc&padding=7&offset=0&align=top&scale=1&pixelized=1&darkmode=auto)

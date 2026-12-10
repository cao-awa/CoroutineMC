# CoroutineMC

[English](README.md) | [中文](README_zh.md)

CoroutineMC（CMC）是一个 Minecraft 优化模组，使用 Kotlin 协程（Dispatchers.Default）调度一些可 tick 对象到多个平台线程实现并行化，同时也
包含各种细节优化，'coroutine' 这个命名不代表只用了协程。

CMC 主要收集并按 chunk 分组实体与方块实体，然后由调度器用 Kotlin 协程进行 tick 实现并行，同时对多个维度也采取并行策略。部分思路
参考了 Folia 和 Leaves。

CMC 也做缓存等其他优化。

## 兼容性

CMC 兼容 [Lithium](https://github.com/caffeinemc/lithium-fabric)
和 [C2ME](https://github.com/RelativityMC/C2ME-fabric)，建议 CMC 与其他模组都使用最新版本。

## 性能

### 实体 tick

实体挤在 3x3 的空间内，运行于 Intel Ultra 5 125H CPU，仅实体刻计数（非服务端总时间）。

| 类型/数量 | 450                    | 780                        |
|-------|------------------------|----------------------------|
| 村民    | 原版 9.2ms <br/> CMC 7ms | 原版 42.1ms <br/> CMC 8.4ms* |
| 猪     | N/A                    | 原版 23.5ms <br/> CMC 7.6ms  |

\* 该数据以 `atomic_chunk_tick: false` 测得（密集 chunk 拆分到多个组 —— 见配置说明）。默认的 `true`
模式下密集实体堆按 chunk 串行，成绩为22.4ms，换来的是与原版完全一致的 chunk 内顺序。

## 命令

`/coroutinemc enabled <布尔值>` 用于切换模组启用状态，false 将自动关闭所有异步特性，使用原版 tick。

`/coroutinemc entities <布尔值>` 用于切换模组的实体异步 tick，false 时使用原版 tick。

`/coroutinemc block_entities <布尔值>` 用于切换模组的方块实体异步 tick，false 时使用原版 tick。

裸命令 `/coroutinemc` 显示当前状态，包括因并发排序竞态而被降级丢弃的实体 tick 数量（本模组唯一一处
静默行为变更）。

## 配置

`enabled` 用于切换模组启用状态。

`coroutine_type` 用于设置使用的协程类型，默认 `default`，可选项：`default` 和 `main`，如果你不知道自己在做什么，就不要改它。

`group_count` 用于设置并行组数量，通常为 `0`，表示自动设置（2 倍 CPU 核数）。

`async_entities` 用于切换模组的实体异步 tick，false 时使用原版 tick。默认开启。

`async_block_entities` 用于切换模组的方块实体异步 tick，false 时使用原版 tick。默认关闭：方块实体
经常跨 chunk 共享可变状态（Create / Mekanism / AE2 网络、漏斗链），CMC 对此不做保护。

`parallel_dimensions` 用于切换模组的维度异步 tick，false 时使用原版 tick，默认开启。

`atomic_chunk_tick` 控制同一个 chunk 的实体是否始终在同一个组内 tick。默认 `true`（推荐）：同 chunk
的交互（推挤、繁育、同容器库存）保持原版顺序，而密集 chunk（刷怪塔、掉落物堆）会形成一个超大的组 ——
像原版一样串行，并行度较低。`false` 把密集 chunk 拆分到多个组（按数量配平）让所有 worker 都忙起来，
代价是 chunk 内顺序：同一 chunk 的实体并发 tick，它们的交互顺序不再与原版一致，worker 还可能在 tick
中途观察到邻居实体更新到一半的状态。只有当吞吐比顺序更重要时（刷怪塔）才选择 `false`。

## 注意事项

- tick 顺序在组边界上与原版不同：跨 chunk 的交互以不同的顺序结算，因此回放与逐 tick 录制不可能和
  原版完全一致。`atomic_chunk_tick: false` 时 chunk *内部*的顺序也会不同。需要严格原版行为时使用
  `/coroutinemc enabled false`。
- 每个维度开始 tick 后的前 200 tick 走原版串行（稳定窗口），避免登录时的区块流式加载与 worker 的
  快照读取产生竞争。
- 区块随机 tick 未并行化：原版 26.3 用 ThreadingDetector 守卫共享的世界级随机源。

# 萝莉计数

![](https://count.getloli.com/@@cao-awa.coroutinemc?name=%40cao-awa.coroutinemc&padding=7&offset=0&align=top&scale=1&pixelized=1&darkmode=auto)

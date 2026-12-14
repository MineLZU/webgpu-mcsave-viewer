# 展示协议 v1 的字节布局

一个 WebSocket 二进制帧承载一条消息：首字节为类型，其余字段小端序，帧尾不得有剩余字节。实现：`crates/viewer-protocol/src/codec.rs:18`（Rust）、`viewer-gateway/protocol/src/commonMain/kotlin/com/nts/viewer/protocol/ProtocolCodec.kt:8`（Kotlin，JVM 与 Native）。

## 消息

| 类型 | 方向 | 字段（按顺序） |
|---|---|---|
| `0x01` Hello | 网关→浏览器 | `version u16`=1、`session u64`、`game_version str`、`dictionary_sha256 [32]`、`assets_sha256 [32]`、`block_state_count u32`、`biome_count u32`、`n u8`、n×(`id str`、`min_y i32`、`height u32`) |
| `0x02` Subscribe | 浏览器→网关 | `generation u32`、`dimension u16`、`n u8`、n×(`min_x`、`min_z`、`max_x`、`max_z` 各 `i32`，闭区间)；n=0 即取消 |
| `0x03` SectionSnapshot | 网关→浏览器 | `pos`、`revision u64`、`light_revision u64`、方块容器（4096 格）、biome 容器（64 格）、天空光、方块光 |
| `0x04` BlockDelta | 网关→浏览器 | `pos`、`base_revision u64`、`revision u64`、`n u16`、n×(`index u16`、`state u32`) |
| `0x05` LightUpdate | 网关→浏览器 | `pos`、`light_revision u64`、天空光、方块光 |
| `0x06` ChunkLifecycle | 网关→浏览器 | `dimension u16`、`x i32`、`z i32`、`state u8`：0 热态、1 卸载、2 不可用 |
| `0x07` ResyncRequest | 浏览器→网关 | `kind u8`：0 后接 `generation u32`；1 后接 `pos` |

## 桥接协议 v2（模组→网关，`/bridge`）

模组主动连网关的 `/bridge`，一条连接只承载一个维度；坐标不带维度序号。方块容器、biome 容器与光照层沿用上面的公共编码，因此字节层只有位置字段更短。实现：`viewer-gateway/protocol/src/commonMain/kotlin/com/nts/viewer/protocol/Bridge.kt:83`，模组侧对应 `fabric/src/main/java/io/github/minelzu/wgpu_mcsave_viewer/bridge/BridgeWire.java:1`。

| 类型 | 方向 | 字段（按顺序） |
|---|---|---|
| `0x02` DictionaryChunk | 模组→网关 | `total_bytes u32`、`offset u32`、`data`（到帧尾）；`Hello` 之前发送，按 `offset` 连续覆盖 `0..total_bytes`，总长 1..=64 MiB |
| `0x01` Hello | 模组→网关 | `version u16`=2、`game_version str`、`dimension_id str`、`min_y i32`、`height u32`、`block_state_count u32`、`n u16`、n×`biome_id str`（按模组 registry raw ID 排列） |
| `0x03` Snapshot | 模组→网关 | `x i32`、`y i32`、`z i32`、`revision u64`、`light_revision u64`、方块容器、biome 容器、天空光、方块光 |
| `0x04` Delta | 模组→网关 | `x`、`y`、`z`、`base_revision u64`、`revision u64`、`n u16`、n×(`index u16`、`state u32`) |
| `0x05` Light | 模组→网关 | `x`、`y`、`z`、`light_revision u64`、天空光、方块光 |
| `0x06` Lifecycle | 模组→网关 | `x i32`、`z i32`、`state u8`：0 热态、1 卸载、2 不可用 |
| `0x81` Watches | 网关→模组 | `generation u16`、`n u32`、n×(`x i32`、`z i32`)；整集替换，最多 1089 列 |
| `0x82` SectionRequest | 网关→模组 | `x`、`y`、`z` |

字典由捕获模组在运行时按游戏注册表顺序生成，方块状态 ID 就是运行时字典的下标；网关把 Hello 里的 biome 名映射成展示字典下标，把方块 state ID 原样转发。网关先收齐 `DictionaryChunk`（校验总量、偏移连续）再处理 Hello，并校验字典与 Hello 的版本、状态数、biome 名一致。同一 Section 每次重发快照都递增 `revision`，否则浏览器按旧消息丢弃。

## 公共编码

| 元素 | 编码 |
|---|---|
| `str` | `u16` 字节长度 + UTF-8 |
| `pos` | `dimension u16`（Hello 中的序号）、`x i32`、`y i32`（Section Y）、`z i32` |
| 格序 | `index = (y×16 + z)×16 + x`；biome 为 4×4×4 立方体，同序 |
| 容器 | `0` + `value u32`（单值）；或 `1` + `palette_len u16` + 值×`u32` + `bits u8` + `ceil(格数×bits/8)` 字节，低位在前、首格在前 |
| 光照层 | `0` 未知；`1` + 2048 字节，每字节两格，低半字节在前 |

## 两层校验

| 层 | 拒绝条件 | 错误类别 |
|---|---|---|
| 编解码 | 截断、尾随字节、未知类型、标签越界、展示协议版本≠1、桥接协议版本≠2、调色板长度不在 2..=格数或重复、`bits`≠最小位宽、索引越出调色板、`revision`≤`base_revision`、变更数不在 1..=4096、变更索引越界或重复、维度 `min_y`/`height` 非 16 倍数或越出 −2032..2032、区间最小值大于最大值、维度/区间超过 64、字典分块总量不在 1..=64 MiB 或偏移不连续 | `truncated`、`trailing_bytes`、`unknown_type`、`invalid` |
| 会话（`SessionBounds`） | 维度序号不存在、Section Y 越出该维度、状态/biome ID ≥ Hello 中的数量 | `out_of_bounds` |

单值容器是均匀容器的唯一合法形式，因此同一内容只有一种编码；两种实现都要求解码再编码得到相同字节。

## 跨语言样本

`crates/viewer-protocol/samples/` 中的 40 个 `.bin` 与 `manifest.json` 是契约，由 `crates/viewer-protocol/tests/samples.rs:1` 生成并逐字节比对；`VIEWER_PROTOCOL_WRITE_SAMPLES=1` 才会重写。Kotlin 侧由 `viewer-gateway/protocol/src/commonTest/kotlin/com/nts/viewer/protocol/SharedSamplesTest.kt:30` 在 JVM 与 `mingwX64` 上读取同一目录。覆盖负坐标、不同维度高度、空段、截断、非法长度、越界状态 ID 与不匹配 revision。

## 已知偏差

| 差异 | 处理 |
|---|---|
| 桥接只有单一维度 | `/bridge` 只接受与网关一致的单维度（当前 `minecraft:overworld`，`min_y` −64、`height` 384）；展示协议的维度编号已就绪，模组侧按维度分连接尚未实现 |
| 桥接入口与浏览器入口不分离 | 两者都在同一端口、同一进程；没有对外部署形态，也没有凭据 |
| 桥接只有 Java 侧实现 | `BridgeWire.java` 与 Kotlin `BridgeCodec` 各自实现同一布局，没有 Rust 侧代码与 `samples/` 交叉样本；一致性由 `BridgeCodecTest` 与端到端联调保证 |
| 字典只来自捕获模组 | `assets-tool --mods` 只导出资源包与清单，不写 `dictionary.json`；网关启动时没有字典，浏览器要等捕获模组连上后才拿到会话 |
| 无压缩、无认证 | 网关默认只监听 `127.0.0.1`；跨机访问要自己加 TLS 与凭据，网关不提供 |

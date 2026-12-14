# 验证记录

记录实际执行范围；规划中的运行验收条件见各主题文档，不代表已经通过。

## 模组世界：运行时注册表与模组 JAR 资源（2026-12-14）

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `viewer-gateway\gradlew.bat :protocol:jvmTest :app:jvmTest :assets-tool:test --console=plain` | 0 | 7 s（大部分增量） | `protocol` 11、`app` 17（`BridgeHubTest` 10、`OutboundQueueTest` 6、`Sha256Test` 1）、`assets-tool` 6，共 34 个测试，0 失败 |
| `fabric\gradlew.bat build` | 0 | 10 s | 编译通过；只做了 Java 侧补丁，未跑客户端 |
| `assets-tool --mods fabric/run/mods --version 1.21.11 --assets-only --out target/modded-export` | 0 | 18 s | 8,526 个资源文件（原版 4,771 加模组 JAR 内容），`manifest.json` 记录 `mod_jars` 与各自 SHA-1；未写 `dictionary.json` |
| `cargo test -p viewer-web --test render` | 0 | 21 s（含编译） | 1 个测试通过（`build_state_table` 用自定义命名空间模型，1 个状态 2 个方块） |
| `cargo fmt --all -- --check` | 0 | — | 无差异 |
| `cargo clippy --workspace --all-targets -- -D warnings` | 0 | 11 s | 只有 `wgpu-mc` 既有的 unused dependency 警告 |
| `web-client` 下 `npm run build` | 0 | 3 s | 无改动 |

端到端用临时 fixture 模组验证：`fixture:ruby_block`（`assets/fixture/blockstates/ruby_block.json` → `models/block/cube_all` → `textures/block/ruby_block.png`，16×16 红色），由 `javac` 对着 Loom 开发类路径编译后放入 `fabric/run/mods/`。Fabric 开发服加载后经 `/bridge` 送运行时字典，浏览器状态为 `1.21.11 · 29672 状态 · 8526 资源 · 3 无模型 | 1944 个 Section，0 待烘焙`；RCON `fill 5 -35 2 11 -10 2 fixture:ruby_block`（182 块）后截图出现暗红色墙面，证明模组 JAR 的 blockstate、模型和贴图经 `assets-tool --mods` → 网关 → 浏览器完整生效。首次加载 fixture 因方块 id 未设置抛 `NullPointerException: Block id not set`，补 `registryKey` 后恢复。截图：`target/e2e/modded-block4.png`。

未做：客户端与 NeoForge、模型缺失时的占位网格（当前缺模型状态映射为空气并计入「无模型」）、模组方块实体与模组客户端渲染代码。

## P2：慢消费者、断线恢复与内存预算（2026-11-27）

Java 为 `C:\Program Files\Eclipse Adoptium\jdk-27.0.1.0-hotspot`，Gradle 在 `viewer-gateway/` 下执行。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `viewer-gateway\gradlew.bat build` | 0 | 1 min 4 s | JVM 与 `mingwX64` 全部编译通过；`protocol` 9 个测试、`app` 14 个测试（`BridgeHubTest` 8、`OutboundQueueTest` 6）0 失败 |
| `viewer-gateway\gradlew.bat :app:jvmTest` | 0 | 6 s（增量） | `OutboundQueueTest` 先失败 1 个：写超时分支未把 `isEnded` 置真，只有 `abandon` 回调。补上 `endLocked()` 后 6 个全过 |
| `cargo test -p viewer-world-state -p viewer-web` | 0 | 6 s（已编译） | `viewer-world-state` 10 个（`apply` 7、`budget` 3）、`viewer-web` 7 个（`content` 4、`models` 2、`render` 1），0 失败。`budget` 覆盖走 500 列后 Section 数不超 8192、被淘汰的格读作未知而非空气、重新取快照后恢复 |
| `cargo fmt --all -- --check` | 0 | — | 无差异 |
| `cargo clippy -- -D warnings` | 0 | — | 只有 `wgpu-mc`/`minecraft-assets` 既有的 unused dependency 警告 |
| `web-client` 下 `npx tsc --noEmit` | 0 | 4 s | 无输出 |
| `npm run build` | 0 | 3 s | wasm `viewer_web_bg-BtcILnnj.wasm` 5,223.19 kB、`index-jHzNqMdl.js` 44.21 kB（含 `connection.ts`） |
| `viewer-gateway\gradlew.bat :app:installJvmDist` | 0 | 6 s | 发行版可执行文件生成 |
| `target/e2e/p2_reconnect.py`（无头 Edge 打开 `http://127.0.0.1:8765/`，中途杀掉网关再拉起） | 0 | 约 90 s | 杀进程后状态栏变 `连接已断开（1006），500 毫秒后重连…`；网关重起后页面**没有刷新**就重新取到会话，最终 `6936 个 Section，0 待烘焙`，相机位置不变 |

断线场景用 `Stop-Process` 杀掉监听 8765 的进程模拟，页面靠 `connection.ts` 的退避重连自行恢复，全程未刷新。本次没有接捕获模组，网关走合成地形源：验的是浏览器重连与重新订阅，不是真实存档的切源。截图：`target/p2-before-drop.png`、`target/p2-dropped.png`、`target/p2-reconnected.png`。

本节的慢消费者与断线场景由单元测试覆盖（队列溢出、字节预算、写阻塞三种结束方式），**未做真机慢网络与断网联调**：那需要在浏览器侧限速并拔掉网关，属于后续端到端条目。

## 方块状态 → 变体 → 网格（2026-11-25）

`crates/viewer-web/tests/models.rs` 用同一套 `TerrainRenderer` 走字典状态 → `ChunkBlockState` → 变体 → 顶点，专门盯住墙火把：`facing` 必须选到不同变体，且模型自身的 22.5° 倾角必须落到顶点上。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `ARGOS_ASSET_PACK=viewer-gateway/generated/1.21.11/assets.zip cargo test -p viewer-web --test models` | 0 | 36 s 编译 + 2.5 s | 2 个测试通过：四个 `facing` 的倾斜都是 `tan(22.5°) = 0.414`（容差 0.06），直立 `torch` 的倾斜为 0，四个 `facing` 各自命中不同变体 |
| 同一命令，不设 `ARGOS_ASSET_PACK`（用 `resources/` 示例资源） | 0 | 5.4 s（已编译） | 同上；示例资源的 `template_torch_wall` 是旧的三个 element 版本，结论一致 |
| `cargo test -p viewer-web` | 0 | 36 s 编译 + 11 s | 7 个通过：`content` 4、`models` 2、`render` 1，0 失败。`render` 会覆盖 `target/viewer-web-render.png`，该文件已存在时因下面那条写限制失败；删掉后通过 |
| `cargo fmt -p viewer-web -- --check` | 0 | — | 无差异 |
| `viewer-gateway\gradlew.bat :app:jvmTest` | — | — | 未能执行：环境不允许 Gradle 在 `fileHashes.lock` 上取写，与 Cargo 的 `.cargo-build-lock` 同因（见下）。新增的 Hello 版本校验用例因此**未运行** |

`ARGOS_ASSET_PACK` 是这套测试的入口，不是临时脚本：没有生成内容的检出用仓库示例资源跑同一组断言，有生成内容时用实际发布的那一包。

本机环境的现象：任何进程对**已存在**文件取写都被拒绝（`cargo` 的构建锁、Gradle 的 `fileHashes.lock`、shell 的 `>>` 都如此），新建文件不受影响。Cargo 侧的办法是删掉 `target/**/.cargo-*lock` 与 `viewer-web` 的 fingerprint 重建，Gradle 侧没有等价办法。

## 浏览器帧率读数（2026-11-20）

在 `web-client/` 执行构建，验收仍是网关（`--web web-client/dist`）加真实存档。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `npm run build` | 0 | 3 s | `build-wasm.mjs --release`（0.8 s，wasm 未变）、`tsc --noEmit`、`vite build` 全部通过；`dist/assets/viewer_web_bg-BlvhKMrT.wasm` 5,204.52 kB 与上一版哈希一致，`index-*.js` 42.33 kB（含 1.5 kB 的字形表，Vite 内联为 data URI） |
| 无头 Edge + Playwright 采样 `#fps` 画布（`target/e2e/viewer_fps_check.py`） | — | 20 s | 3 s 内 `clearRect` 计到 8 次（目标 334 ms 一次，约 2.7–3.0 次/秒）；`background: rgba(0,0,0,0)`、空白处 `alpha = 0`，即无底色遮罩；画布 CSS 尺寸 61.5×13 px，位于左上角 8/8 |
| 同一页面对照（`target/p1-fps.png`、`target/p1-fps-zoom.png`） | — | — | 12 px 的字形与原版位图字体一致，状态栏下移后不再重叠 |

## P1：真实存档热更新验收（2026-11-20）

在仓库根执行；Java 为 `C:\Program Files\Eclipse Adoptium\jdk-27.0.0.35-hotspot`，服务端是 `fabric/gradlew.bat runServer` 拉起的开发服（1.21.11，43 个 mod，`Loading 81 persistent chunks`）。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `fabric\gradlew.bat build` | 0 | 14 s（增量） | 模组 jar 编译通过，含两个混入与桥接客户端 |
| `viewer-gateway\gradlew.bat :app:jvmTest :protocol:jvmTest` | 0 | 18 s（增量，8 up-to-date） | `protocol` 9 个测试（`BridgeCodecTest` 8 个往返/拒绝、`SharedSamplesTest` 1 个），`app` 8 个（`BridgeHubTest`：合成回退、Hello 校验、订阅下发 `Watches`+`SectionRequest`、biome 重映射、增量只达已持有 Section、越界 ID 拒绝、切源关闭旧会话、卸载清理）；0 失败 |
| `viewer-gateway\gradlew.bat :app:runJvm --args="--content <生成的 1.21.11 目录> --web web-client/dist"` | — | — | 打印 `1.21.11, 29671 block states, 65 biomes`；`/viewer` 与 `/bridge` 同端口可用；浏览器资源走 `web-client/dist` |
| 探针 `target/e2e/ViewerProbe`（JDK27，订阅 −3..−3..3..3，14 s 内改方块与光照） | 0 | 14 s | `1176 snapshots, 3 deltas (3 changes), 4 light updates, 49 lifecycle`；无解码拒绝 |
| 探针 `target/e2e/ViewerCheck`（自写解码器，追加快照+增量后读具体格） | 0 | 12 s | `(0,-61,0)`=2137 `gold_block`；biome quarter(0,0,0)=40 `plains`；石室内 `(8,-16,8)` 天空光 0、方块光 11，`(8,-17,6)` 方块光 14；金块内部 `(5,-55,5)` 天空光 0；石室上方 `(8,-5,8)` 天空光 15 |
| 无头 Edge（`--enable-unsafe-webgpu`，Playwright `channel="msedge"`） | — | — | 冷启动顺序为网关先起、服务端后起：首次加载即收到真实快照，1944 个 Section（81 列×24）；`target/p1-cold.png` 中是存档里的地面与早前用 RCON 放的竖金柱，`target/p1-before.png` 为同源平原 |
| 同一会话内逐根竖金柱（RCON `fill`） | — | — | `target/p1-after.png` 出现 4 根金柱，说明方块增量在数秒内到达并重烘焙 |
| 封闭石室内开关火把 | — | — | `target/p1-dark.png` 仅剩 0.12 环境光；`target/p1-lit.png` 同一机位下 4 个火把与墙面光斑可见，说明 `LightUpdate` 独立于方块增量生效 |
| `cargo test -p viewer-web --test render`（原生适配器跑浏览器路径） | 0 | 6 s | 1 个测试通过：三个地形通道照常构出管线并画出 Section，说明图配置里的 `@sampler_block_atlas_magnify` 在引擎的资源表里存在 |
| `web-client` 构建两次采样器版本并截图（`target/e2e/viewer_sampler.py`，同一机位 `位置 8 -58 8`） | 0 | — | `target/p1-sampler-linear.png` 金块面是平滑渐变，`target/p1-sampler-nearest.png` 同一面出现硬边 texel，确认放大侧已改为 nearest |

本轮修复的缺陷：`ArgosCapture` 曾用 `instanceof LightStorage` 取光照层，而 `ChunkLightProvider` 只持有 `LightStorage`，导致读光永远走兜底（天空恒 15、方块恒 0），改用 `ChunkLightingView#getLightSection`；`ChunkSection#getBiome` 的参数是 0..3 的 biome 坐标而非方块坐标，原先按方块坐标取值触发 `PaletteProvider` 越界并把整 Tick 的 flush 打断。

验证仅覆盖 overworld 单维度、本机无认证连接；慢消费者、断线重连与多维度未测。

## P0：网关、导出与浏览器验收（2026-11-04）

在 `viewer-gateway/` 内逐个执行，`--max-workers=1`，Java 25（GraalVM 25.1.3）。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `./gradlew :protocol:jvmTest` | 0 | 44 s | `SharedSamplesTest` 读 `crates/viewer-protocol/samples/` 40 个样本，解码字段、重编码字节、错误类别与 `manifest.json` 一致 |
| `./gradlew :protocol:mingwX64Test` | 0 | 50 s | 同上，Kotlin/Native |
| `./gradlew :assets-tool:run --args="--version 1.21.11 --out generated/1.21.11"` | 0 | 23 s | 29671 个方块状态、65 个 biome、4771 个资源文件；client/server JAR 的 SHA-1 与版本元数据一致。首次运行因 fork 只建模 26.3 元数据格式（缺 `arguments.default-user-jvm`）失败，改为只读原始 JSON 的 `downloads` |
| `./gradlew :app:linkDebugExecutableMingwX64` | 0 | 40 s | `viewer-gateway.exe` 15.5 MB；首次因 JVM 专有的 `toSortedMap` 编译失败 |
| Native 网关 `GET /content/{sha256}` | — | — | 字典 3193766 B、资源包 1846790 B，下载后 SHA-256 与清单一致；未知哈希 404 |
| Native 网关 `/viewer` WebSocket（Node 脚本） | 0 | 1.6 s | `Hello` 哈希与计数一致；订阅 3×3 区块列收到 9 条 `ChunkLifecycle`、216 个 Section 快照（Y −4..19） |
| Native 网关路径穿越探测 | — | — | 修复前 `/..%2F..%2FCargo.toml` 返回仓库根文件（解码后的单段含 `/`）；修复后该式及 `%2e%2e`、`%5C`、`%3A`、`.` 均 404，`/` 仍 200 |
| Edge 146 无头（`--enable-unsafe-webgpu`），打开 `http://127.0.0.1:8765/` | 0 | 125 s | Intel gen-12lp 适配器；6936 个 Section 收齐并烘焙完、0 待烘焙，3 个状态无模型（三种空气）；控制台无错误。截图 `target/viewer-chromium.png`：1250×578 中 71.2% 为地形 |

浏览器验收用的是网关合成地形（`SyntheticWorld`），不是真实存档或捕获数据；Fabric 捕获属于 P1。

## P0：展示协议与 wasm 编译（2026-11-03）

在仓库根执行，工具链为 `rust-toolchain.toml` 固定的 nightly。

| 命令 | 退出码 | 结果 |
|---|---|---|
| `cargo check -p wgpu-mc --target wasm32-unknown-unknown` | 0 | 修复前 naga `glsl-in` 缺 `apply_default_interpolation`、`wgpu::Texture` 非 `Sync` 两处失败；修复见 `wgpu-mc/Cargo.toml` 的 wasm32 依赖段 |
| `cargo check -p wgpu-mc` | 0 | 原生目标不受影响 |
| `cargo test -p viewer-protocol` | 0 | 2 个测试；40 个样本按 `manifest.json` 解码/拒绝，与重新生成的字节一致 |
| `cargo clippy -p viewer-protocol --all-targets -- -D warnings`、`cargo fmt --all -- --check` | 0 | 无警告、无格式差异 |
| `cargo test -p viewer-world-state` | 0 | 7 个测试：会话外/越界拒绝、增量匹配、基准失配转 resync、旧消息不回滚、27 邻域脏集、独立光照、卸载即未知 |
| `cargo test -p viewer-web` | 0 | 4 个测试：字典顺序与格式校验、资源包 deflate 解包与越界路径拒绝 |
| `cargo clippy -p viewer-web`（原生与 `wasm32-unknown-unknown`）`-- -D warnings` | 0 | 无警告 |
| `cargo test -p viewer-web --test render`（2026-11-04） | 0 | 原生适配器经浏览器同一路径画出 1 个 Section：65536 像素中 19115 为地形、约 7600 为草色；帧存于 `target/viewer-web-render.png`。开背面剔除时绿色仅 6 像素，故关闭剔除，见 `docs/viewer-webgpu.md` 已知偏差 |
| `cargo clippy -p viewer-web`（原生 `--all-targets` 与 wasm32）、`cargo clippy -p wgpu-mc`，均 `-D warnings` | 0 | 接入渲染后无警告；`wgpu-mc` 时钟改用 `web-time` 后原生与 wasm32 均通过 |
| `npm run wasm`、`npx tsc --noEmit`、`npx vite build`（`web-client/`） | 0 | 接入渲染后 wasm 20 MB（gzip 3.75 MB，debug 构建）；`pnpm install` 在 exFAT 上因无法建符号链接失败，改用 npm |

Kotlin 侧在 2026-11-03 未能完成构建（首次因 `assets-tool` 目录未创建失败，第二次因系统可用内存不足被终止）；2026-11-04 的结果见上一节。

## fork 方块状态 NBT 布局（2026-11-03）

在 `minecraft-protocol/` 内执行，Java 25（GraalVM 25.1.3）。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---|---|---|
| `./gradlew :world-format:jvmTest` | 0 | 190 s | 146 个测试，0 失败、0 跳过；其中 `BlockStateNbtTest` 4 个 |
| `./gradlew :protocol-world:jvmTest :world-io:jvmTest :protocol-configuration-vanilla:jvmTest` | 1 | 908 s | `protocol-world` 10 个、`protocol-configuration-vanilla` 27 个全部通过；`world-io` 未运行 |
| `./gradlew :world-io:jvmTest`（D: 盘） | 1 | 327 s | 245 个测试，243 通过、2 失败、0 跳过；失败均为 `WorldDirectoryLockRegressionTest` 的硬链接用例 |
| 同一测试类，fork 克隆到 C: 盘（NTFS），`--tests ...WorldDirectoryLockRegressionTest` | 0 | 42 s | 6 个测试全部通过，含两个硬链接用例 |

| 环境问题 | 现象与处理 |
|---|---|
| D: 盘为 exFAT | 不支持硬链接，`Files.createLink` 报「函数不正确」；`world-io` 的硬链接锁测试需在 NTFS 上运行 |
| HeadlessMC 资源下载 | `:downloadHeadlessMcAssetReplacements` 依赖 `raw.githubusercontent.com`；网络不可达时 `world-io:jvmTest` 无法开始，跳过该任务也不行 |
| Git Bash `curl` | schannel 报 `CRYPT_E_NO_REVOCATION_CHECK`（退出码 35），不代表主机不可达；PowerShell 与 Gradle 不受影响 |

未执行 JS、WasmJS、Native 测试；该改动不涉及压缩，默认布局写出的字节不变。

## 文档静态核对（2026-11-02）

| 检查／命令 | 退出码 | 结果与范围 |
|---|---|---|
| PowerShell 内联文档校验 | 0 | 9 篇文档、19 个本地链接、28 个源码行号引用；目标文件及非空行存在，索引覆盖全部主题 |
| 同一校验中的格式与迁移检查 | 0 | 无行尾空白，均以换行结束，无大段源码；根目录原稿已移除，目标文档位于 `docs/` |
| `git diff --check` | 0 | 已跟踪文件无空白问题；新增且未跟踪的文档由前述内联校验覆盖 |
| `git status --short` | 0 | 只有新增 `docs/` 和原有未跟踪 `minecraft-protocol/`；已跟踪源码及根 `README.md` 无修改 |
| `git -C minecraft-protocol status --short` | 0 | 无输出，fork 工作树干净 |

校验是临时只读命令，没有新增测试脚本。未执行 Cargo/Gradle 构建、Native 服务启动或浏览器验收；文档变更不代表运行组件已实现。

GraphFlow 当前仅提供 `gf_read`、`gf_edit`、`gf_exec`、`gf_macro`；已使用 `gf_read` 定位源码，未提供 `graphflow_context`、`graphflow_plan` 或 `graphflow_index`，因此未执行图谱刷新。

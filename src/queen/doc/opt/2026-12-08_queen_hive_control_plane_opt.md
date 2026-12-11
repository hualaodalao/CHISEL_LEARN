# Queen 控制面演进修改计划（源自 Hive 9.1）— 2026-12-08

## 0. 文档说明

### 0.1 来源与范围

来源：`src/hive/doc/2026-12-03_hive_core_control_plane_evolution.md` 第 9.1 节（Queen）、9.6 节（同期交付），以及其引用的 4.1、4.4、6.2 L0、第 8 节裁定。

范围：只覆盖 Queen 侧要改的点、现状位置、跨模块契约、决策裁定与实施计划；不改 WorkerBee/ForagerBee 实现。各项落地情况见 §1 与 §7。

### 0.2 章节导航

| 章节 | 内容 |
| :--- | :--- |
| §1 | 状态跟踪（修改项 / 决策项 / 待定项）。任何变更先更新这里 |
| §2 | 每个修改项「要改成什么」：需求、边界、验收标准 |
| §3 | 与 Score / WorkerBee / ForagerBee / SoC 的契约 |
| §4 | 决策裁定结果 D-1..D-17 |
| §5 | 实施计划：现状代码位置、实施步骤、修改点、验收点、风险 |
| §6 | 实施约束 C-1..C-7（多数要写进 ISA 或与集成方对齐） |
| §7 | 本文档自身的变更记录 |

### 0.3 状态词表与更新规则

状态词表（§1 各表只用这些值）：

| 状态 | 含义 |
| :--- | :--- |
| `机制 TBD` | 需求与边界已定，整体机制未定，需单独行动计划 |
| `待实施` | 决策与计划已定，RTL 未动 |
| `进行中` | RTL / spec 正在改 |
| `待验证` | RTL 已改完，验收点未全绿 |
| `已完成` | 验收点全绿且已合入 |
| `阻塞` | 依赖外部确认，不能开工 |
| `暂缓` | 明确推迟，不在本轮 |
| `范围限定` | 明确不改，仅作边界声明 |

更新规则：

1. 任何一项状态变化，先改 §1 对应行的「状态」「最后更新」「下一步 / 备注」，再改正文。
2. 决策结论变化：同时更新 §1.2 与 §4。
3. 新增未决事项进 §1.3；新增实施约束进 §6，并在 §1.3 留一行指向。
4. 每完成或变更一项，在 §7 追加一行（日期 + 内容）。
5. 未完成项必须写「下一步」，不留空。

## 1. 状态跟踪

### 1.1 修改项跟踪

| 编号 | 修改项 | 期次 | 同期依赖 | 状态 | 计划 | 最后更新 | 下一步 / 备注 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| Q-2 | QRD 出错也应答，回 `0xdeadbeef`，错误走中断 | P2 | S-2 | 已完成（Queen 侧） | §5.3 | 2026-12-09 | RTL 已合入（`73b424a`），三份文档的读错误写回描述已同步；S-2 由 Score 侧自行修改 |
| Q-3 | 指令队列从片上 FIFO 改为内存队列（按 endpoint 分 GEMM/DMA 两条）；访存口升 AXI4（可选 AXI5 ATOP） | P3 | S-3、S-4（按需） | 已完成（Queen 侧） | §5.4 | 2026-12-09 | 阶段 A–G 全部落地：`QueenCmdQueueMem` ×2 接入 `QueenDsaDecoder`、`QueenMemArbiter` 三主口两级仲裁、`0x70..0x78` 寄存器与 fault kind=5 code 0/1、QRD 在途表按系统内总数准入（阶段 E）、三份文档同步（阶段 G）。**D-8 越权（`SRC_ALLOW`）转为远期规划（2026-12-11 裁定）**：`numSources` 与 `QueenIssue.source` 均不存在，`cap = 0` 时队列表现为「不准入」，没有越权 fault；待 Queen 需要支持多 core 接入时再做。剩余待落实：§6 C-7（与 coralnpu_google 的顶层端口对齐，属 Score 侧集成，不在本仓范围） |
| Q-4 | SCHED 事件区加 APB4 从口，只开放置位 | P4 | 无 | 已完成（Queen 侧） | §5.5 | 2026-12-09 | 新增 `QueenEventSlave`（APB4 从口，只解码 `0x40..0x5F` 写 1 置位、PSTRB 掩码、读与窗外写回 `PSLVERR` 且无副作用），`QueenTop` 新增 `eventApb` 端口并把它的置位作为第三个置位源并入 `QueenSyncState`（`io.remote`，与本地清零同拍时逐位取置位优先，flush 仍清零）；`spec.md` 升 `v9.0.0`（QN-F036）、`queenISA.md`/`queenHarewareInterface.md` 同步；`*Queen*` 194 项全绿 |
| Q-5 | 指令按 endpoint 进队列；`POLL_EQ`、`ATOMIC_RMW`、`SIGNAL_*` 的 endpoint 合法性放开 | P3 | S-6 | 已完成（Queen 侧） | §5.6 | 2026-12-11 | 新增 `QueenEndpointSync`（每端点一套执行点，接在队列读侧与 `QueenEndpointCtrl` 之间）；`QueenDsaDecoder` 放开 `POLL_EQ`(6)/`ATOMIC_RMW`(8) 为 GEMM/DMA、`SIGNAL_*`(3/4) 为三端点；`QueenSchedCtrl` 剥离 `POLL_EQ`/`ATOMIC_RMW` 并删除 `0x02`/`0x03`，保留 `SIGNAL_*` 执行；`QueenSyncState.io.sw` 改三路、`remote` 之外的 timeline 冲突报 kind=2；`0x300..0x3FF` 队列侧窗口落地（当前 RTL 只有 `0x300+0x10q`/`0x301+0x10q` 的 poll 配置）；两条队列共用一个 `QueenMemMaster`（`RRArbiter` + `pollOwner`）。**2026-12-11 裁定**：poll 配置搬回 SCHED `0x02..0x05`（Q-6 待实施），窗口整段改由 `QueenLoopReplay` 接管。S-6 由 Score 侧自行修改 |
| Q-6 | 循环机制（每轮给参与寄存器加步长再 `RUN`） | P3 | Q-3、Q-5 | 已完成（Queen 侧，2026-12-11） | §5.7 | 2026-12-11 | 独立计划 `doc/opt/2026-12-11_queen_loop_mechanism_opt.md` 已实施：新增 `QueenLoopReplay`（GEMM/DMA 各一个，接在队列读侧与 `QueenEndpointSync` 之间）、`QueenLoopReplaySpec`（8 项）、`QueenConfig.loopParticipants`（默认 4，`require(1..16)` 且 `<= qrdDepth`）、fault kind=6、SCHED `0x02..0x05`（poll 配置）与 `0x7A..0x7D`（循环状态/终止）；`QueenTopSpec` 补 6 项循环端到端；`queenISA.md` 新增第 19 章 |
| DEL-1 | 删除 SCHED 的 `IDLE` 寄存器（`0x6C`） | 由 Queen 定 | 无 | 已完成（Queen 侧） | §5.8 | 2026-12-09 | `QueenSchedCtrl` 删 `isIdle`/`rdLegal` 分支/数据 mux 分支与 `io.idleIn`，`QueenTop` 删 `idleIn` 驱动，`io.idle` 与 `flush.io.drained` 口径不变；`0x6C` 按保留地址处理（读 `err=1`/`data=0`）；三份文档同步；`*Queen*` 全量回归绿 |
| N-1 | `QRD` 的阻塞语义；`POLL_EQ`、`ATOMIC_RMW` 不产生 CPU 可见完成通知 | — | — | 范围限定 | §2.7 | 2026-12-08 | 明确不改 |

### 1.2 决策项跟踪

| # | 决策 | 状态 | 结论 | 落地 | 最后更新 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| D-1 | QRD 出错时 fault 与写回的上报时机 | 已裁定 | 同拍 | §5.3 步骤 3 | 2026-12-08 |
| D-2 | 队列内存通道形态 | 已裁定 | 内部两条独立通道（WorkerBee/GEMM、ForagerBee/DMA），对外复用**一个**口并内部仲裁；访存口升级为 **AXI4**，outstanding 受在途表深度约束（见 D-16） | §5.4 阶段 A | 2026-12-09 |
| D-3 | 内存访问仲裁 | 已裁定 | 队列内 `POLL_EQ`/`ATOMIC_RMW` 固定优先，其余（写侧、取指）RR；外层两条队列之间 RR | §5.4 阶段 A、§5.6 步骤 3 | 2026-12-08 |
| D-4 | 队列项粒度 | 已裁定（2026-12-10 修订） | 第一阶段整包；**第二阶段已落地**：打包成定长 32 字节包（16 bit 包头 + 240 bit 载荷，80/48 bit 两种定宽槽，最多 5 槽），`RUN`/`QRD` 槽当拍封口 | §5.4 阶段 B 第 6 条；`2026-12-10_queen_queue_item_packing_opt.md` | 2026-12-10 |
| D-5 | `RUN`/`QRD` 的应答时刻 | 已裁定 | 写侧收下即应答（`inst.fire` 语义不变）；`QRD` 由读侧执行后经 `asyncRd` 应答 | §5.4 阶段 B 第 4 条 | 2026-12-08 |
| D-6 | QRD 在途表分配时机 | 已裁定 | 仍在 accept 时分配；`qrdDepth` 成为系统内 QRD 总数上限 | §5.4 阶段 E | 2026-12-08 |
| D-7 | 队列基址/容量配置寄存器 | 已裁定（2026-12-10 修订） | `0x70..0x79`（`Q_BASE_*`/`Q_CAP_*`/`Q_PACK_TIMEOUT` RW、`Q_WPTR_*`/`Q_RPTR_*`/`Q_OSTATE` RO），只能 QWR1 访问；容量单位是 32 字节的包、基址 32 字节对齐；新增 fault kind=5（code 0 队列访存错误 / 1 配置非法） | §5.4 阶段 F | 2026-12-10 |
| D-8 | 多 Score 越权检测 | 远期规划（2026-12-11） | **本轮不实施**：多 Score 越权检测推迟到 Queen 需要支持多 core 接入时再做，`SRC_ALLOW` 寄存器与 kind=5/code 2 本轮不落地，code 2 编号留空待其启用 | — | 2026-12-11 |
| D-9 | `POLL_INTERVAL`/`POLL_TIMEOUT` 归属 | 已裁定（2026-12-11 修订） | 每端点一份，落在 **SCHED** `0x02+2q`（`POLL_INTERVAL`）/ `0x03+2q`（`POLL_TIMEOUT`），q=0 GEMM / 1 DMA；poll 是初始化期静态配置、不该占 DSA 侧地址段，故从队列侧窗口 `0x300+0x10q` 搬回 SCHED（`0x02..0x05` 落在 `QWR2` 的 6 位范围内）。**待实施**：当前 RTL 仍在队列侧窗口 | §5.6 步骤 3–5 | 2026-12-11 |
| D-10 | `QueenSyncState.io.sw` 多源合并 | 已裁定 | 三路输入；event 同组按位或后沿用置位优先；timeline 自增按次累加，同拍多路显式赋值同一 timeline 时抑制更新并报 kind=2 | §5.6 步骤 6 | 2026-12-08 |
| D-11 | 删除 `0x6C` 后的读行为 | 已裁定 | 报 `err=1`、`data=0`（与「其余地址读回 err」一致） | §5.8 步骤 4 | 2026-12-08 |
| D-12 | Q-4 从口协议 | 已裁定 | **APB4**（复用 `src/utils/bus/amba4/apb`），32 位地址/数据，只解码 `0x40..0x5F` 写 1 置位，其余地址 `PSLVERR` | §5.5 | 2026-12-08 |
| D-13 | 循环控制寄存器定义 | 已裁定（仅边界，2026-12-11 两次修订地址段） | 循环参数在 Queen 内部窗口**独立成段** `0x300..0x33F`（GEMM，块基址 `0x300`）/ `0x340..0x37F`（DMA，块基址 `0x340`），每队列 64 地址，`0x380..0x3FF` 保留；poll 配置已搬回 SCHED（见 D-9），窗口整段归 `QueenLoopReplay`；目标设备地址必须 `< 0x300`；循环体由 **16 个步进项**（只 `QWR1`，循环控制器自发 `QRD` 读回累加再写出，长度字段 `LOOP_NSTEP`）+ **4 个原始槽**（只 `QCTRL`，长度字段 `LOOP_NRAW`）描述，**寄存器顺序即发射顺序**，不缓存循环体。**整体机制 TBD**，见 T-1 | §5.7 | 2026-12-11 |
| D-14 | `ATOMIC_RMW` 的原子语义 | 已裁定（2026-12-09 修订） | `QueenConfig.extAtomic`：`true` 时访存口带 AXI5 ATOP 直接交外部执行，`false` 时 Queen 自行先读后写；两条路径都支持 `ADD`/`CLR`/`SET`/`SWAP`。**不做 `CAS`**：`ATOMIC_RMW` 只有 `rs1`（地址）与 `rs2`（操作数）两个源寄存器，CAS 的第二个操作数没有来源，故 `aux=2'b11` 定为 `SWAP`（无条件覆盖，AXI5 AtomicSwap），不新增寄存器、不改指令编码 | §5.4 阶段 A 第 6 条 | 2026-12-09 |
| D-15 | 每队列 poll/循环配置寄存器位置 | 已裁定（2026-12-11 修订） | 循环控制器在 **Queen 队列侧**实现并拦截 `0x300..0x3FF`（该段是 DSA 侧寄存器空间、只是由 Queen 实现，设备不得占用），`QueenLoopReplay` 是唯一归属者；poll 配置已裁定搬回 SCHED `0x02..0x05`（D-9），不再占该段；文档须写明该段由 Queen 占用 | §5.6 步骤 4、§5.7 | 2026-12-11 |
| D-16 | AXI4 位宽与 outstanding | 已裁定（2026-12-09 修订） | 数据位宽默认 256（`QueenConfig.memDataBits`）；`POLL_EQ`/`ATOMIC_RMW` 位宽对不上时走 32 位窄访问（`size = 2`、按地址低位给 `strb`）。**不新增 `memOutstanding`**：在途表每槽同时最多一笔总线事务，outstanding 结构性不超过 `memInflightDepth`（默认 8），队列模块接入后由队列侧在途写表另行约束 | §5.4 阶段 A 第 4–5 条 | 2026-12-09 |
| D-17 | 写侧已 accept 指令写内存失败的恢复 | 已裁定 | 软件接受中断恢复（kind=5/code 0），写入 `queenISA.md` 软件约定 | §5.4 阶段 F 第 5 条 | 2026-12-08 |
| D-18 | AXI5 ID 与响应退休规则 | 已裁定（2026-12-09） | 读与内部读-改-写固定用 ID 0（靠 AXI「同 ID 按序返回」配对）；每笔在途原子事务用唯一 ID = 在途表槽号 + 1，槽在整笔退休前不复用，故既满足「多笔在途原子不得共用 ID」，也满足「原子 ID 不得与在途非原子事务相同」。响应按 ID 路由回槽位，**退休严格按请求序**；后发的同地址命令要等前一笔同地址事务完成才发；一笔写只要 AW/W 有一个通道已握手，就必须先把另一通道发完（AXI4 要求 W 跟随 AW 顺序） | §5.4 阶段 A 第 7 条 | 2026-12-09 |
| D-19 | 队列流量的 ID 段 | 已裁定（2026-12-09） | 方案 a：队列的写与取指共用**一个固定 ID = `memInflightDepth + 1`**，与原子 ID 段（`1..memInflightDepth`）及读/内部读-改-写的 ID 0 都不重叠；段内不做逐项唯一 ID、不需要 ID 池，靠同 ID 保序用发出序 FIFO 配对（在途写表因此退化为 FIFO）；`QueenConfig.memIdWidth` 改为 `log2Ceil(memInflightDepth + 2)` | §5.4 阶段 B 第 1、8 条 | 2026-12-09 |
| D-20 | 队列读侧取指粒度 | 已裁定（2026-12-10 修订） | 在途读深度改为可配的 `QueenConfig.queueReadOutstanding`（默认 8，`require(1..64)`），按包序取已提交包，读包缓冲深度随之放大；**不做乱序预取**（T-5 于 2026-12-11 裁定不做：保持同一 ID，SoC 侧顺序返回） | §5.4 阶段 B 第 9 条；`2026-12-10_queen_queue_item_packing_opt.md` §4 | 2026-12-11 |
| D-21 | poll/atomic 固定优先的防饿死 | 已裁定（2026-12-09） | 严格按 D-3 固定优先，**不加硬件保底**；`POLL_INTERVAL` 下限由软件保证并写入 `queenISA.md`（见 §6 C-8） | §5.4 阶段 B 第 10 条 | 2026-12-09 |

### 1.3 待定 / 阻塞跟踪

| # | 事项 | 类型 | 状态 | 需要谁 | 下一步 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| T-1 | Q-6 循环机制整体方案（循环体定位、层数、每层项数、前馈 vs 读回、触发细节、合法性检查、flush 行为、验收点） | 机制 | 已落地（2026-12-11） | Queen | `doc/opt/2026-12-11_queen_loop_mechanism_opt.md` 已按九项裁定实施完成；本文件只保留 D-13/D-15 的边界（§5.7） |
| T-2 | 队列项写入内存的格式 | 优化 | **已落地（2026-12-10）** | Queen | 已由 `2026-12-10_queen_queue_item_packing_opt.md` 落地：32 字节包 + 16 bit 包头 + 80/48 bit 定宽槽（最多 5 槽）、凑满/放不下/`cnt==5`/剩余<48 bit/`RUN` 或 `QRD`/超时封口、新增 `0x79 Q_PACK_TIMEOUT`、容量单位改包、基址对齐放宽到 32 字节；`*Queen*` 214 项全绿 |
| T-3 | AXI5 ATOP 编码与 SoC 支持情况 | 集成 | 已裁定（2026-12-09） | Queen | 按 AXI5 协议实现即可：编码见 §6 C-2；集成时只需核对 SoC 是否透传 `aw_atop` 及信号命名 |
| T-4 | `POLL_INTERVAL` 下限的 software 约定 | 约定 | 已落实（2026-12-09） | Queen | `queenISA.md` §13 已写明：poll/atomic 严格优先、无硬件保底，`POLL_INTERVAL` 下限由软件按「队列取指可容忍的最长等待」设定 |
| T-5 | 队列读侧是否预取（预取深度、乱序/顺序退休、flush 时丢弃已预取未消费项） | 优化 | **不做（2026-12-11）** | Queen | 不做乱序预取：队列读写共用固定 ID（D-19），SoC 侧按同 ID 顺序返回即可，无需新增机制；顺序 outstanding 已随 T-2 落地（`queueReadOutstanding`，默认 8） |

## 2. 修改项说明（需求与边界）

### 2.1 Q-2 QRD 出错应答（P2）

要改成：出错的读照样应答，数据回 `0xdeadbeef`，错误走中断；fault 状态寄存器保持可读（`0x68..0x6B`）。

要点：

- 哨兵值可能与合法读值撞（hwTag、swTag 是软件任选的 32 位），所以判错依据是 fault 状态寄存器，不是数据本身。
- 配套在 Score 侧（S-2）：`io.fault` 有效期间 Decode 挡住后续 Queen 指令，避免哨兵值算出的地址进 `RUN`。

验收：QRD 出错时 Score 立即完成，不必等 Queen 空闲。实施见 §5.3。

### 2.2 Q-3 指令队列改为内存队列（P3）

要改成：

- 写侧把收到的指令按 endpoint 写进对应队列的内存；各队列基址可配置。
- 读侧从内存取指令，之后的解码、端点控制、执行不变。
- 顺序规则：每条队列一对读写指针。内存写可能乱序返回，写指针不能在指令发出时更新。`RUN` 和 `QRD` 是边界：遇到其中一条，等截至该条（含该条）的写响应全部返回后才更新本队列写指针，读侧只在看到新指针后取这段指令。
- 写侧收下指令时给 Score 应答，供 ROB 项退休；`QRD` 由读侧执行后应答。
- flush 时清读写指针；未执行的指令只在内存里，片上没有要丢弃的副本。
- 多 Score 的越权检测配置寄存器由 Queen 定：`0x80 + s` `SRC_ALLOW[s]`（D-8，见 §5.4 阶段 F）。**2026-12-11 裁定为远期规划，本轮不做。**

不变：Score 到 Queen 的通路、ISA 编码、WorkerBee/ForagerBee。`RUN` 就是触发，不需要 doorbell。

裁定与方案（详见 §4、§5.4、§6）：

1. 内存访问仲裁：队列内 `POLL_EQ`/`ATOMIC_RMW` 固定优先，其余 RR；两条队列之间 RR（D-3）。
2. `RUN`/`QRD` 应答时刻：写侧收下即应答；`QRD` 由读侧执行后应答（D-5）。
3. 越权检测寄存器：`0x80 + s` `SRC_ALLOW[s]`（D-8）。**2026-12-11 裁定为远期规划，本轮不做。**
4. 队列基址/容量寄存器：`0x70..0x78`（D-7）；新增 fault kind=5。
5. 访存口：内部两条队列通道、对外一个 AXI4 主口，outstanding 可配（D-2）；数据位宽默认 256、outstanding 默认 16（D-16）。
6. 原子语义（D-14）：`QueenConfig.extAtomic` 决定走外部还是内部——`true` 时访存口带 AXI5 ATOP，原子直接交外部执行；`false` 时 Queen 自行「先读后写」。两种路径都支持 `ADD`/`CLR`/`SET`/`SWAP`（`CAS` 不做，见 D-14）。
7. 循环控制器在 **Queen 队列侧**实现并拦截 `0x300..0x3FF`，不转发给设备，也不占用 DSA 设备配置空间（D-15）；poll 配置已裁定搬回 SCHED `0x02..0x05`（D-9，2026-12-11）。

验收：Score 提前发指令不再受队列深度限制。

### 2.3 Q-4 SCHED 事件区总线从口（P4）

要改成：SCHED 加一个总线从口，只开放 `0x40..0x5F EVENT` 区的置位，写 1 置位；配置区不对远端开放。

要点：

- 远端置位与本地清零互不覆盖。现状 [QueenSyncState.scala:49](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSyncState.scala#L49) 已是「置位优先于清零」，远端置位要作为第三个置位源并入同一表达式，且不能被 `io.clear` 之外的路径吞掉。
- 生产方是一条普通 store，不需要新指令。
- 从口协议已定：APB4，32 位地址/数据（D-12）。

验收：对方核一条 store 置位本核事件，本地 `WAIT_EVENT` 不变。实施见 §5.5。

### 2.4 Q-5 指令按 endpoint 进队列（P3）

要改成：

- endpoint=GEMM/DMA 的指令进该端点的内存队列，由该队列的读侧按序执行；`POLL_EQ`、`ATOMIC_RMW`、`SIGNAL_EVENT`、`SIGNAL_TIMELINE` 不再经过单独的 SCHED 派发点。
- `POLL_EQ` 只阻塞所在队列，排在它后面的指令（含 `RUN`）等它，其他队列不受影响，超时中止后放行所在队列；`ATOMIC_RMW` 发出即放行。
- endpoint=SCHED 的指令（`SIGNAL_*` 写 SCHED、读写 SCHED 寄存器的 `QWR`/`QRD`、`FLUSH`、`TRACE_TAG`）照旧进 SCHED 自己的片上队列，不写进内存。
- event 与 timeline 状态仍全局一套，所有队列看到的一样。
- 合法性改为：`POLL_EQ`、`ATOMIC_RMW` 只接受 GEMM/DMA；`SIGNAL_*` 接受 GEMM/DMA/SCHED。编码不变。
- 每队列的 `POLL_INTERVAL`/`POLL_TIMEOUT` 落在 **SCHED** `0x02+2q`/`0x03+2q`（D-9，2026-12-11 修订；poll 是初始化期静态配置，软件必须在入队含 `POLL_EQ` 的队列命令之前写好）；循环参数放在 **Queen 队列侧**的寄存器窗口（`0x300..0x3FF`），由队列读侧拦截、不转发给设备；设备侧不需要改寄存器排布，但文档要写明该地址段由 Queen 占用（D-15）。
- 同步修改 `queenISA.md` 里「固定 SCHED」「阻塞 SCHED 派发点」的描述和非法编码清单。

必须与 S-6 同期：Score 侧 [HiveEncoding.illegal](file:///Users/wangliutailong/Qoder_Proj/coralnpu_google/hdl/chisel/src/coralnpu/hive/HiveEncoding.scala#L54) 的同步修改先于或晚于本条都会让合法的 `POLL_EQ`、`SIGNAL_EVENT` 被 trap 或非法编码进队列。

验收：一条队列里的 `POLL_EQ` 等待时，另一条队列的 `RUN` 照常执行；`SIGNAL_EVENT endpoint=GEMM` 在 GEMM 队列里按序执行；清 fault 的 `QWR1 endpoint=SCHED` 不被内存队列里未完成的 `POLL_EQ` 挡住。实施见 §5.6。

### 2.5 Q-6 循环机制（P3，已实施）

要改成：配置一次，每轮给参与循环的寄存器加步长再 `RUN`，直到轮数用完。Queen 不写死寄存器含义。

来源 4.4 比较过三种方案，推荐方向是：软件声明参与循环的寄存器偏移、各占几个字、各层步长；Queen 只做读出、加步长、写回、`RUN`。ISA 和设备都不变，Queen 侧代价是一张循环配置表。

已裁定的边界（D-9 / D-13 / D-15，必须保留，因为影响 Q-3 与 Q-5 的地址空间和执行点）：

- 循环参数寄存器在 Queen 内部窗口**独立成段** `0x300..0x33F`（GEMM，块基址 `0x300`）/ `0x340..0x37F`（DMA，块基址 `0x340`），`0x380..0x3FF` 保留；poll 配置已搬回 SCHED `0x02..0x05`，窗口整段归 `QueenLoopReplay`。只能由 QWR1 访问。
- 循环重写的目标设备地址必须 `< 0x300`，不得指向 Queen 内部窗口（避免循环地址配置改到别的配置）。
- 循环体由 **`loopParticipants` 个步进项**（默认 4，`require(1..16)` 且 `<= qrdDepth`；只 `QWR1`，循环控制器自发 `QRD` 读回累加再写出，长度字段 `LOOP_NSTEP`）+ **4 个原始槽**（只 `QCTRL`，长度字段 `LOOP_NRAW`）描述，**寄存器顺序即发射顺序**；循环控制器不缓存指令流循环体，也不缓存首轮读回值。原始槽允许 `FENCE`/`WAIT_*`/`SIGNAL_*`/`TRACE_TAG`/`POLL_EQ`/`ATOMIC_RMW`/`RUN`，禁止 `QRD`/`FLUSH`（写入时校验，非法报 kind=6/code 4）。
- 依赖 Q-3 的读指针语义与 Q-5 的端点同步执行点（原始槽里的 `POLL_EQ`/`ATOMIC_RMW` 按轮重放）。

**整体机制已实施**（2026-12-11）：循环体定位、层数、每层项数、前馈 vs 读回、触发细节、合法性检查、flush 行为与验收点见 `doc/opt/2026-12-11_queen_loop_mechanism_opt.md`；RTL 落在 `QueenLoopReplay.scala`，边界约束见 §5.7。

### 2.6 删除项（DEL-1）

删除 SCHED 的 `IDLE` 寄存器（`0x6C`，[QueenSchedCtrl.scala:14](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L14)、[:210](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L210)、[:224](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L224)）。已裁定删除，删除时机由 Queen 定。注意 [QueenSchedCtrl.scala:37](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L37) 的注释说明读 `IDLE` 的那条 QRD 不计入自身，删除时要一并处理这条语义。实施见 §5.8。

### 2.7 明确不改项（N-1）

- `QRD` 的阻塞语义：下一条 Queen 指令继续等写回。
- `POLL_EQ`、`ATOMIC_RMW` 不产生 CPU 可见完成通知。

## 3. 与其它模块的契约

| 对方条目 | 契约 |
| :--- | :--- |
| S-2 | QRD 出错立即完成：HiveQrdWriteback 收到应答就写回并解除 stale，删掉靠 Queen 空闲推断的逻辑；与 Q-2 同期 |
| S-3 | 出队放宽：`QWR`、非 RUN 的 QCTRL、`QRD` 不必等 ROB 最老；`SIGNAL_*` 与 RUN 保持最老。Q-3 落地后 `QWR` 的 ROB 项在 Queen 写侧接手时退休 |
| S-4 | 多 Score（按需）：每个 Score 一条到 Queen 的指令通路；队列按 endpoint 划分；越权检测在 Queen 侧（D-8 于 2026-12-11 裁定为远期规划，本轮不做） |
| S-6 | Decode 非法编码检查与 Q-5 同期 |
| W-1 / F-6 | WorkerBee / ForagerBee 加 APB3.0 调试从口，写的是 Queen 写的同一组寄存器；正常运行读设备寄存器不再用 `QRD` |
| S-5 | 搬运小核（scalar-only + Hive，只写 DMA 端点），按需；越权检测配置寄存器随 D-8 转为远期规划，本轮不落地 |
| SoC / 集成 | Queen 新增一个 AXI4 主口（默认 256 位、outstanding 16）；`extAtomic = true` 时同一端口带 AXI5 ATOP，SoC 需支持 ATOP |
| WorkerBee / ForagerBee | 设备寄存器地址段 `0x300..0x3FF` 由 Queen 队列侧占用（Queen 拦截、不转发），设备侧文档需声明不使用该段；设备寄存器排布本身不改 |

## 4. 决策裁定结果（2026-12-08）

来源文档列的 7 项待定与本文追加的 D-1..D-21 已全部裁定。状态与最后更新见 §1.2。

| # | 决策 | 裁定 | 落地位置 |
| :--- | :--- | :--- | :--- |
| D-1 | QRD 出错时 fault 与写回的上报时机 | 同拍 | §5.3 步骤 3 |
| D-2 | 队列内存通道形态 | 内部两条独立通道（WorkerBee/GEMM 队列、ForagerBee/DMA 队列），对外复用**一个**口并内部仲裁；访存口升级为 **AXI4**，outstanding 受在途表深度约束（见 D-16） | §5.4 阶段 A |
| D-3 | 内存访问仲裁 | 共用口：队列内 `POLL_EQ`/`ATOMIC_RMW` 固定优先，其余（写侧、取指）RR；外层两条队列之间 RR | §5.4 阶段 A、§5.6 步骤 3 |
| D-4 | 队列项粒度 | 第一阶段整包；第二阶段（2026-12-10）打包成定长 32 字节包：16 bit 包头 + 240 bit 载荷，80/48 bit 两种定宽槽，最多 5 槽 | §5.4 阶段 B 第 6 条；`2026-12-10` opt |
| D-5 | `RUN`/`QRD` 的应答时刻 | 写侧收下即应答（`inst.fire` 语义不变）；`QRD` 由读侧执行后经 `asyncRd` 应答 | §5.4 阶段 B 第 4 条 |
| D-6 | QRD 在途表分配时机 | 仍在 accept 时分配；`qrdDepth` 成为系统内 QRD 总数上限 | §5.4 阶段 E |
| D-7 | 队列基址/容量配置寄存器 | `0x70..0x79`（`Q_BASE_*`/`Q_CAP_*`/`Q_PACK_TIMEOUT` RW、`Q_WPTR_*`/`Q_RPTR_*`/`Q_OSTATE` RO），只能 QWR1 访问；容量单位是包、基址 32 字节对齐；新增 fault kind=5（code 0 队列访存错误 / 1 配置非法） | §5.4 阶段 F |
| D-8 | 多 Score 越权检测 | **远期规划**（2026-12-11 裁定：本轮不实施，待 Queen 需要支持多 core 接入时再做） | — |
| D-9 | `POLL_INTERVAL`/`POLL_TIMEOUT` 归属 | 每端点一份，落在 **SCHED** `0x02+2q`/`0x03+2q`（2026-12-11 修订，从队列侧窗口 `0x300+0x10q` 搬回） | §5.6 步骤 3–5 |
| D-10 | `QueenSyncState.io.sw` 多源合并 | 三路输入；event 同组按位或后沿用置位优先；timeline 自增按次累加，同拍多路显式赋值同一 timeline 时抑制更新并报 kind=2 | §5.6 步骤 6 |
| D-11 | 删除 `0x6C` 后的读行为 | 报 `err=1`、`data=0`（与「其余地址读回 err」一致） | §5.8 步骤 4 |
| D-12 | Q-4 从口协议 | **APB4**（复用 `src/utils/bus/amba4/apb`），32 位地址/数据，只解码 `0x40..0x5F` 写 1 置位，其余地址 `PSLVERR` | §5.5 |
| D-13 | 循环控制寄存器定义 | 仅裁定边界：循环参数独立成段 `0x300..0x33F`（GEMM）/ `0x340..0x37F`（DMA）、`0x380..0x3FF` 保留、目标设备地址 `< 0x300`、16 步进项 + 4 原始槽且寄存器顺序即发射顺序；**整体机制 TBD**（T-1） | §5.7 |
| D-14 | `ATOMIC_RMW` 的原子语义 | `QueenConfig.extAtomic`：`true` 时访存口带 AXI5 ATOP 直接交外部执行，`false` 时 Queen 自行先读后写；两条路径都支持 `ADD`/`CLR`/`SET`/`SWAP`。**不做 `CAS`**：`aux=2'b11` 定为 `SWAP`（无条件覆盖，AXI5 AtomicSwap），不新增寄存器、不改指令编码 | §5.4 阶段 A 第 6 条 |
| D-15 | 每队列循环配置寄存器位置 | 循环控制器放在 **Queen 队列侧**实现并拦截（`0x300..0x3FF`），不占用 DSA 设备配置空间、设备侧无需改排布；poll 配置已搬回 SCHED（2026-12-11）；文档须写明该段由 Queen 占用 | §5.6 步骤 4、§5.7 |
| D-16 | AXI4 位宽与 outstanding | 数据位宽默认 256；`POLL_EQ`/`ATOMIC_RMW` 走 32 位窄访问；不新增 `memOutstanding`，outstanding 结构性不超过 `memInflightDepth`（在途表每槽同时最多一笔总线事务） | §5.4 阶段 A 第 4–5 条 |
| D-17 | 写侧已 accept 指令写内存失败的恢复 | 软件接受中断恢复（kind=5/code 0），写入 `queenISA.md` 软件约定 | §5.4 阶段 F 第 5 条 |
| D-18 | AXI5 ID 与响应退休规则 | 读与内部读-改-写固定 ID 0；每笔在途原子事务用唯一 ID = 在途表槽号 + 1；响应按 ID 路由回槽位、退休严格按请求序；同地址后发者等前笔完成；AW/W 单通道已握手时先补完另一通道 | §5.4 阶段 A 第 7 条 |
| D-19 | 队列流量的 ID 段 | 队列写与取指共用固定 ID = `memInflightDepth + 1`，与原子 ID 段和 ID 0 都不重叠；不做逐项唯一 ID、不需要 ID 池；`memIdWidth` 改为 `log2Ceil(memInflightDepth + 2)` | §5.4 阶段 B 第 1、8 条 |
| D-20 | 队列读侧取指粒度 | 在途读深度 `queueReadOutstanding`（默认 8，`require(1..64)`），按包序取已提交包；不做乱序预取（T-5 于 2026-12-11 裁定不做） | §5.4 阶段 B 第 9 条；`2026-12-10` opt §4 |
| D-21 | poll/atomic 固定优先的防饿死 | 严格按 D-3 固定优先，不加硬件保底；`POLL_INTERVAL` 下限由软件保证（§6 C-8） | §5.4 阶段 B 第 10 条 |

## 5. 实施计划

### 5.1 通用约定

- 每项独立成一次改动；改 `src/queen/scala/main` 之前先核对本文对应小节与 §6 的约束。
- 验证命令：
  - 单个 spec：`CPATH=/opt/homebrew/include LIBRARY_PATH=/opt/homebrew/lib sbt -J-Xmx6G -J-Djava.io.tmpdir=/Users/wangliutailong/Qoder_Proj/Chisel_Learn/build/tmp "testOnly <Spec>"`
  - Queen 全量：同上，`-J-Xmx8G "testOnly *Queen*"`，判定看 `Tests: succeeded N, failed 0` 与 `All tests passed.`
  - RTL 发射：`sbt "runMain QueenElaborate"`（输出 `src/queen/verilog/`）
- 每项附「非目标零 diff」：清单之外的模块与 spec 文件 `git diff` 必须为空。

### 5.2 批次与合入顺序

| 批次 | 内容 | 依赖 |
| :--- | :--- | :--- |
| 1（P2） | Q-2 | 与 S-2 同期；与其它项无耦合 |
| 2（P3） | Q-3 + Q-5 | 与 S-3、S-6 同期；Q-5 的 endpoint 放开依赖 Q-3 的按端点队列；`extAtomic = true` 的 ATOP 路径依赖 utils 增加 ATOP 字段与 SoC 支持 |
| 3（P3） | Q-6 | 已实施（2026-12-11，T-1）；依赖 Q-3 的读指针语义与 Q-5 的端点同步执行点 |
| 4（P4） | Q-4 | 独立 |
| 任意 | DEL-1 删除 `IDLE` 寄存器 | 独立 |

### 5.3 Q-2 QRD 出错应答（P2）

现状：

- [QueenQrdTracker.scala:77](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenQrdTracker.scala#L77) `writeBack = head.rdIndex =/= 0.U && !headResp.err`：出错就不写回，[:79-81](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenQrdTracker.scala#L79) 的 `asyncRd` 不置位，[:84](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenQrdTracker.scala#L84) 的 `pop` 立即出队，[:85](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenQrdTracker.scala#L85) 报 `rdError`。
- flush 的 dummy 响应已是 `0xdeadbeef` 且 `err=0`（[:73-75](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenQrdTracker.scala#L73)）。
- 顶层 kind=4 的 fault 源与中断已存在（[QueenTop.scala:166-168](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L166)、[:190-191](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L190)），fault 状态寄存器 `0x68..0x6B` 只读可访问（[QueenSchedCtrl.scala:209](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L209)、[:213-217](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L213)）。

实施步骤：

1. `QueenQrdTracker`：`writeBack` 改为只判 `head.rdIndex =/= 0.U`（去掉 `!headResp.err`）。
2. `io.asyncRd.bits.data` 改为 `Mux(headResp.err, sentinel, headResp.data)`，`sentinel` 复用 `dummyResp.data`（`0xdeadbeef`），不新增常量。
3. `io.rdError` 判定保持 `pop && headResp.err && !io.flushing`。改后 `pop` 要等 `io.asyncRd.ready`，所以 rdError 与写回同拍出现（裁定 D-1：同拍上报即可）。
4. `rd=x0` 且 `err` 的路径不变：不写回、仍报 rdError、立即出队。
5. 顶层不动。
6. 与 S-2 同一批合入。

修改点：

| 文件 | 改动 |
| :--- | :--- |
| `QueenQrdTracker.scala` | `writeBack` 去掉 err 排除；`asyncRd.bits.data` 加 sentinel mux |

验收点：

- `QueenQrdTrackerSpec` 新增用例：
  1. `err=1`、`rd≠x0` → `asyncRd.valid` 且 `data=0xdeadbeef`，同拍 `rdError.valid`，entry 出队；
  2. `err=1`、`rd=x0` → 不写回、`rdError.valid`、entry 出队；
  3. flush dummy → 仍回 `0xdeadbeef` 且不报 rdError；
  4. err 响应跨端点乱序到达时退休顺序不变。
- `QueenTopSpec`：kind=4 fault 置位、`faultIrq` 拉起、`0x68..0x6B` 仍可读。
- 回归：现有 QRD 顺序/flush 用例与 `*Queen*` 全量绿。
- 非目标零 diff：`QueenDsaDecoder`、`QueenSchedCtrl`、`QueenEndpointCtrl`、`QueenDsaAdapter`、`QueenSyncState`、`QueenMemMaster`、`QueenFlushCtrl` 及其 spec 无 diff。

风险：Score 侧若不同步 S-2（仍靠 Queen 空闲推断），出错的 QRD 会被重复完成或挂死，故必须同期。

实施记录（2026-12-09）：步骤 1–5 已落地，`QueenQrdTracker` 的 `writeBack` 只判 `rdIndex =/= 0.U`、`asyncRd.bits.data` 按 `headResp.err` 取哨兵值；`QueenQrdTrackerSpec` 参考模型同步并新增「哨兵写回与 rdError 同拍」「背压下两者一起等待」「flush dummy 回哨兵且不报 rdError」三例，`QueenTopSpec` 与 `QueenConfigPathSpec` 的读错误用例改为期望哨兵写回；`*Queen*` 全量 167 项通过。步骤 6（S-2 同期）不在本仓范围。

### 5.4 Q-3 指令队列改为内存队列（P3）

已裁定（D-2..D-6、D-14、D-16、D-18）：内部两条独立通道（GEMM/WorkerBee 队列、DMA/ForagerBee 队列），对外复用**一个** AXI4 主口并由内部仲裁；数据位宽默认 256、outstanding 不超过 `memInflightDepth`（默认 8）；第一阶段队列项按整包；`RUN`/`QRD` 应答时刻按 D-5；QRD 槽仍在 accept 时分配；原子语义按 `extAtomic` 走 AXI5 ATOP 或 Queen 内部读-改-写；ID 与退休规则按 D-18。

阶段 A：通道与仲裁结构（步骤 4–7 已落地，2026-12-09；步骤 1–3 的两条队列与两级仲裁随阶段 B/C 落地）

1. 每条队列自持写侧、读侧与在途表；对外一个 AXI4 主口，复用 `src/utils/bus/amba4/axi` 的 `Axi4`/`Axi4Config`（`Axi4Config` 已带 `readIssuingCapability`/`writeIssuingCapability`），不新写总线。
2. 队列内仲裁：`POLL_EQ`/`ATOMIC_RMW` 固定优先，其余（写侧、读侧取指）之间 RR。
3. 外层两条队列之间 RR 仲裁到 AXI4 主口。
4. outstanding（D-16）：**不新增 `memOutstanding`**。在途表每槽同时最多一笔总线事务，故 outstanding 结构性不超过 `memInflightDepth`（默认 8），准入仍按 `memInflightDepth`。`QueenConfig` 改为提供 `memIdWidth = log2Ceil(memInflightDepth + 2)`（ID 0 留给读与内部读-改-写，队列流量用 `queueAxiId = memInflightDepth + 1`）与 `memAxiConfig`（`useAtop = extAtomic`）。队列模块（阶段 B）接入后，队列侧在途写表另行约束总在途量。
5. 位宽与访问粒度（D-16）：`QueenConfig.memDataBits` 默认 256（可选 32/64/128/256/512/1024）；队列项 64 字节 = 2 beat；`POLL_EQ`/`ATOMIC_RMW` 目标只有 32 位，走窄访问（`len = 0`、`size = 2`、按地址低位给 `strb`），位宽对不上时不再补齐整拍。
6. 原子路径（D-14）：`QueenConfig.extAtomic`（默认 `false`）在例化时决定访存口形态：
   - `extAtomic = true`：访存口带 AXI5 ATOP，`ATOMIC_RMW` 直接编码成 ATOP 事务交外部执行；utils 的 `Axi4Config` 加 `useAtop`（`aw.atop: UInt(6.W)`，AXI4 模式下不驱动），已在 `src/utils/bus/amba4/axi` 落地。`ADD`/`CLR`/`SET` 用 AtomicStore（不需要返回数据），`SWAP` 用 AtomicSwap；编码按 AXI5 协议，取值见 §6 C-2。
   - `extAtomic = false`：Queen 自行「先读后写」——先发 READ，回数据后按 op 计算再发 WRITE；`SWAP` 不需要旧值，直接发 WRITE。
   - `QueenMemOp` 增加 `ATOMIC_SWAP`；`ATOMIC_RMW` 的 `aux=2'b11` 由 Reserved 改为 `SWAP`（`queenISA.md`、`spec.md` QN-F022 同步）。**不做 `CAS`**：指令只有 `rs1`/`rs2` 两个源寄存器，第二操作数没有来源。
   - 内部读-改-写不是原子的：软件需保证目标地址在 RMW 期间不被其它主机并发写（见 §6 C-1）。
7. ID 与响应退休（D-18）：
   - 读（`POLL_EQ`）与内部读-改-写的读/写一律用 ID 0，靠 AXI「同 ID 按序返回」用发出序 FIFO 配对；每笔在途原子事务用唯一 ID = 在途表槽号 + 1，槽在整笔退休前不复用，因此既满足「多笔在途原子不得共用 ID」，也满足「原子 ID 不得与在途非原子事务相同」。
   - 响应按 ID 路由回槽位，**退休严格按请求序**（`rdData`/`err` 只在队头退休时给出），所以 `POLL_EQ` 看到的一定是排在它前面的 `ATOMIC_RMW` 落地之后的值。
   - 同地址保护：某槽在发命令前，若在途表里更早的同地址条目尚未完成，则本槽不发；这保证后发读一定晚于前发原子。
   - AW/W 配对：一笔写只要有一个通道已握手，就必须先把另一个通道发完，期间不再发别的写命令（AXI4 要求 W 数据跟随 AW 地址顺序）。
   - `drop`（flush）期间停止发新命令，把未发出的条目直接退休，并抑制 `rdData`/`err` 输出。

阶段 B：新增 `QueenCmdQueueMem`（GEMM/DMA 各一实例）

1. 状态：写指针、已提交写指针、读指针、在途写表、基址与容量配置。**在途写表按 D-19 退化为发出序 FIFO**：队列写用固定 ID，AXI 保证同 ID 的 B 响应按发出序返回，因此不需要按 tag 乱序收齐。
2. 接口：上游 `in: Decoupled(Vec(L, Valid(QueenDsaCommand)))`、下游 `out` 同形（整包粒度 ⇒ `QueenEndpointCtrl`/`QueenDsaAdapter` 零改动）、AXI4 侧写/读请求与响应、`flush`、`idle`、配置口。
3. 边界规则：遇到 `RUN` 或 `QRD` 时，等截至该条（含该条）的写响应全部返回后才更新本队列写指针；读侧只在写指针更新后取该段。
4. 应答（D-5）：写侧收下即应答 Score（`inst.fire` 语义不变，Score 侧无需改动）；`QRD` 由读侧执行后经 `asyncRd` 应答。
5. flush：清读写指针与在途表；flush 期间上游仍 `ready=1` 接受并丢弃（与现状一致）。
6. 队列项格式（第一阶段整包）：定长 64 字节——lane i 占 12 字节（`inst`/`rs1`/`rs2` 各 4 字节），偏移 48 处 4 字节 `valid` 掩码，其余保留。**第二阶段（D-4 优化，T-2）已于 2026-12-10 落地为定长 32 字节包**：16 bit 包头（bit `2k` = 槽 k 有效、bit `2k+1` = 槽 k 类型，`k = 0..4`，bit `[15:10]` 恒 0，有效位构成前缀）+ 240 bit 载荷，槽宽只有 80（双操作数）与 48（单操作数或仅 rd）两种，槽 k 起始位 = `16 + Σ_{j<k} 槽宽(j)`。封口条件：凑满、下一槽放不下、`cnt == 5`、剩余不足 48 bit、槽是 `RUN` 或 `QRD`（当拍立即封口），或等满新增的 `0x79 Q_PACK_TIMEOUT`（8 bit，两队列共用，复位 8，0 = 不等待）。32 字节在默认 256 位总线上是 **1 beat**（`awlen=0`/`arlen=0`）。**基址要求 32 字节对齐**；容量 `Q_CAP_*` 的单位相应改为包，`cmdRingDepth` 默认 16 → 32 以保持 1 KB。详见 `2026-12-10_queen_queue_item_packing_opt.md`。
7. 不为循环机制做任何实现：只在 Queen 内部窗口预留 `0x300..0x33F`（GEMM）/ `0x340..0x37F`（DMA）地址段；读指针回退能力等循环计划确定后再评估。机制见 `2026-12-11_queen_loop_mechanism_opt.md`（待批）。
8. ID（D-19）：队列的写与取指共用**一个固定 ID**，取值 `memInflightDepth + 1`，与原子 ID 段（`1..memInflightDepth`）和读/内部读-改-写的 ID 0 都不重叠；`QueenConfig.memIdWidth` 相应改为 `log2Ceil(memInflightDepth + 2)`，`memAxiConfig.idWidth` 同步。队列内部不做逐项唯一 ID、不需要 ID 池。
9. 取指粒度（D-20）：**2026-12-10 修订**为在途读深度 `QueenConfig.queueReadOutstanding`（默认 8，`require(1..64)`）：指针分离为 `reqPtr`/`rptr`/`cwptr`，发 AR 条件为 `reqPtr =/= cwptr && rdInflight + 读包缓冲占用 < queueReadOutstanding`，读回的包按槽序重组成前缀有效的 4-lane 组；不做乱序预取（T-5 于 2026-12-11 裁定不做）。
10. 优先级（D-21）：`POLL_EQ`/`ATOMIC_RMW` 严格固定优先于队列写侧与取指，不加防饿死保底；`POLL_INTERVAL` 下限由软件保证（写入 `queenISA.md`）。

阶段 C：`QueenDsaDecoder` 替换两条片上 FIFO

1. 删掉 [QueenDsaDecoder.scala:64-80](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L64) 的两条 `Queue(..., useSyncReadMem = true, hasFlush = true)`，换成两个 `QueenCmdQueueMem` 实例。
2. 准入（[:83-86](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L83)）由 `io.count` 改为「配置容量 − 未提交项数」；保留「本拍释放的槽可被本拍接受的命令预约」的等价语义。
3. flush 由 `io.flush.get := io.flushStart`（[:77-78](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L77)）改为清指针。
4. `io.idle`（[:200-201](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L200)）纳入队列模块 idle（含在途写）。
5. `emptyRun`/`openGroup`（[:106-107](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L106)、[:180-186](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L180)）语义不变：仍按 lane 序在 accept 时折叠，`RUN` 的 trap 仍精确。
6. 越权检查加在 accept 路径（见阶段 F 第 2 条）。**本轮不实施**（D-8 于 2026-12-11 裁定为远期规划）。

阶段 D：`QueenTop` 接线与 flush/idle 语义

1. 新增 AXI4 主口端口（[QueenTop.scala:17-49](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L17)）；`QueenMemMaster`（[:86-91](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L86)）已升级为 AXI4 主口前端（`extAtomic = true` 时同一端口带 ATOP 字段，D-14），响应顺序按 D-18 处理。**本阶段剩余**：把两条队列的内存访问纳入该主口的两级仲裁。
2. `io.idle` 与 `flush.io.drained`（[:107-110](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L107)、[:119](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L119)）纳入队列模块 idle，否则 flush 会在在途写未收齐时 ack。
3. `flush.io.disturb`（[:121-123](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L121)）纳入队列内存响应（属总线响应扰动）。
4. 端点控制与适配链路（[:76-81](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L76)）形状不变。

阶段 E：QRD 在途表（裁定 D-6：仍在 accept 时分配）

1. 分配时机不变（[QueenDsaDecoder.scala:157-177](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L157)），因此 `qrdDepth`（默认 16）成为「系统内 QRD 总数（已入队未执行 + 执行中）」的上限，准入 `qrdRoom` 照旧按 accept 计数。
2. 依据：QRD 已裁定只用于调试（来源第 8 节第 8 条），16 足够；trap 精确性不受影响（合法性仍在 accept 判定）。
3. 读侧执行 QRD 后响应仍按程序序退休；跨队列乱序由 `QueenQrdTracker` 现有三路 fifo 处理，无需改动。
4. 若后续把 QRD 用于正常运行，需重新评估分配时机与 `qrdDepth`。

阶段 F：配置寄存器（D-7）；D-8 越权寄存器于 2026-12-11 裁定为远期规划，下文 2–4 条中与越权相关的部分本轮不实施

1. SCHED 寄存器空间新增下列寄存器。**只能由 QWR1 访问**：QWR2 的 `regBase` 只有 6 位（[QueenDsaAdapter.scala:89](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaAdapter.scala#L89)），只覆盖 `0x00..0x3F`。

| 地址 | 名称 | 读写 | 说明 |
| :--- | :--- | :--- | :--- |
| `0x70` | `Q_BASE_GEMM` | RW | 队列基址（字节，32 位；低 6 位必须为 0，即 64 字节对齐） |
| `0x71` | `Q_BASE_DMA` | RW | 同上 |
| `0x72` | `Q_CAP_GEMM` | RW | 容量（包数；0 = 禁用该队列，该端点 lane 的 `ready` 恒 0） |
| `0x73` | `Q_CAP_DMA` | RW | 同上 |
| `0x74` | `Q_WPTR_GEMM` | RO | 已提交写指针（条目序号，调试用） |
| `0x75` | `Q_WPTR_DMA` | RO | 同上 |
| `0x76` | `Q_RPTR_GEMM` | RO | 读指针（调试用） |
| `0x77` | `Q_RPTR_DMA` | RO | 同上 |
| `0x78` | `Q_OSTATE` | RO | 在途写计数与队列空标志（调试用；正常运行不轮询） |
| `0x80 + s` | `SRC_ALLOW[s]` | — | **本轮不实施**（D-8 远期规划，待多 core 接入时启用） |

2. 越权处理：**本轮不实施**（2026-12-11 裁定为远期规划，待 Queen 需要支持多 core 接入时再做）。`QueenConfig` 没有 `numSources`、`QueenIssue` 没有 `source` 字段，无从判定；当前语义是「`Q_CAP_* = 0` 时该队列不准入」，即 CPU 会一直等 `ready`，没有「丢弃并报 kind=5/code 2」。
3. 顺序约定：这些寄存器在 SCHED 空间，与 GEMM/DMA 队列之间**没有顺序保证**（QWR/QRD 走 SCHED 通路，队列指令走各自端点队列），因此软件必须在该队列发第一条指令之前完成基址/容量配置；运行中改配置需要软件自行保证队列已空。`queenISA.md` 需写明这条约定。
4. 新增 fault kind=5「指令队列」（`faultKindWidth = 3`，kind 0..4 已用，5 空闲）：
   - code 0：队列内存读写总线错误；
   - code 1：队列配置非法（基址未对齐、容量越出地址空间）；
   - code 2：留空（原定越权，D-8 远期规划，本轮不用）。
   - endpoint：0 = GEMM 队列、1 = DMA 队列、3 = SCHED（配置类）。
5. 写侧已 accept 的指令若在内存写阶段失败，Score 侧 ROB 项已退休，只能靠 kind=5/code 0 中断恢复（D-17：软件接受中断恢复），需在 `queenISA.md` 写明这条软件约定。
6. `QueenConfig.cmdRingDepth`（[QueenConfig.scala:10-11](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenConfig.scala#L10)、[:26](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenConfig.scala#L26)）语义改为内存队列容量或删除，`require` 同步。
7. `QueenConfig` 新增 `memDataBits`（默认 256）、`extAtomic`（默认 `false`）、`memIdWidth`/`memAxiConfig`（`require` 同步）；不新增 `memOutstanding`（D-16）。

阶段 G：文档

1. `spec.md`、`queenHarewareInterface.md` 更新队列结构、AXI4（+ 可选 ATOP）端口、仲裁、时序、容量与 flush 语义；`queenISA.md` 补 kind=5、「写侧应答即退休」的软件约定、`extAtomic = false` 时目标地址不得被并发写的约定。

修改点：

| 文件 | 改动 |
| :--- | :--- |
| 新增 `QueenCmdQueueMem.scala` | 内存队列：指针、在途写表、边界提交、配置口 |
| `QueenDsaDecoder.scala` | 两条 `Queue` → `QueenCmdQueueMem`；准入、flush、idle |
| `QueenMemMaster.scala` | 32 位单通道 → AXI4 主口前端（已落地）；`ATOMIC_SWAP`；`extAtomic` 双路径（ATOP / 读-改-写）；D-18 的 ID、退休、同地址保护与 AW/W 配对 |
| `QueenConfig.scala` | `cmdRingDepth` 语义/删除；新增 `memDataBits`、`extAtomic`、`memIdWidth`、`memAxiConfig`（不新增 `memOutstanding`） |
| `QueenTop.scala` | AXI4 主口端口（可选 ATOP）、两级仲裁、idle/drained/disturb、kind=5 fault 源 |
| `QueenSchedCtrl.scala` | 新增 `0x70..0x79` 寄存器区与读写合法性 |
| `src/utils/bus/amba4/axi/Axi4.scala` | `Axi4Config` 新增 `useAtop`，`Axi4Aw` 新增可选 `atop: UInt(6.W)`（AXI4 模式不驱动） |
| 新增 `QueenCmdQueueMemSpec.scala` | 单元验证 |

验收点：

- 单元（`QueenCmdQueueMemSpec`）：
  1. 写响应返回时，写指针只在 `RUN`/`QRD` 边界后更新（D-19 下队列写用固定 ID，B 响应按发出序返回，不存在乱序）；
  2. 读侧不取未提交段；
  3. 容量满时上游 `ready` 拉低、不丢不重；
  4. flush 清指针且不再执行旧指令；
  5. 基址/容量配置生效，非法配置时 `cfgErr` 拉高且不发任何总线请求（kind=5/code 1 的上报属阶段 F）；
  6. `idle` 覆盖在途写；
  7. outstanding 达到上限时停止发新请求，不超发。
- 顶层（`QueenTopSpec`，阶段 D）：队列内 `POLL_EQ`/`ATOMIC_RMW` 优先于取指与写侧（此条验收点属两级仲裁，单元 spec 不覆盖）。
- 原子路径（`QueenMemMasterSpec` 扩展，两种 `extAtomic` 各跑一遍）：
  1. `ADD`/`CLR`/`SET`/`SWAP` 在 ATOP 路径下编码正确、在内部路径下读-改-写结果一致；
  2. 内部路径的读与写之间插入 flush 时不产生半完成的写；
  3. 32 位窄访问的 `size`/`strb` 正确，不误伤相邻 32 位。
  - 现状（2026-12-09）：`QueenMemMasterSpec` 8 项全绿，覆盖 ATOP 编码与唯一 ID、内部读-改-写、窄访问 `strb`、同地址保序、错误按请求序上报、`drop` 抑制输出，以及随机流量对顺序参考模型的一致性。
- 集成：
  1. `QueenDsaDecoderSpec` 的 FIFO 参考模型换成内存队列模型（写侧 accept + 边界提交）；
  2. 连续发超过 16 条指令不再被拒（深度限制解除）；
  3. `RUN` 的 trap 仍精确（`emptyRun`/`openGroup` 语义不变）；
  4. QRD 写回顺序与程序序一致，`qrdDepth` 上限行为与现状一致。
- `QueenTopSpec`：提前发指令不受深度限制；flush 后队列为空；`io.idle` 在在途写未收齐时为 0；两条队列 RR 仲裁下无饿死。
- 回归零 diff：`QueenEndpointCtrl`、`QueenDsaAdapter` 与各自 spec 无 diff（整包粒度 ⇒ 包边界无关性仍成立）。
- 资源：确认 `Queen_ram_16x388` 实例消失；报告 AXI4 位宽、outstanding 上限与在途表规模。

风险：乱序写响应必须有在途表；`extAtomic = false` 时读-改-写不是原子的（§6 C-1 的并发写约定需写进 ISA）；`POLL_EQ` 固定优先在极端轮询间隔下可能压住取指（`POLL_INTERVAL` 下限需保证取指不被饿死）；新增 AXI4 主口会改 HiveCore 顶层端口，需与 coralnpu_google 侧对齐。

### 5.5 Q-4 SCHED 事件区总线从口（P4）

现状：

- 事件更新只有两个源：硬件 completion 与本地 `SIGNAL_*`（[QueenSyncState.scala:42-50](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSyncState.scala#L42)），表达式已是「置位优先于清零」。
- `io.sw` 是单源（[QueenSchedCtrl.scala:141-147](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L141) 驱动、[QueenTop.scala:136](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L136) 接线）。
- `QueenTop` 没有任何总线从口（[QueenTop.scala:17-49](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L17)）；事件区 `0x40..0x5F` 目前只读（[QueenSchedCtrl.scala:207](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L207)）。

实施步骤：

1. `QueenSyncState`：加第三个置位源（远端写），并入同一表达式 `events(g) := Mux(io.clear, 0, (events(g) & ~swClr) | hwSet | swSet | remoteSet)`；`remoteSet` 必须是「写 1 置位」的掩码，不能整体覆盖。
2. 新增独立模块 `QueenEventSlave`（裁定 D-12：APB4）：复用 `src/utils/bus/amba4/apb/Apb4.scala` 的 `Apb4`/`Apb4Config`（`useSlaveError = true`，地址宽 32、数据宽 32）；只解码 `0x40..0x5F`，`PWDATA` 按位作为置位掩码，`PSTRB` 之外的字节按 0 处理；`PREADY` 常 1；其它地址（含 `0x00..0x03`、`0x60..0x6C`）不产生任何副作用并回 `PSLVERR`；读访问一律 `PSLVERR`（从口只做置位）。
3. `QueenTop`：新增 APB4 从口端口并接线；`io.events` 输出与本地读路径不变。
4. 协议与位宽已定（APB4 / 32 位）；SoC 侧的地址译码与互联接入由集成方完成。

修改点：

| 文件 | 改动 |
| :--- | :--- |
| `QueenSyncState.scala` | 新增远端置位源，并入事件更新表达式 |
| 新增 `QueenEventSlave.scala` | APB4 从口，只解码事件区并按写 1 置位 |
| `QueenTop.scala` | 新增 APB4 从口端口与接线 |

验收点：

- `QueenSyncStateSpec`：远端置位与本地清零同拍互不覆盖；远端置位与硬件置位同拍按位或；`io.clear`（flush）仍清零。
- `QueenEventSlave` spec：APB setup/access 两拍时序；写 `0x40..0x5F` 按写 1 置位；写 0 不改变；写配置区/时间线区/fault 区无副作用且 `PSLVERR`；读访问 `PSLVERR`。
- `QueenTopSpec`：一条 APB 写置位事件后，本地 `WAIT_EVENT` 放行；本地 `SIGNAL_EVENT`/`WAIT_EVENT` 语义不变。
- 回归：`QueenSchedCtrlSpec`、`QueenSyncStateSpec` 现有用例绿。

### 5.6 Q-5 指令按 endpoint 进队列（P3）

现状：

- 合法性：[QueenDsaDecoder.scala:115-131](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L115) 把 cmd 3/4/6/8/10 判为 SCHED 专属，cmd 0/9 为 GEMM/DMA 专属，cmd 1/2 不可发 SCHED。
- 执行：`POLL_EQ`(6)、`ATOMIC_RMW`(8)、`SIGNAL_EVENT`(4)、`SIGNAL_TIMELINE`(3)、`TRACE_TAG`(5)、`FLUSH`(10) 都在 `QueenSchedCtrl` 的单一执行点（[QueenSchedCtrl.scala:121-147](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L121)、poll 状态机 [:153-188](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L153)、atomic/memReq [:190-203](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L190)、推进 [:228-231](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L228)）。
- `QueenEndpointCtrl` 只消费 FENCE/WAIT/TRACE，并有 assert 限定（[QueenEndpointCtrl.scala:91-104](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointCtrl.scala#L91)）。
- kind=3 的 fault endpoint 固定为 3（SCHED）（[QueenTop.scala:162-164](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L162)）。

实施步骤：

1. 合法性改写（`QueenDsaDecoder.trapCause`）：
   - cmd 6（`POLL_EQ`）、cmd 8（`ATOMIC_RMW`）：只允许 GEMM/DMA；
   - cmd 3（`SIGNAL_TIMELINE`）、cmd 4（`SIGNAL_EVENT`）：允许 GEMM/DMA/SCHED；
   - 其余（cmd 0/9 GEMM-DMA 专属、cmd 1/2 不可发 SCHED、cmd 7 与 ≥11 非法、保留位与 bit25 规则）不变。
2. 路由不变（`hasLane`/`selectLanes` 按 endpoint 分三路，[QueenDsaDecoder.scala:30-38](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L30)、[:71-76](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L71)）：放开后这些命令自然落进 GEMM/DMA 队列；SCHED 队列只保留 SCHED 寄存器 `QWR`/`QRD`、`SIGNAL_*` 写 SCHED、`FLUSH`、`TRACE_TAG`。
3. 执行点搬迁：新增「端点同步执行点」，放在队列读侧与 `QueenEndpointCtrl` **之间**（EndpointCtrl 的 assert 要求 FENCE/WAIT/TRACE 之外的命令不得到达该级）：
   - 每端点一套 poll 状态机（`pollBusy/pollWait/pollTimer/pollAddr/pollExp/timeoutCnt`）与超时中止语义（超时前必须等在途 READ 返回，见 [QueenSchedCtrl.scala:170-172](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L170)）；
   - `POLL_EQ` 只阻塞本队列，`ATOMIC_RMW` 发出即放行；
   - `POLL_INTERVAL`/`POLL_TIMEOUT` 每端点一份（裁定 D-9，2026-12-11 修订为落在 SCHED `0x02+2q`/`0x03+2q`，已实施）；`QueenEndpointSync` 从 `QueenSchedCtrl` 取 `pollInterval`/`pollTimeout` 输入、本级只读不存；
   - 内存访问与该队列的写侧/取指共用通道，`POLL_EQ`/`ATOMIC_RMW` 固定优先（裁定 D-3）。
4. 新增每条端点队列的 **Queen 内部寄存器窗口**（裁定 D-15：放在 Queen 队列侧实现，不占用 DSA 设备配置空间）：
   - 占用 10 位设备地址编码的高段 `0x300..0x3FF`：队列读侧在送 `QueenEndpointCtrl`/`QueenDsaAdapter` 之前拦截这些地址的 `QWR1`/`QRD`，**不转发给设备**，由 Queen 自己的寄存器从口应答。设备侧不需要改寄存器排布，也不需要收窄地址空间；但文档（`queenISA.md`/`spec.md`/设备侧 spec）必须写明该地址段由 Queen 占用、设备不得使用。
   - 窗口内的 poll 配置已迁走（见下一条），整段现归 `QueenLoopReplay` 的循环块。
   - **2026-12-11 裁定（已实施）**：poll 配置搬回 SCHED `0x02..0x05`，窗口整段改由 `QueenLoopReplay` 接管——`0x300..0x33F`（GEMM 循环块）/ `0x340..0x37F`（DMA 循环块）/ `0x380..0x3FF` 保留（D-13，见 §5.7）。
   - 只能由 QWR1 访问（QWR2 的 `regBase` 只覆盖 `0x00..0x3F`）；`QRD` 读窗口地址由 Queen 直接应答，不进设备，应答接进 `QueenQrdTracker` 对应端点的响应通路（tracker 结构不变）。
   - 理由（针对 poll 配置的历史理由，2026-12-11 已被推翻）：原以为这些配置必须与本队列的 `POLL_EQ` 保持程序顺序；但 poll 是初始化期静态配置、运行期不改，放在 SCHED 不会破坏顺序，只需软件在入队含 `POLL_EQ` 的命令之前写好。循环控制器的配置寄存器则必须留在队列侧——它与本队列指令流要保序。
5. `QueenSchedCtrl` 剥离 `POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 的执行（保留 SCHED 寄存器读写、`FLUSH`、`TRACE_TAG`），`supported` 与 assert 同步收窄；**同时删除 SCHED 的 `0x02 POLL_INTERVAL` / `0x03 POLL_TIMEOUT`**（`wrLegal` 中的 addr 2/3、读通路 `isInterval`/`isTimeoutReg` 一并删），因为这两条命令不再在 SCHED 执行。**2026-12-11 裁定（已实施）**：poll 配置搬回 SCHED `0x02..0x05`（`wrLegal` 不再按 `w1` 门控，使 `0x02/0x03`、`0x04/0x05` 各可由一条 `QWR2` 同拍写），`QueenEndpointSync` 改为从 `QueenSchedCtrl` 取 `pollInterval`/`pollTimeout` 并删除窗口分支与 `io.wrErr`。
6. `QueenSyncState.io.sw` 改为三路输入（裁定 D-10：GEMM/DMA/SCHED 各一路）：
   - event：同拍不同组各写各的；同拍多源命中同一组时，置位掩码与清零掩码分别按位或，再沿用既有「置位优先」；
   - timeline：自增按次数累加（与硬件 completion 的多源累加一致）；同拍多路**显式赋值**命中同一 timeline 时抑制更新并报 kind=2（code = timeline ID），不静默取一条；
   - 不得丢任何一路的事件。
7. fault 归属：kind=3 的 endpoint 由固定 3 改为实际端点；kind=2（timeline 回退/赋值冲突）仍属 SCHED。
8. 文档：`queenISA.md` 的 [23](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L23)、[175-182](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L175)、[270-272](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L270)、[350](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L350)、[378](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L378)、[421-443](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L421)、[451](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L451)、[470](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L470)、[493](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L493)、[528-531](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L528) 与验证清单（[598-609](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L598)）同步更新，新增每队列 `POLL_INTERVAL`/`POLL_TIMEOUT` 的地址与语义；`spec.md`/`queenHarewareInterface.md` 更新执行点、窗口拦截与 fault endpoint。
9. 与 S-6 同期合入（Score 侧 `HiveEncoding.illegal` 同步改）。

修改点：

| 文件 | 改动 |
| :--- | :--- |
| `QueenDsaDecoder.scala` | `trapCause` 的 endpoint 合法性；SCHED 队列命令集收窄 |
| 新增端点同步执行点模块 | 每端点 poll/atomic/signal 执行点 + Queen 内部寄存器窗口（`0x300..0x3FF`）拦截与 `QRD` 应答 |
| `QueenSchedCtrl.scala` | 剥离 POLL_EQ/ATOMIC/SIGNAL_* 执行，收窄 `supported`/assert；删 `0x02`/`0x03`（**2026-12-11 裁定后已恢复为 poll 配置**） |
| `QueenSyncState.scala` | `io.sw` 三路输入与合并；timeline 赋值冲突报 kind=2 |
| `QueenTop.scala` | 新执行点接线；kind=3 fault endpoint 按端点；队列内内存仲裁 |
| `queenISA.md` / `spec.md` / `queenHarewareInterface.md` | 语义、非法编码清单、寄存器窗口、端口与时序 |

验收点：

- `QueenDsaDecoderSpec`：`trapCause` 矩阵——`POLL_EQ`/`ATOMIC_RMW` 的 endpoint=SCHED 报 endpoint trap、GEMM/DMA 合法；`SIGNAL_*` 三种 endpoint 均合法；其余规则不变。
- 新执行点 spec：
  1. 一条队列 `POLL_EQ` 等待时，另一条队列 `RUN` 照常执行；
  2. 超时中止后放行本队列，且在途 READ 未回时不得提前放行、超时后不得再发 READ；
  3. `ATOMIC_RMW` 发出即放行，最多 `memInflightDepth` 笔在途；
  4. `SIGNAL_EVENT endpoint=GEMM` 在 GEMM 队列里按序执行；
  5. 清 fault 的 `QWR1 endpoint=SCHED` 不被内存队列里未完成的 `POLL_EQ` 挡住；
  6. 地址未对齐与总线错误仍报 kind=3（code 1/0），endpoint 为实际端点；
  7. 每队列 `POLL_INTERVAL`/`POLL_TIMEOUT` 互不影响；窗口地址（`≥0x300`）的 `QWR1` 不转发给设备，`QRD` 由 Queen 直接应答。
- `QueenSyncStateSpec`：三源同拍不丢事件；同组置位优先于清零；同拍多路显式赋值同一 timeline 抑制更新并报 kind=2。
- `QueenTopSpec`：kind=3 fault 的 endpoint 正确；`0x02`/`0x03` 读写按删除后的行为（写回 `wrErr`、读回 err）。**2026-12-11 裁定后已改为验证 SCHED `0x02..0x05` 的 poll 配置读写**。
- 回归：`QueenSchedCtrlSpec` 中 POLL_EQ/ATOMIC 用例迁到新 spec，其余 SCHED 用例绿；`QueenEndpointCtrlSpec`、`QueenDsaAdapterSpec` 零 diff。

风险：执行点从 1 份变 2 份（poll 状态机、寄存器、超时计数翻倍）；`io.sw` 三路的 timeline 赋值冲突规则需 spec 覆盖；`0x300..0x3FF` 由 Queen 队列侧占用，设备侧文档必须同步声明不得使用该段（D-15 / §6 C-3）；与 S-6 不同期会让合法指令被 trap 或非法编码进队列。

### 5.7 Q-6 循环机制（P3，已实施）

**本节只保留边界约束。** 整体机制（循环体定位、层数、每层项数、前馈 vs 读回、触发细节、合法性检查、flush 行为、验收点）与实施步骤都在 `doc/opt/2026-12-11_queen_loop_mechanism_opt.md`（§1.3 T-1），已于 2026-12-11 实施完成。

已裁定、必须保留的边界（D-9 / D-13 / D-15）：

| 项 | 裁定 | 影响 |
| :--- | :--- | :--- |
| 寄存器位置 | Queen 内部窗口内**独立成段** `0x300..0x33F`（GEMM，块基址 `0x300`）/ `0x340..0x37F`（DMA，块基址 `0x340`），每队列 64 地址，`0x380..0x3FF` 保留；poll 配置已搬回 SCHED `0x02..0x05`，整段归 `QueenLoopReplay`；只能 QWR1 访问 | Q-5 步骤 4 的窗口布局要预留该段 |
| 目标地址范围 | 循环重写的目标寄存器偏移必须 `< 0x300`，不得指向 Queen 内部窗口 | 避免循环地址配置改到别的配置 |
| 循环体描述 | `loopParticipants` 个步进项（默认 4，`require(1..16)` 且 `<= qrdDepth`；只 `QWR1`，循环控制器自发 `QRD` 读回累加再写出，长度 `LOOP_NSTEP`）+ 4 个原始槽（只 `QCTRL`，长度 `LOOP_NRAW`），**寄存器顺序即发射顺序**；原始槽允许 `FENCE`/`WAIT_*`/`SIGNAL_*`/`TRACE_TAG`/`POLL_EQ`/`ATOMIC_RMW`/`RUN`，禁止 `QRD`/`FLUSH`（写入时校验，非法报 kind=6/code 4） | Q-5 的端点同步执行点要能按轮重放 poll/atomic |
| 依赖 | Q-3 的读指针语义 + Q-5 的端点同步执行点 | Q-3 实施时不为循环做实现，只预留地址段（§5.4 阶段 B 第 7 条） |

后续动作（已完成）：§1.1 的 Q-6 转「已完成（Queen 侧）」、§1.3 的 T-1 转「已落地」；`src/queen/verilog` 的重新发射按用户指示推迟到本轮一并做。

### 5.8 DEL-1 删除 SCHED `IDLE` 寄存器

现状：`0x6C IDLE(RO)`（[QueenSchedCtrl.scala:14](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L14)），读通路 `isIdle`（[:210](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L210)）、`rdLegal`（[:218](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L218)）、数据 mux（[:224](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L224)），以及 `io.idleIn`（[:37-38](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L37)）与其顶层驱动（[QueenTop.scala:109](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L109)）。

实施步骤：

1. `QueenSchedCtrl`：删 `isIdle`、`rdLegal` 中的 `isIdle`、数据 mux 的 `isIdle` 分支、`io.idleIn` 及其注释、寄存器映射注释里的 `0x6C`。
2. `QueenTop`：删 `schedCtrl.io.idleIn := dispatchIdle`。
3. **保留** `QueenSchedCtrl.io.idle`（[:40](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L40)、[:53](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L53)）：它是模块空闲信号，被 `QueenTop` 的 `io.idle` 与 `flush.io.drained` 使用，与 `0x6C` 寄存器无关。
4. `0x6C` 删除后的读行为（裁定 D-11）：按非法地址处理——`resp.err = 1`、`data = 0`，与「其余地址读回 err」一致。

修改点：

| 文件 | 改动 |
| :--- | :--- |
| `QueenSchedCtrl.scala` | 删 `0x6C` 读通路与 `io.idleIn`；保留 `io.idle` |
| `QueenTop.scala` | 删 `idleIn` 驱动 |
| `queenISA.md` / `spec.md` / `queenHarewareInterface.md` | 删 `0x6C IDLE` 描述 |

验收点：

- `QueenSchedCtrlSpec`：删除/改写 IDLE 用例；读 `0x6C` 回 `err=1`、`data=0`；`io.idle` 与 `flush.io.drained` 行为不变。
- 回归：`QueenTopSpec` 的 idle/flush 用例绿；`*Queen*` 全量绿。

## 6. 实施约束与需落实的约定

全部决策项已裁定；下面是实施时必须同时落实的约束（多数要写进 `queenISA.md`/`spec.md` 或与集成方对齐）。「状态」列随落实情况更新。

| # | 约束 | 落实方式 | 状态 | 最后更新 |
| :--- | :--- | :--- | :--- | :--- |
| C-1 | `extAtomic = false` 时 Queen 的读-改-写不是原子的 | `queenISA.md` 写明：目标地址在 RMW 期间不得被其它主机并发写；软件自行保证 | 已落实（`queenISA.md` §14 已写明两条路径的原子性差异，2026-12-09） | 2026-12-09 |
| C-2 | `extAtomic = true` 依赖 AXI5 ATOP | utils 的 `Axi4Config`/`Axi4Aw` 已加可选 `atop`（`useAtop`）；ATOP 编码按 AXI5 协议（ARM IHI 0022E）：`aw_atop[5:4]` = `00` 非原子 / `01` AtomicStore / `10` AtomicLoad / `11` 且 `[3:0] = 0000` AtomicSwap、`0001` AtomicCompare；`aw_atop[3]` = 字节序（`0` = little-endian）；`aw_atop[2:0]` = 操作 `000` ADD / `001` CLR / `010` EOR / `011` SET / `100` SMAX / `101` SMIN / `110` UMAX / `111` UMIN。Queen 实际取值：`ADD` = `0x10`、`CLR` = `0x11`、`SET` = `0x13`（AtomicStore，只需 B 响应）、`SWAP` = `0x30`（AtomicSwap，除 B 外 R 通道带回原值）；AtomicCompare（`0x31`，W 两拍、`awlen = 1`）因不做 `CAS` 而不使用 | 已落实（utils 字段与 `QueenMemMaster` 编码均已落地，2026-12-09） | 2026-12-09 |
| C-3 | `0x300..0x3FF` 由 Queen 队列侧占用 | 设备侧文档/spec 声明不得使用该段（现状 WorkerBee 最大 `0x4C`、ForagerBee `numCfg = 0x23`，均无冲突）；`queenISA.md` 写明窗口由 Queen 应答、QWR1-only | 已落实（`queenISA.md` §13/§15 与 `queenHarewareInterface.md` §15.1 已写明窗口排布与「只 QWR1 可写、QRD 由 Queen 直接应答」，2026-12-09） | 2026-12-09 |
| C-4 | AXI4 响应顺序 | 按 D-18 落实：读与内部读-改-写固定 ID 0（同 ID 保序配对），原子事务唯一 ID = 在途表槽号 + 1，响应按 ID 路由回槽位、退休按请求序；不再要求 SoC 对整个口按请求序返回，只需满足 AXI 的「同 ID 按序、异 ID 可乱序」 | 已落实（2026-12-09） | 2026-12-09 |
| C-5 | 循环体内 `SIGNAL_TIMELINE` 显式赋值必须单调不减 | 违反时按既有规则报 kind=2（rollback）；`queenISA.md` 建议体内只用自增 | 待落实（随 Q-6 计划） | 2026-12-08 |
| C-6 | 写侧已 accept 指令的写内存失败靠中断恢复 | D-17：`queenISA.md` 写明 kind=5/code 0 的软件恢复流程 | 已落实（`queenISA.md` §16.3 已写明四步恢复流程，2026-12-09） | 2026-12-09 |
| C-7 | 新增 AXI4 主口会改 HiveCore 顶层端口 | 与 coralnpu_google 侧集成对齐（端口名、位宽、ATOP 是否存在） | 待落实 | 2026-12-08 |
| C-8 | `POLL_EQ`/`ATOMIC_RMW` 固定优先可能压住队列取指 | 按 D-21 不加硬件保底；`queenISA.md` 写明 `POLL_INTERVAL` 下限由软件保证（保证队列取指不被饿死） | 已落实（`queenISA.md` §13 与 §18 第 39 项，2026-12-09） | 2026-12-09 |

## 7. 文档变更记录

| 日期 | 变更 |
| :--- | :--- |
| 2026-12-08 | 建档：整理 Hive 9.1 对 Queen 的修改点、现状位置、契约与待定项 |
| 2026-12-08 | 补实施计划（步骤 / 修改点 / 验收点 / 风险） |
| 2026-12-08 | 写入 D-1..D-13 裁定；D-7/D-8 由 Queen 定，D-13 给出方案 |
| 2026-12-08 | 写入 D-14..D-17 裁定（`extAtomic`、Queen 队列侧窗口、256 位/outstanding 16、中断恢复）与 Q-6 边界（独立地址段、循环体指令集） |
| 2026-12-08 | 重排章节结构；新增 §1 状态跟踪表与 §0.3 更新规则；Q-6 整体机制改为 TBD（§5.7），待单独行动计划 |
| 2026-12-09 | T-3 裁定为按 AXI5 协议实现，ATOP 编码写入 §6 C-2；Q-2（批次 1）Queen 侧实施完成并验证，状态转「已完成（Queen 侧）」 |
| 2026-12-09 | D-14 修订：不做 `CAS`，`aux=2'b11` 定为 `SWAP`（AXI5 AtomicSwap）；Q-3 转「进行中」，阶段 A 已落地 utils `useAtop`/`aw.atop` 与 `ATOMIC_SWAP` |
| 2026-12-09 | Q-3 阶段 A 步骤 4–7 落地：`QueenMemMaster` 升 AXI4 主口前端、`QueenTop` 换 `memAxi` 端口、`extAtomic` 双路径；新增 D-18（ID 与退休规则），D-16 修订为不新增 `memOutstanding`；修正 §6 C-2 的 ATOP 编码描述（`[3]` 是字节序、`[2:0]` 才是操作），C-2/C-4 转「已落实」；`*Queen*` 170 项全绿 |
| 2026-12-09 | 文档同步：`spec.md` 升 `v7.0.0`（顶层端口不兼容变更）并补 QN-F026/QN-F009/QN-F022 与端口表；`queenHarewareInterface.md` 第 8 章改写为 AXI4 主口（含 ID、退休、窄访问、两条原子路径）；`queenISA.md` §14 补 `extAtomic` 原子性约定（C-1 转「已落实」）并修正 QRD 读错误写回描述；`QueenSchedCtrl` 两处注释随新退休语义更新 |
| 2026-12-09 | Q-3 阶段 B 前置裁定：新增 D-19（队列流量用固定 ID = `memInflightDepth + 1`，`memIdWidth` 改 `log2Ceil(memInflightDepth + 2)`，在途写表退化为发出序 FIFO）、D-20（读侧严格一次一项、不预取）、D-21（poll/atomic 严格固定优先、不加保底），并新增 §6 C-8 与 §1.3 T-4 指向 `POLL_INTERVAL` 下限的软件约定 |
| 2026-12-09 | T-2 改写为「队列项写入内存的格式（当前粗暴排列）」并标 TBD 后续优化；新增 T-5「队列读侧是否预取」为机制 TBD；D-20 相应限定为「第一阶段不做预取」 |
| 2026-12-10 | T-2 落地并转「已落地」：队列项格式由 64 字节整包改为定长 32 字节打包包（16 bit 包头 + 240 bit 载荷、80/48 bit 两种定宽槽、最多 5 槽），写侧新增 256 bit 累加器与凑满/放不下/`cnt==5`/剩余<48 bit/`RUN` 或 `QRD`/超时封口，新增 SCHED `0x79 Q_PACK_TIMEOUT`（8 bit，两队列共用，复位 8，0 = 不等待）；容量单位由「项」改为「包」（`cmdRingDepth` 默认 16 → 32）、基址对齐 64 → 32 字节；D-4 相应修订为「第二阶段已落地」。D-20 修订为在途读深度 `queueReadOutstanding`（默认 8，`require(1..64)`）+ 写侧在途 `queueWriteInflight`（默认 2，`require(1..16)`），`QueenMemArbiter` 的 `rOrder`/`bOrder`/`awOrder` 深度随之参数化；`0x78 Q_OSTATE` 改为 `{rdOutstanding, wrOutstanding, empty}`。D-7 寄存器区扩到 `0x70..0x79`。前端合法性改为只取决于这批命令本身（openGroup 折叠不再依赖本拍是否 fire），反压不再让排在开组写后面的 `RUN` 被误报成空组 trap。`spec.md` 升 `v11.0.0`，`queenISA.md` §2.4、`queenHarewareInterface.md` 第 4/15 章同步；`*Queen*` 214 项全绿 |
| 2026-12-09 | `QueenConfig.memDepth` 更名为 `memInflightDepth`（语义写死为「`QueenMemMaster` 在途表槽数 = 同时可接受的 `POLL_EQ`/`ATOMIC_RMW` 请求数上限」），同步代码、测试与四份文档；`memIdWidth` 相应改为 `log2Ceil(memInflightDepth + 2)` 并新增 `queueAxiId` |
| 2026-12-09 | Q-3 阶段 B 落地：新增 `QueenCmdQueueMem`（写侧快照式单命令发出、在途写深度 2、边界提交写指针、读侧在途深度 1、flush 死响应计数、`busErr`/`cfgErr`/`wptr`/`rptr`/`idle` 观测口）与 `QueenCmdQueueMemSpec`（8 项，含 64/256/512 位总线随机流量），单元全绿。写侧改为「AW 握手后下一拍才发 W」：AXI 禁止 `WVALID` 依赖 `AWREADY`，这样写命令的 AW/W 配对一一对应。同步修正文档：队列基址要求 64 字节对齐（4 字节对齐的 64 字节项可能跨 4 KB 边界），验收点 1 去掉「乱序」（D-19 固定 ID 下 B 按序返回），验收点 7（poll/atomic 优先）改归阶段 D 的两级仲裁 |
| 2026-12-09 | Q-3 阶段 C/D 与阶段 F 步骤 1、4 落地：`QueenDsaDecoder` 两条片上 FIFO 换成两个 `QueenCmdQueueMem`（准入改用 `admit`，`io.idle` 纳入在途写，`emptyRun`/`openGroup` 语义不变）；`QueenTop` 新增 `QueenMemArbiter` 三主口两级仲裁（`QueenMemMaster` > GEMM 队列 > DMA 队列），`flush` 改用 `io.flushing`；`QueenSchedCtrl` 新增 `0x70..0x78`（QWR1 专用）与 fault kind=5（code 0 队列访存总线错误、code 1 基址/容量配置非法，`cfgErr` 取上升沿上报）。`QueenDsaDecoderSpec` 重写为内存队列参考模型（18 项），`QueenTopSpec`/`QueenConfigPathSpec` 补 AXI 从口、队列配置与 `offer` 重试，`QueenSchedCtrlSpec` 补 3 项队列寄存器覆盖；`*Queen*` 186 项全绿。D-8 越权（`SRC_ALLOW`）暂缓，原因记在 §1.1 |
| 2026-12-09 | Q-3 阶段 E 与阶段 G 落地，Q-3 转「已完成（Queen 侧）」。阶段 E：QRD 仍在前端 accept 分配，`qrdDepth` 成为系统内 QRD 总数上限（`QueenDsaDecoder` 按 `qrdUsed` 准入），`QueenTopSpec` 补「队列未执行期间在途表槽已占用」用例。阶段 G：`spec.md` 升 `v8.0.0`（内存队列结构、两级仲裁、`0x70..0x78`、fault kind=5、容量与时序、附录 A）；`queenHarewareInterface.md` 改写第 4/6/8/9/11/12/15 章，并修正 §12 编号断裂与三处「读错误不写回」的过期描述；`queenISA.md` 新增 §2.4 内存队列软件约定、§13 `POLL_INTERVAL` 下限约定、§16.3 kind=5 与 kind=5/code 0 中断恢复流程、§17 队列配置封装、§18 第 36–39 项。T-4 与 §6 C-6/C-8 转「已落实」；`*Queen*` 187 项全绿 |
| 2026-12-09 | DEL-1 落地并转「已完成（Queen 侧）」：`QueenSchedCtrl` 删除 `0x6C` 的读通路与 `io.idleIn`，`QueenTop` 删除 `idleIn` 驱动，模块级 `io.idle` 保留；`0x6C` 归入保留地址（读 `err=1`/`data=0`）；`spec.md`/`queenISA.md`/`queenHarewareInterface.md` 删去 `IDLE` 寄存器描述并改写软件判空方式（改用设备中断或 flush 的 `flushAck`）；`QueenSchedCtrlSpec`/`QueenTopSpec` 同步 |
| 2026-12-09 | Q-4 落地并转「已完成（Queen 侧）」：新增 `QueenEventSlave` 与 `QueenEventSlaveSpec`（4 项），`QueenSyncState` 增加 `io.remote` 远端置位源（`QueenSyncStateSpec` 补 2 项并把随机用例扩到三源），`QueenTop` 新增 `eventApb` 从口并接线（`QueenTopSpec` 补 1 项端到端，`QueenConfigPathSpec` 的封装补从口空闲绑定）；`spec.md` 升 `v9.0.0` 并新增 QN-F036、`queenISA.md` §11/§18、`queenHarewareInterface.md` §7/§12/§15 同步；`*Queen*` 194 项全绿 |
| 2026-12-09 | Q-5 落地并转「已完成（Queen 侧）」：新增 `QueenEndpointSync`（每端点一套执行点，接在队列读侧与 `QueenEndpointCtrl` 之间，含 poll 状态机、超时中止、atomic 发出即放行、`0x300..0x3FF` 队列侧窗口拦截与 `QRD` 直接应答）与 `QueenEndpointSyncSpec`（15 项，含随机流量）；`QueenDsaDecoder` 放开 `POLL_EQ`(6)/`ATOMIC_RMW`(8) 为 GEMM/DMA、`SIGNAL_*`(3/4) 为三端点；`QueenSchedCtrl` 剥离 `POLL_EQ`/`ATOMIC_RMW` 执行并删除 `0x02`/`0x03`；`QueenSyncState.io.sw` 改三路、同拍多路显式赋值冲突报 kind=2；`QueenTop` 接两个执行点、两条队列共用一个 `QueenMemMaster`（`RRArbiter` + `pollOwner` 在途归属）、kind=3 fault endpoint 改为实际端点。**与 §5.6 步骤 5 的口径差异**：步骤 5 写「剥离 `POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*`」，但步骤 1/2/6 与 D-10 要求 `SIGNAL_* endpoint=SCHED` 合法，实施时 SCHED 保留 `SIGNAL_*` 执行、只剥离 `POLL_EQ`/`ATOMIC_RMW`。修 `QueenSyncState.io.timelineErrId` 空闲值（`PriorityEncoder` 无命中时返回末位）。`queenISA.md`/`queenHarewareInterface.md`/`spec.md` 已同步。S-6 由 Score 侧自行修改 |
| 2026-12-11 | 三项裁定落地：**T-5 不做**（队列读侧不做乱序预取，保持 D-19 的固定 ID、由 SoC 侧顺序返回），§1.3 T-5 转「不做」，D-20 与 §4/§5.4 中「是否预取见 T-5」的措辞相应收敛；**D-8 转为远期规划**（多 Score 越权检测推迟到 Queen 需要支持多 core 接入时再做，`SRC_ALLOW` 寄存器与 kind=5/code 2 本轮不落地、code 2 编号留空，`Q_CAP_* = 0` 的「不准入」即当前语义），§1.1 Q-3、§1.2 D-8、§2.2、§3 S-4/S-5、§4、§5.4 阶段 B/C/F 与验收点同步；`src/queen/verilog` 的重新发射**推迟到 Q-6 循环机制做完后一并发射**。Q-6 独立计划已出：`doc/opt/2026-12-11_queen_loop_mechanism_opt.md`（待批准），§1.1 Q-6、§1.3 T-1、§5.7 相应更新 |
| 2026-12-11 | Q-6 循环机制七项裁定落地到独立计划：D-8 由「放弃」改回**远期规划**（`spec.md` §14.1/§14.2 与本文件同步）；循环控制器插入点确认在**内存取指之后**、`QueenEndpointSync` 之前；`loopParticipants` 上限 8 → 16，循环块由 32 地址扩为 64 地址并改到 `0x340..0x37F`（GEMM）/ `0x380..0x3BF`（DMA），`0x320..0x33F` 与 `0x3C0..0x3FF` 保留（D-13 地址段修订，§1.2/§4/§5.4 阶段 B 第 7 条/§5.6 步骤 4/§5.7 同步）；循环寄存器改为**可读**，读由循环控制器应答并等本队列设备侧在途 QRD 清空；循环状态与终止改由 **SCHED 寄存器空间**（`0x7A..0x7D`）提供；步进改为**只支持 QWR1 的读回累加**（循环控制器自发设备读回、不缓存首轮值），循环故障改用 **kind=6**（kind=5/code 2 留给 D-8 远期） |
| 2026-12-11 | 两项新裁定落地（当日已实施）：**poll 配置搬回 SCHED `0x02..0x05`**（D-9 修订）——`0x300..0x3FF` 是 DSA 侧寄存器空间、只是由 Queen 实现，poll 属 Queen 侧寄存器不该占该段；poll 是初始化期静态配置、运行期不改，故原「放队列侧以保程序顺序」的理由不成立，改为软件义务「入队含 `POLL_EQ` 的命令之前写好」，`0x02/0x03` 与 `0x04/0x05` 各可由一条 `QWR2` 同拍写；`QueenEndpointSync` 随之删除窗口分支与 `io.wrErr`，改从 `QueenSchedCtrl` 取 `pollInterval`/`pollTimeout`。**循环块地址段再修订**（D-13/D-15）：`0x300..0x33F`（GEMM，块基址 `0x300`）/ `0x340..0x37F`（DMA，块基址 `0x340`）/ `0x380..0x3FF` 保留，整段由 `QueenLoopReplay` 唯一接管；循环体改为 **16 步进项 + 4 原始槽**的全寄存器描述，长度字段定为 `LOOP_NSTEP` / `LOOP_NRAW`，**寄存器顺序即发射顺序**，不缓存循环体、不缓存首轮读回值。§1.1 Q-5/Q-6、§1.2 D-9/D-13/D-15、§1.3 T-1、§2.2/§2.4/§2.5、§4、§5.4 阶段 B 第 7 条、§5.6 步骤 3–5 与修改点/验收点、§5.7 同步；`spec.md`、`queenISA.md`、`queenHarewareInterface.md`（含 §15 SCHED 表与 §15.1 窗口）同步 |
| 2026-12-11 | Q-6 循环机制实施完成：新增 `QueenLoopReplay.scala`（GEMM/DMA 各一个，接在队列读侧与 `QueenEndpointSync` 之间）与 `QueenLoopReplaySpec`（8 项）；`QueenConfig` 新增 `loopParticipants`（默认 4，`require(1..16)` 且 `<= qrdDepth`）；`QueenEndpointSync` 删 `wrErr`、新增 `devPending`/`pollInterval`/`pollTimeout`；`QueenSchedCtrl` 恢复 `0x02..0x05` poll 配置并新增 `0x7A..0x7D`；`QueenTop` 接入两级循环控制器并把循环故障接到 fault kind=6（十八源优先级）；`QueenTopSpec` 补 6 项循环端到端；`queenISA.md` 新增第 19 章、`spec.md` 升 v12.0.0、`queenHarewareInterface.md` 15.1 重写 |

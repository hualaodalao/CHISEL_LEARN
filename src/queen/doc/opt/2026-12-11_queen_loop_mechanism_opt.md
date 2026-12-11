# Queen 循环机制（Q-6）— 2026-12-11

## 0. 文档说明

### 0.1 来源与范围

来源：

1. 用户 2026-12-11 指令 —— 「先对齐 3.3 节文档，再出 Q-6 循环机制的独立实施计划」。
2. 用户 2026-12-11 对该计划的**七项裁定**（已全部并入本文）：
   - D-8 多 Score 越权检测改为**远期规划**，待 Queen 需要支持多 core 接入时再做；
   - 循环插入点在**内存取指之后**；
   - `loopParticipants` 上限 **16**；
   - 用 QWR 可达的 DSA 地址空间里划一段给循环控制器，并在 spec/ISA/硬件接口文档中写明 **DSA 不得占用**的范围；
   - 读循环控制器寄存器时，循环控制器要检查本队列是否有发往 DSA 的在途 QRD，有则 pending 到在途返回；
   - 循环执行期间会阻塞后续所有指令，因此要能通过 **Queen 的寄存器空间**读到循环控制器状态并**终止**循环；
   - 步进**只支持 QWR1 多 lane 写**，循环控制器直接发 QRD 读回、累加、再写出，内部不记录首轮捕获的数据。
3. 用户 2026-12-11 对本文的**两项补充裁定**（已全部并入本文）：
   - **poll 配置寄存器搬出 DSA 地址段**：`POLL_INTERVAL`/`POLL_TIMEOUT` 是 Queen 侧静态配置（只在初始化时改），不应占 `0x300..0x3FF`；`0x300..0x3FF` 整体是 DSA 侧寄存器空间、只是由 Queen 实现，因此整段留给循环控制器与保留。poll 寄存器回到 SCHED `0x02..0x05`。
   - **循环体改为寄存器表描述**：`QCTRL RUN`/`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 不步进，改为在表里追加 **4 个原始槽**让软件配置这些非步进操作；**前 16 项是步进寄存器（会发到 DSA 侧配置寄存器），后 4 项是原始槽（`RUN` 也会发到设备，`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 不发到设备）**；**寄存器顺序就是未来发射顺序**。长度用 `LOOP_NSTEP`（0..16）与 `LOOP_NRAW`（0..4）两个字段。

需求原文（`2026-12-08` opt §2.5）：「配置一次，每轮给参与循环的寄存器加步长再 `RUN`，直到轮数用完。Queen 不写死寄存器含义。」「软件声明参与循环的寄存器偏移、各占几个字、各层步长；Queen 只做读出、加步长、写回、`RUN`。ISA 和设备都不变，Queen 侧代价是一张循环配置表。」

已裁定、不可推翻的边界（D-13 / D-15，其中地址段按 2026-12-11 两轮裁定修订）：

| 项 | 裁定 |
| :--- | :--- |
| 寄存器位置 | Queen 内部窗口内独立成段 `0x300..0x33F`（GEMM）/ `0x340..0x37F`（DMA），每队列 64 地址；`0x380..0x3FF` 保留。**QWR1 访问**（QWR2 的 `regBase` 只有 6 位，够不到） |
| poll 寄存器位置 | **SCHED `0x02..0x05`**（每队列 `POLL_INTERVAL`/`POLL_TIMEOUT`），不在 `0x300..0x3FF` 内 |
| 目标地址范围 | 循环重写的目标设备地址必须 `< 0x300`，不得指向 Queen 内部窗口 |
| 循环体形态 | **寄存器表**：16 个步进项（设备地址 + 步长）+ 4 个原始槽（`inst`+`rs1`+`rs2`），发射顺序 = 寄存器顺序；**不再录制指令流循环体** |
| 实现位置 | 放在 Queen 队列侧实现并拦截（`0x300..0x3FF`），不占设备配置空间、设备侧不改排布 |
| 状态与终止 | 循环状态与终止**必须能从 Queen（SCHED）寄存器空间**访问，因为循环执行期间本队列命令流被阻塞 |

范围：新增 `QueenLoopReplay`（GEMM/DMA 各一实例）；`QueenConfig` 新增一个参数；`QueenEndpointSync` 删窗口分支、poll 寄存器改输入、新增 `devPending` 输出；`QueenSchedCtrl` 新增 `0x02..0x05` 与 `0x7A..0x7D` 及对应 IO；`QueenTop` 接线（循环寄存器读应答合并、响应归属分流、fault kind=1/6、`idle` 口径）；四份文档同步。**不改**指令编码、**不改** `QueenCmdQueueMem` 的指针与取指逻辑、**不改** `QueenEndpointCtrl` 的接口与逻辑、**不改** `QueenQrdTracker`、**不改** `QueenDsaAdapter`、**不改** `QueenMemMaster`/`QueenMemArbiter`。

### 0.2 章节导航

| 章节 | 内容 |
| :--- | :--- |
| §1 | 现状：执行链与插入点、窗口与 QWR1/QWR2 地址口径、poll 寄存器现状、来源方案与裁定的关系 |
| §2 | 目标 |
| §3 | 设计：模块与接口、循环块寄存器、循环执行、步进（读回累加）、原始槽、响应路由、合法性与故障、SCHED 侧、flush/idle、`QueenConfig`、现有模块改动 |
| §4 | 与既有裁定（D-13/D-15/C-5/D-8/D-19/D-20）的关系 |
| §5 | 裁定项（需确认后才能开工） |
| §6 | 实施计划：阶段划分、文件 × 改动点、验收点、非目标 |
| §7 | 风险 |
| §8 | 本文档自身的变更记录 |

### 0.3 状态词表

| 状态 | 含义 |
| :--- | :--- |
| `机制 TBD` | 需求与边界已定，整体机制未定 |
| `待实施` | 决策与计划已定，RTL 未动 |
| `进行中` | RTL / 文档正在改 |
| `待验证` | RTL 已改完，验收点未全绿 |
| `已完成` | 验收点全绿且已合入 |
| `阻塞` | 依赖外部确认，不能开工 |
| `暂缓` | 明确推迟，不在本轮 |

**本计划当前状态：`已实施`（阶段 A..E 全部落地；`*Queen*` 全量回归见本文件末尾的实施记录）。**

实施结果：

- 阶段 A：poll 配置搬回 SCHED `0x02..0x05`，`QueenEndpointSync` 改为取 `pollInterval`/`pollTimeout` 输入、删除窗口分支与 `io.wrErr`。
- 阶段 B：新增 `QueenLoopReplay`（GEMM/DMA 各一个，接在队列读侧与 `QueenEndpointSync` 之间）、`QueenConfig.loopParticipants`（默认 4，`require(1..16)` 且 `<= qrdDepth`）、`QueenLoopReplaySpec`（8 项）。
- 阶段 C：循环执行落地——`LOOP_START`/`LOOP_ITER`/`LOOP_NSTEP`/`LOOP_NRAW`/`LOOP_LEFT`、读回/写回/原始槽三相、读回累加（不缓存首轮值）、abort/flush/idle。
- 阶段 D：SCHED `0x7A LOOP_STATE`、`0x7B LOOP_LEFT_GEMM`、`0x7C LOOP_LEFT_DMA`、`0x7D LOOP_ABORT`；循环故障接 fault kind=6（`QueenTop` 十八源优先级）。
- 阶段 E：`queenISA.md` 新增第 19 章与验证项 41..45、`spec.md` 升 v12.0.0 并重写 8.3.2、`queenHarewareInterface.md` 15.1 重写与验证项 55..59、`QueenTopSpec` 补 6 项循环端到端。
- 阶段 F：`src/queen/verilog` 的重新发射按用户指示在本轮一并做。

---

## 1. 现状

### 1.1 执行链与插入点（已确认：内存取指之后）

GEMM/DMA 的执行链（[QueenTop.scala:88-93](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L88)）：

```
QueenCmdQueueMem.io.out  →  QueenEndpointSync  →  QueenEndpointCtrl  →  QueenDsaAdapter  →  设备
   （队列读侧，按包取指）      （poll/atomic/        （FENCE/WAIT/         （QWR1/QWR2/
                              SIGNAL_*）           TRACE）               QRD/RUN 展开）
```

`decoder.io.gemm` / `decoder.io.dma` 就是两条内存队列的读侧出口（[QueenDsaDecoder.scala:95-96](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L95) 的 `io.gemm <> gemmQueue.io.out`），所以在 `decoder.io.gemm` 与 `gemmSync.io.in` 之间插入本模块，位置就是**内存取指之后**。

循环体改为寄存器表之后，本模块**不再消费指令流里的循环体命令**：它只在命令流里认「循环块寄存器读写」与 `LOOP_START`，其余命令原样转发；循环执行期间由本模块**自己合成** `QueenDsaCommand` 注入 `QueenEndpointSync.io.in`。因此：

- 循环体的每一轮都走 `sync → ctrl → adapter` 这条既有的有序通路，`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 由 `QueenEndpointSync` 按现有逻辑执行，`FENCE`/`WAIT_*`/`TRACE_TAG` 由 `QueenEndpointCtrl` 执行，`QWR1`/`QRD`/`RUN` 由 `QueenDsaAdapter` 下发设备——**循环机制不重复实现任何一条指令语义**。
- 读回与写出走同一条有序通路，设备按接受序看到「写 beat → 读 beat」，因此**不需要**额外的「下游排空」门控，只需要设备侧满足「同端点先接受的写对后接受的 READ 可见」（§3.4）。
- 插入点仍必须在 `QueenEndpointSync` 之前：循环块寄存器（`0x300..0x3FF`）要由本模块拦截并自行应答，不能落到设备上。

三个下游模块的共同形态：把上游给的 `Vec(lanes, Valid(QueenDsaCommand))` 锁进 `pkt`，用 `base` 逐 lane 走，遇到「本级要消费的命令」就用 `alone`/`fwdLen` 把它之前的切片转发下去、自己独占一拍消费（[QueenEndpointSync.scala:75-92](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointSync.scala#L75)、[QueenEndpointCtrl.scala:67-82](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointCtrl.scala#L67)、[QueenDsaAdapter.scala:70-78](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaAdapter.scala#L70)）。`QueenLoopReplay` 沿用同一形态。

### 1.2 窗口与 QWR1/QWR2 的地址口径

- **现有窗口 `0x300..0x3FF`**：`QueenEndpointSync` 拦截 `funct3 ∈ {1,2}`（QWR1/QRD）且 `addr = inst(29,20) >= 0x300` 的访问（[QueenEndpointSync.scala:55](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointSync.scala#L55)），窗口按 `addr(7,4) === queue` 分成两个 16 地址子段（[:116-119](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointSync.scala#L116)）：GEMM 认 `0x300..0x30F`、DMA 认 `0x310..0x31F`，各自只有 `POLL_INTERVAL`（`+0x0`）与 `POLL_TIMEOUT`（`+0x1`）两个合法寄存器，其余 28 个地址写报 `wrErr`（→ fault kind=1）、读报 `err=1`。**这就是「`0x300..0x320` 被用做什么」的答案：poll 配置窗口；本轮裁定把它搬走。**
- QWR1 的设备地址是 `inst(29,20)`（10 bit，`0x000..0x3FF`），数据是 `rs1`；QWR2 的基址是 `regBase = Cat(0, inst(11), inst(29,25))`（**只有 6 bit**，`0x00..0x3F`），两个字分别是 `rs1`（`regBase`）与 `rs2`（`regBase+1`）（[QueenDsaAdapter.scala:89-100](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaAdapter.scala#L89)）。**QWR2 够不到 `0x300` 以上，所以循环控制寄存器只能由 QWR1 访问**；反过来 SCHED 的 `0x02..0x05` 在 QWR2 的 6 位范围内，可由一条 QWR2 同拍写一对。
- SCHED 侧的写合法性只放行 `0x00`/`0x01` 与队列寄存器（[QueenSchedCtrl.scala:98-102](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L98)），因此 **SCHED 的 QWR1 写循环块会报 `wrErr`**：循环参数只能由本队列自己的命令流写；SCHED 侧只提供只读状态与终止（§3.8）。
- `FLUSH`（`funct3=3, cmd=10`）是 SCHED-only，前端对 GEMM/DMA 端点直接报 trap（[QueenDsaDecoder.scala:130-147](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L130)）；但**原始槽是软件手写的指令字、绕过前端**，因此循环控制器必须自己拒绝 `FLUSH`（§3.7 code 4）。

### 1.3 队列读侧的输出粒度

`QueenCmdQueueMem` 读侧把一个 32 字节包解析成槽，再按 `lanes` 条一组前缀有效地吐出去，**组不跨包**（[QueenCmdQueueMem.scala:387-412](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L387)）。下游只依赖 lane 序与前缀有效，不依赖 CPU 发出时的 lane 编号（`spec.md` §14.1）。本模块合成的组同样只需满足「lane 序 + 前缀有效」，因此可以按 `lanes` 条一组自由打包步进读/写。

### 1.4 取指与提交规则不再约束循环

队列只取**已提交**的包，而包只在含 `RUN` 或 `QRD` 槽时才提交（`spec.md` §14.1）。循环体改为寄存器表之后，循环体命令**不来自指令流**，这条规则对循环不再适用；软件只需要保证 `LOOP_START` 所在的包本身已提交（即该包含 `RUN` 或 `QRD` 槽，`LOOP_START` 本身是一条 QWR1，不构成提交条件）。

### 1.5 来源方案与裁定的关系

| 来源说法 | 与现状/裁定的关系 | 本计划的处理 |
| :--- | :--- | :--- |
| 读出 → 加步长 → 写回 | D-13 禁止体内 `QRD`；若用指令流里的 `QRD` 读回，会占 QRD 在途表槽且响应必须按 accept 序退休 | **已裁定采用读回累加**：循环控制器合成 `QRD` 命令注入 `QueenEndpointSync`，响应在循环期间由本模块自己消费（§3.6），不占在途表槽 |
| 各层步长（多层） | D-13 未定层数；多层需要多份计数器与可重入配置 | 本轮**单层**，多层列为非目标（P-3） |
| 各占几个字 | 一个表项管一个 32 位字即可覆盖「多字」需求 | 一个表项 = 一个 10 bit 设备地址 + 一个 32 bit 步长（P-5） |
| 步进对象 | QWR2 的 `regBase` 只有 6 位、两个字连续；参与地址需要精确匹配 | **已裁定只步进 QWR1**（P-7）；表里没有 QWR2 位置，需要连续两个字时软件配两个步进项 |
| 循环体里的非步进命令 | 指令流录制方案要缓存整段循环体，代价大且与取指提交规则纠缠 | **已裁定改为寄存器表**：4 个原始槽（`inst`+`rs1`+`rs2`），发射顺序 = 寄存器顺序 |

---

## 2. 目标

1. 软件在**本队列自己的命令流里**写一张循环配置表（16 个步进项 + 4 个原始槽）并写 `LOOP_START`，Queen 按轮执行：**每轮先读回参与寄存器的设备当前值、加步长、写回，再按寄存器顺序发射原始槽**，直到轮数用完。
2. 原始槽可以承载 `RUN`/`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*`/`FENCE`/`WAIT_*`/`TRACE_TAG`，每轮都真实执行，且**不步进**。
3. 不新增指令、不改 ISA 编码、不改设备侧寄存器排布、不占用设备配置空间（循环块落在已由 Queen 占用的 `0x300..0x3FF` 内）。
4. 循环参数与 `LOOP_START` **同流有序**（都在本队列里），不需要 SCHED 侧的跨通路顺序约定；poll 配置是静态旋钮，搬回 SCHED 后由软件保证「先配后用」。
5. 循环状态与终止可从 **SCHED 寄存器空间**访问，循环执行期间（队列流被阻塞）软件仍能观测与中止。
6. 非法配置（越界表项、非法原始槽、配置不完整、嵌套启动、运行期改表、设备读回错误）**必须报异步 fault**，不得静默降级成「跑一遍」。
7. 不动队列指针；循环执行不占内存总线带宽，只占设备寄存器读写通道。

非目标见 §6.4。

---

## 3. 设计

### 3.1 模块与接口

新增 `QueenLoopReplay(val cfg: QueenConfig, val queue: Int)`，`require(queue == 0 || queue == 1)`，GEMM/DMA 各一实例：

```
io.in          Flipped(Decoupled(Vec(lanes, Valid(QueenDsaCommand))))  // 接 decoder.io.gemm / dma
io.out         Decoupled(Vec(lanes, Valid(QueenDsaCommand)))           // 接 gemmSync.io.in / dmaSync.io.in
io.syncResp    Flipped(Decoupled(QueenDsaRegResp))                     // 接 sync.io.resp（run 态由本模块消费）
io.resp        Decoupled(QueenDsaRegResp)                              // 本队列 QRD 读循环块的应答 → QueenQrdTracker
io.devPending  Input(Bool())                                           // 本队列设备侧在途 QRD（QueenEndpointSync 新增输出）
io.abort       Input(Bool())                                           // SCHED LOOP_ABORT 终止本队列循环
io.wrErr       Output(Bool())                                          // 窗口内非本块/保留偏移写 → fault kind=1（接替 sync.io.wrErr）
io.loopErr     Output(Bool())                                          // 单拍脉冲 → fault kind=6
io.loopErrCode Output(UInt(3.W))                                       // kind=6 的 code
io.state       Output(UInt(32.W))                                      // → SCHED LOOP_STATE 本队列位段
io.iterLeft    Output(UInt(32.W))                                      // → SCHED LOOP_LEFT_*
io.flushing    Input(Bool())
io.idle        Output(Bool())
```

`QueenTop` 接线见 §3.6 与 §6.2。

### 3.2 循环块寄存器

每队列一个 64 地址块，块基址 `0x300 + 0x40*queue`（解码 `addr(9,6) === (0xC + queue)`）：

| 偏移 | 名称 | 读写 | 说明 |
| :--- | :--- | :--- | :--- |
| `+0x00` | `LOOP_ITER` | RW | 迭代轮数 N（`>= 1`），复位 0。写 0 → `loopErr`（code 0）并保持原值 |
| `+0x01` | `LOOP_START` | WO | 写入即启动循环（等 `devPending === 0` 后进入 `run`）。读回 `err=1`/`data=0` |
| `+0x02` | `LOOP_NSTEP` | RW | 参与步进的表项数 `0..loopParticipants`，复位 0 |
| `+0x03` | `LOOP_NRAW` | RW | 原始槽个数 `0..4`，复位 0 |
| `+0x04` | `LOOP_LEFT` | RO | 剩余轮数（含当前这一轮），复位 0 |
| `+0x05..+0x07` | 保留 | — | 写报 `loopErr`（code 2），读报 `err=1`/`data=0` |
| `+0x08 + 2k` | `LOOP_ADDR[k]` | RW | 步进项 k 的设备地址（10 bit，必须 `< 0x300`，否则 `loopErr`（code 1）且不置 `en_k`） |
| `+0x09 + 2k` | `LOOP_STEP[k]` | RW | 步进项 k 的步长（32 bit，按 2^32 回绕，不饱和） |
| `+0x28 + 3j` | `LOOP_RAW_INST[j]` | RW | 原始槽 j 的 32 位指令字；写入时校验（§3.7 code 4），非法则不置 `rawEn_j` |
| `+0x29 + 3j` | `LOOP_RAW_RS1[j]` | RW | 原始槽 j 的 `rs1` |
| `+0x2A + 3j` | `LOOP_RAW_RS2[j]` | RW | 原始槽 j 的 `rs2` |
| `+0x34..+0x3F` | 保留 | — | 同 `+0x05` |

`k = 0 .. cfg.loopParticipants - 1`（默认 4，**上限 16**），`k >= loopParticipants` 的表项偏移按保留处理。`j = 0..3` 固定 4 个原始槽。K=16 时整块用到 `+0x00..+0x33`（52 个地址），`+0x34..+0x3F` 保留。

口径：

- **本模块是 `0x300..0x3FF` 的唯一主人**：本队列的块按上表读写；**另一条队列的块与 `0x380..0x3FF` 一律不转发给设备**，写报 `io.wrErr`（→ fault kind=1，与现状口径一致）、读由本模块应答 `err=1`/`data=0`。`QueenEndpointSync` 的窗口分支因此整体删除（§3.10）。
- **可读**（2026-12-11 裁定）：本队列 `QRD` 落在 `0x300..0x3FF` 时由本模块拦截并自行应答，**不转发给设备**。为保持 QRD 按请求序写回，本地应答必须等**本队列设备侧在途 QRD 全部返回**（`io.devPending === false`）；等待期间不转发任何命令、不接收新组，队列自然停在本级。
- **窗口写永不转发**：本块寄存器与保留偏移的 `QWR1` 写在本级消费，不出现在下游命令流上。
- `en_k` 由「`LOOP_ADDR[k]` 被合法写过」置位，复位清零；`rawEn_j` 由「`LOOP_RAW_INST[j]` 被合法写过」置位，复位清零。
- `iterValid` 由「`LOOP_ITER` 被合法写过」置位，复位清零；`LOOP_START` 时 `iterValid = 0` 报 `loopErr`（code 0，P-11：宁报故障也不静默按 N=1 跑）。
- **配置寄存器不随 flush 复位**（`iterReg`/`iterValid`/`nStep`/`nRaw`/`addr_k`/`step_k`/`en_k`/`rawInst_j`/`rawRs1_j`/`rawRs2_j`/`rawEn_j`），与 SCHED 侧 poll 寄存器的口径一致；flush 只清执行态（§3.9）。

### 3.3 循环执行

两态：`pass`（默认）与 `run`。

| 状态 | 行为 |
| :--- | :--- |
| `pass` | 直通。`0x300..0x3FF` 的 QWR1/QRD 被本级消费（本块按 §3.2 读写，其余拒绝）；其它命令原样转发 |
| `run` | `io.in.ready = 0`（本队列命令流整体停在本级），`io.out` 由本模块合成；按轮执行 `rd → wr → raw` 三相 |

`run` 态每轮的三相：

| 相 | 行为 |
| :--- | :--- |
| `rd` | 按 `k = 0..NSTEP-1` 合成 `QRD`（`funct3=2`、`addr = LOOP_ADDR[k]`、`rs1=rs2=0`），按 `lanes` 条一组注入 `io.out`；每收到一条 `io.syncResp` 写入 `acc_k`（按请求序）。收齐 `NSTEP` 条后转 `wr` |
| `wr` | 按 `k = 0..NSTEP-1` 合成 `QWR1`（`funct3=1`、`addr = LOOP_ADDR[k]`、`rs1 = acc_k + step_k`），按 `lanes` 条一组注入。发完转 `raw` |
| `raw` | 按 `j = 0..NRAW-1` 逐个注入原始槽（每组 1 条，lane 0 有效）。发完本轮结束：`iterLeft -= 1`，`iterLeft == 0` 回 `pass`，否则回 `rd` |

要点：

- **`LOOP_START` 独占一拍消费**；同组内排在它之后的 lane 留在 `pkt` 里不动，等循环全部结束后再按原序转发，保证程序序。
- **启动前等 `devPending === 0`**（P-16）：`LOOP_START` 在 `io.devPending =/= 0` 时原地等待、不消费、不报错。理由见 §3.6——这是响应归属的时间分界点。
- 启动校验（`LOOP_START` 消费时）：`iterValid`（否则 code 0）；已在 `run`（code 3）；`NSTEP > loopParticipants` 或 `NRAW > 4`（code 3）；`k < NSTEP` 中有 `en_k = 0` 或 `j < NRAW` 中有 `rawEn_j = 0`（code 3）；`NSTEP == 0 && NRAW == 0`（code 3）。校验失败 → `loopErr` + **不进入 `run`**（循环不发生，命令流继续按原序推进）。
- 合成组只需满足「lane 序 + 前缀有效」（§1.3），与原包分组无关。
- 轮数语义：`LOOP_ITER = N` 时总共执行 N 轮，**每一轮都先读回再写**（不缓存首轮值，2026-12-11 裁定）。
- `NSTEP = 0` 且 `NRAW > 0` 合法：纯「每轮重复执行原始槽」的循环。

### 3.4 参与寄存器步进（读回累加，2026-12-11 裁定）

- **地址不变，只步进数据**（P-7）：`QWR1` 的 `addr = LOOP_ADDR[k]` 固定，`rs1 = acc_k + step_k`，32 位回绕、不饱和。
- `acc_k` 每轮开头从设备读回，**不是**软件首轮写入的值；因此第 i 轮写回的值 = 第 i 轮轮首设备值 + `step_k`。软件若希望「绝对值序列」，需要设备寄存器本身可读且语义支持。
- 多个表项配同一地址：不检查、不报错，各自独立读回累加（结果相同），只是浪费读通道（P-15）。
- `LOOP_STEP[k] = 0` 合法：每轮写回同一值，等价于「不步进」。
- 读回与写出走同一条 `sync → ctrl → adapter` 有序通路，设备按接受序看到「上一轮写 beat → 本轮读 beat」，因此**不需要下游排空门控**；只需要设备侧满足下面这条义务。
- **设备侧义务（新增，写进 `queenHarewareInterface.md`）**：**同一端点上先接受的写 beat 必须对后接受的 READ beat 可见**。`QueenDsaRegIf` 的 shadow 语义（写接受即更新、读组合读出）已满足；接真实 WorkerBee/ForagerBee 前须核对（§7 R-4）。
- 读回 `err=1` → `loopErr`（code 6）+ abort。
- 原始槽**不步进**；`RUN` 的 `swTag`（`rs2`）在 N 轮内逐字相同（§7 R-5）。

### 3.5 原始槽

每个原始槽 = `inst`（32 bit）+ `rs1`（32 bit）+ `rs2`（32 bit），即一条完整的 `QueenDsaCommand`。写入 `LOOP_RAW_INST[j]` 时校验 `inst`（非法 → `loopErr` code 4，丢弃该写、不置 `rawEn_j`）：

| 校验项 | 合法值 |
| :--- | :--- |
| `inst[14:12]`（funct3） | 必须 `3'b011`（QCTRL）。`QWR1`/`QWR2`/`QRD` 一律非法（P-8） |
| `inst[29:26]`（cmd） | `FENCE(0)`/`WAIT_EVENT(1)`/`WAIT_TIMELINE(2)`/`SIGNAL_TIMELINE(3)`/`SIGNAL_EVENT(4)`/`TRACE_TAG(5)`/`POLL_EQ(6)`/`ATOMIC_RMW(8)`/`RUN(9)`；`7`（保留）、`10`（`FLUSH`）、`11..15` 非法 |
| `inst[25]` | 只有 `SIGNAL_EVENT` 可为 0/1，其余必须为 0 |
| `inst[31:30]`（endpoint） | 必须等于本队列（GEMM=`0`、DMA=`1`）——原始槽无法指向另一个端点 |
| `inst[6:0]`（opcode） | **不校验**：下游只解 funct3/cmd/aux/addr/rs1/rs2，opcode 无功能含义 |

发射：每个原始槽独占一组（lane 0 有效、其余无效）注入 `io.out`。执行位置由指令类型决定——`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 由 `QueenEndpointSync` 消费，`FENCE`/`WAIT_*`/`TRACE_TAG` 由 `QueenEndpointCtrl` 消费，`RUN` 由 `QueenDsaAdapter` 下发设备（`swTag = rs2` 原样透传）。**`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 不会发到设备**，与裁定一致。

### 3.6 响应路由

`QueenDsaRegResp` 只有 `data`/`err`、**没有 tag**，因此归属必须由 Queen 自己保证。本机制用**时间分界**代替归属 FIFO：

- 循环读回**不经前端**（不占 `QueenQrdTracker` 的在途表槽），因此它们的响应**不能**进 tracker。
- `LOOP_START` 等到 `io.devPending === 0` 才进入 `run`：此刻指令流的设备 QRD 应答已全部交付给 tracker（`QueenEndpointSync` 的 `devRespValid` 要求 `devPending =/= 0`，最后一条应答交付后计数才归零），此后 `sync.io.resp` 的每一条都属于循环读回。
- 循环期间上游被阻塞（`io.in.ready = 0`），不会出现新的指令流 QRD 与循环读回混淆。

`QueenTop` 接线：

```
// run 态：sync 的设备应答全部归循环控制器；pass 态：照旧给 QRD 在途表
sync.io.resp.ready     := Mux(loop.io.active, loop.io.syncResp.ready, qrd.io.resp(q).ready)
loop.io.syncResp.valid := sync.io.resp.valid && loop.io.active
qrd.io.resp(q).valid   := loop.io.resp.valid || (sync.io.resp.valid && !loop.io.active)
qrd.io.resp(q).bits    := Mux(loop.io.resp.valid, loop.io.resp.bits, sync.io.resp.bits)
loop.io.resp.ready     := qrd.io.resp(q).ready
```

- `loop.io.resp`（循环块寄存器读的本地应答）只在 `pass` 态产生，`loop.io.syncResp` 只在 `run` 态消费，两者在时间上互斥。
- `QueenEndpointSync` 需新增输出 `io.devPending: Output(Bool())`（`devPending =/= 0.U`）。
- **读回在途上限**：`rd` 相一次发完 `NSTEP` 笔读，设备侧在途读最多 `NSTEP <= loopParticipants` 笔，而 `QueenEndpointSync.devPending` 的位宽是 `log2Ceil(cfg.qrdDepth + 1)`，因此 `QueenConfig` 加 `require(cfg.qrdDepth >= cfg.loopParticipants)`（P-19）。

### 3.7 合法性检查与故障

两类故障出口：

| 出口 | 用途 | 顶层 fault |
| :--- | :--- | :--- |
| `io.wrErr` | 窗口内非本块地址、另一条队列的块的写 | **kind=1**（配置写非法地址，code 0），接替 `QueenEndpointSync.io.wrErr` |
| `io.loopErr` + `io.loopErrCode` | 循环机制自身的非法情形 | **kind=6**，endpoint = 队列号，code 见下表 |

kind=6 占用 `faultKindWidth = 3` 内的空闲编码（现用 0..5），**kind=5/code 2 留给 D-8 远期规划**（P-12）。

| code | 情形 | 处理 |
| :--- | :--- | :--- |
| 0 | 写 `LOOP_ITER = 0`；或 `LOOP_START` 时 `iterValid = 0` | 丢弃该写（保持原值）/ 不启动 |
| 1 | 写 `LOOP_ADDR[k] >= 0x300` | 丢弃该写，不置 `en_k` |
| 2 | 写/读本块保留偏移（含 `k >= loopParticipants` 的表项） | 丢弃该写 / 读回 `err=1` |
| 3 | 时序或配置非法：`LOOP_START` 时已在 `run`（嵌套）；`NSTEP > loopParticipants` 或 `NRAW > 4`；`k < NSTEP` 有 `en_k = 0` 或 `j < NRAW` 有 `rawEn_j = 0`；`NSTEP == 0 && NRAW == 0`；`run` 期间出现循环窗口写 | 前五项不启动；最后一项 **abort** |
| 4 | 原始槽 `inst` 非法（§3.5 的四项校验） | 丢弃该写，不置 `rawEn_j` |
| 5 | 保留 | — |
| 6 | 设备读回 `err=1` | **abort** |
| 7 | 保留 | — |

处理规则：

- **配置期非法**（`pass` 态的非法写）：丢弃该写 + `loopErr`，**不 abort**（此时没有循环在跑）。
- **启动校验失败**：`loopErr` + **不进入 `run`**，命令流按原序继续推进——软件通过 fault 得知「循环没有发生」。
- **运行期非法**（`run` 期间窗口写、读回 `err=1`）：`loopErr` + **abort**。abort = 清 `run`/三相索引/`iterLeft`/`acc_k`/`rdRespCnt`，回到 `pass`，**配置寄存器保留**，`LOOP_STATE` 的「已 abort」位 sticky 到下一次 `LOOP_START` 或 flush。已注入下游的命令无法收回。
- 循环块内的 `QRD` 在 `pass` 态由本级应答（受 `devPending === 0` 门控）；`run` 态上游被阻塞，不会出现。

### 3.8 SCHED 侧

**poll 配置寄存器（2026-12-11 裁定，搬出 DSA 地址段）**：

| 地址 | 名称 | 读写 | 复位 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0x02` | `POLL_INTERVAL_GEMM` | RW | 8 | GEMM 队列 `POLL_EQ` 失配后的重读间隔（cycle）；**写 0 非法**（报 `wrErr` 且保持原值） |
| `0x03` | `POLL_TIMEOUT_GEMM` | RW | 0 | GEMM 队列一条 `POLL_EQ` 的最大 cycle 数；**0 = 禁用** |
| `0x04` | `POLL_INTERVAL_DMA` | RW | 8 | 同上，DMA 队列 |
| `0x05` | `POLL_TIMEOUT_DMA` | RW | 0 | 同上，DMA 队列 |

- `0x02..0x05` 在 QWR2 的 6 位 `regBase` 范围内，`0x02/0x03` 与 `0x04/0x05` 各可由一条 `QWR2` 同拍写；因此 `wrLegal` 对这四个地址**不受 `w1` 门控**。
- 四个寄存器都是静态配置旋钮，**不随 flush 复位**（与现有 `qBase`/`qCap`/`qPackTimeout` 口径一致）。
- **软件义务（口径变更）**：poll 配置不再与本队列的 `POLL_EQ` 同流有序（[spec.md:710](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/spec.md#L710) 记录的「落在队列侧是为了保持程序顺序」这条理由随本次裁定作废）。软件必须在入队含 `POLL_EQ` 的队列命令**之前**写好 poll 配置；配置只在初始化时改，运行期不再调整。

**循环状态与终止（2026-12-11 裁定）**——只能由 QWR1 访问（QWR2 够不到 `0x70` 以上）：

| 地址 | 名称 | 读写 | 说明 |
| :--- | :--- | :--- | :--- |
| `0x7A` | `LOOP_STATE` | RO | bit0 GEMM 执行中、bit1 DMA 执行中、bit2 GEMM 已 abort、bit3 DMA 已 abort、bit4 GEMM 读回在途、bit5 DMA 读回在途，其余读 0 |
| `0x7B` | `LOOP_LEFT_GEMM` | RO | GEMM 剩余轮数（32 bit） |
| `0x7C` | `LOOP_LEFT_DMA` | RO | DMA 剩余轮数（32 bit） |
| `0x7D` | `LOOP_ABORT` | WO | bit0 终止 GEMM 循环、bit1 终止 DMA 循环；写 1 立即终止（abort 语义：清执行态、保留配置）。读回 `err=1`/`data=0` |

- `0x7A` 当前是保留地址，`QueenSchedCtrlSpec` 有一条「`0x7A` 仍为保留地址」的用例，`2026-12-10` opt 文档也写明 `0x7A` 保持保留 —— 实施时必须同步改这两处。
- SCHED 侧读循环状态**不需要** `devPending` 门控：SCHED 通路与 GEMM/DMA 队列无顺序关系，QRD 在途表按来源分 FIFO 吸收乱序。
- `QueenSchedCtrl` 新增 IO：`pollInterval: Output(Vec(2, UInt(32.W)))`、`pollTimeout: Output(Vec(2, UInt(32.W)))`、`loopState: Input(UInt(32.W))`、`loopLeft: Input(Vec(2, UInt(32.W)))`、`loopAbort: Output(Vec(2, Bool()))`；`wrLegal` 放行 `0x02..0x05` 与 `0x7D`（QWR1），`rdLegal` 放行 `0x02..0x05` 与 `0x7A..0x7C`。

### 3.9 flush 与 idle

- `io.flushing`：`in.ready` 恒 1 让队列排空、整包丢弃（与现有三个模块一致）；清 `active`/`base`/`run`/三相索引/`iterLeft`/`acc_k`/`rdRespCnt` 与 sticky abort 位；**保留**配置寄存器（§3.2）。
- `io.idle := !active && !run`；`QueenTop` 的 `dispatchIdle` 与 `flush.io.drained` 都要纳入，否则循环中途 flush 会提前 ack。
- `io.abort`（SCHED 终止）与 flush 的区别：abort 不清配置、不清 sticky 之外的任何状态；flush 额外清 sticky abort 位。

### 3.10 现有模块的改动

**`QueenEndpointSync`**（poll 搬走 + 窗口交由循环控制器）：

| 改动 | 说明 |
| :--- | :--- |
| 删除窗口分支 | `window`/`ownWindow`/`isIntervalAddr`/`isTimeoutAddr`/`rdOk`/`winWr`/`winRd`/`wrOk`/`localResp`/`localReady`/`pollInterval`/`pollTimeoutReg` 全部删除；`candSync` 只剩四类同步命令 |
| 删除 `io.wrErr` | 窗口写非法改由 `QueenLoopReplay.io.wrErr` 报 kind=1；`QueenTop` 的两条 `FaultSrc(sync.io.wrErr, 1, …)` 改为接循环控制器 |
| 新增输入 | `io.pollInterval: Input(UInt(32.W))`、`io.pollTimeout: Input(UInt(32.W))`，来自 `QueenSchedCtrl` |
| 新增输出 | `io.devPending: Output(Bool())`（`devPending =/= 0.U`） |
| 收敛 | `supported` 与 `aloneDone` 收敛到 `SIGNAL_EVENT`/`SIGNAL_TIMELINE`/`POLL_EQ`/`ATOMIC_RMW`（`alone` 不再可能是 QWR1/QRD）；`io.resp` 只剩设备应答分支 |

**`QueenSchedCtrl`**：`0x02..0x05` poll 寄存器（写/读/复位口径见 §3.8）、`0x7A..0x7D` 循环状态与终止、寄存器映射注释同步。

**`QueenDsaAdapter` / `QueenEndpointCtrl` / `QueenQrdTracker` / `QueenCmdQueueMem` / `QueenMemMaster` / `QueenMemArbiter`**：**不改**。

### 3.11 `QueenConfig` 新增

| 参数 | 默认 | `require` | 用途 |
| :--- | :--- | :--- | :--- |
| `loopParticipants` | 4 | `1..16`；`qrdDepth >= loopParticipants` | 步进表项数（上限 16，2026-12-11 裁定）；第二个 `require` 保证 `rd` 相的在途读不溢出 `QueenEndpointSync.devPending` |

`loopBodyMax` **取消**（不再有循环体缓存）。`faultKindWidth` 的 `require` 注释与文档口径从「容纳 kind 0..5」改为「容纳 kind 0..6」，位宽仍是 3。

---

## 4. 与既有裁定的关系

| 裁定 | 本计划如何遵守 |
| :--- | :--- |
| D-13（边界，2026-12-11 修订地址段） | 参数在 `0x300..0x37F` 内独立成段、只 QWR1 可读写；目标地址 `< 0x300`；循环体由寄存器表描述，原始槽只允许 `QCTRL` 且写入时校验 |
| D-15（窗口在 Queen 队列侧） | `0x300..0x3FF` 整段由 `QueenLoopReplay` 拦截，不转发给设备、不占设备配置空间；三份文档写明 DSA 不得占用该段 |
| C-5（体内 `SIGNAL_TIMELINE` 显式赋值单调不减） | 原始槽里的 `SIGNAL_*` **不参与步进**，每轮赋同一值，天然单调不减；`queenISA.md` 仍建议只用自增 |
| D-19 / D-20（固定 ID、不乱序预取） | 循环执行不产生任何内存总线访问；读回只占设备寄存器读通道，队列读写流量与 ID 段不变 |
| D-8（远期规划） | kind=5/code 2 留给多 Score 越权检测；循环故障改用 **kind=6**（P-12） |
| D-6（QRD 在途表） | 循环读回**不占**在途表槽、不经 tracker，QRD 总数上限口径不变 |

---

## 5. 裁定项（需确认后才能开工）

| 编号 | 议题 | 建议 | 影响 |
| :--- | :--- | :--- | :--- |
| P-1 | 机制形态 | **已裁定：寄存器表驱动**（2026-12-11） | 无循环体缓存、无 `LOOP_BEGIN`/`LOOP_END`、无录制状态机；循环体完全由 16 步进项 + 4 原始槽描述，发射顺序 = 寄存器顺序 |
| P-2 | 前馈累加 **vs** 读设备寄存器后写回 | **已裁定：读回累加**（2026-12-11） | 每轮开头合成 `QRD` 读回设备当前值，不缓存首轮值 |
| P-3 | 层数 | **建议：单层**，多层列为非目标 | 多层需要多份计数器与可重入配置；来源提到「各层步长」，本轮不做 |
| P-4 | 段内地址切分 | **已裁定：`0x300..0x33F` = GEMM、`0x340..0x37F` = DMA、`0x380..0x3FF` 保留**（2026-12-11，poll 搬走后 64 地址对齐） | 解码 `addr(9,6) === 0xC + q`；K=16 + 4 原始槽共 52 个地址，一个 64 地址块够用 |
| P-5 | 步进表项数 K | **已裁定：上限 16**，默认 4 | 每项约 75 flop（10 bit 地址 + 32 bit 步长 + 32 bit 读回值 + `en`） |
| P-6 | 原始槽个数 | **建议：固定 4，不参数化** | 裁定说「后 4 个」；参数化只会让寄存器映射与校验多一层条件 |
| P-7 | 步进对象 | **已裁定：只步进 QWR1 的数据，地址不变** | 表里没有 QWR2 位置；需要连续两个字时软件配两个步进项 |
| P-8 | 原始槽允许的指令 | **建议：只允许 `QCTRL`**（`FENCE`/`WAIT_*`/`SIGNAL_*`/`TRACE_TAG`/`POLL_EQ`/`ATOMIC_RMW`/`RUN`），禁止 `QWR1`/`QWR2`/`QRD`/`FLUSH` | 允许 QWR 会让「步进项 vs 常量写」两套语义混在一张表里；允许 QRD 会让响应归属与在途表口径复杂化 |
| P-9 | 原始槽写入时是否校验 | **建议：校验**（funct3/cmd/bit25/endpoint），非法报 code 4 且不置 `rawEn_j` | 原始槽绕过前端合法性检查，不校验就会把非法指令注入下游、触发 `QueenEndpointSync`/`QueenEndpointCtrl`/`QueenDsaAdapter` 的 assert |
| P-10 | 发射顺序 | **已裁定：寄存器顺序**（步进项全部在前，原始槽在后） | 没法在两条步进写之间插一个 `POLL_EQ`；常见「配置 → RUN → poll → signal」够用 |
| P-11 | `LOOP_ITER = 0` / 未配 `LOOP_ITER` | **建议：报 `loopErr`**（不静默按 N=1） | 静默降级会「跑一遍就结束」，软件以为循环了；故障更安全 |
| P-12 | 故障编码 | **建议：kind=6（code 0..6），endpoint = 队列** | kind=5/code 2 留给 D-8 远期规划；`faultKindWidth = 3` 内 kind 6/7 空闲，无需加宽 |
| P-13 | 循环寄存器是否可读 | **已裁定：可读**（2026-12-11） | 本队列 QRD 读 `0x300..0x3FF` 由循环控制器应答，等 `devPending === 0`；`QueenEndpointSync` 需新增 `devPending` 输出 |
| P-14 | flush 是否清循环配置寄存器 | **建议：不清**（只清执行态） | 与 SCHED 侧 poll 寄存器的口径一致 |
| P-15 | 多个表项配同一地址 | **建议：不检查、不报错** | 软件错误但语义确定；加检查要多一组比较器 |
| P-16 | `LOOP_START` 时 `devPending =/= 0` | **建议：原地等待**（不消费、不报错） | 这是响应归属的时间分界点（§3.6）；等待上限是当前在途读笔数，不引入新故障 |
| P-17 | 状态与终止通路 | **已裁定：SCHED 寄存器空间**（2026-12-11），`0x7A..0x7D` | 循环期间队列流被阻塞，只能走 SCHED；`0x7A` 现为保留地址，需同步改 `QueenSchedCtrlSpec` 与 `2026-12-10` opt 文档 |
| P-18 | poll 寄存器位置 | **已裁定：SCHED `0x02..0x05`**（2026-12-11） | `QueenEndpointSync` 删窗口分支、poll 改输入、删 `io.wrErr`；`0x300..0x3FF` 整段留给循环控制器 |
| P-19 | 读回在途上限 | **建议：`require(cfg.qrdDepth >= cfg.loopParticipants)`** | `rd` 相一次发完 `NSTEP` 笔读，在途最多 `loopParticipants` 笔；`devPending` 位宽是 `log2Ceil(qrdDepth+1)`，不加约束会回绕 |
| P-20 | 循环读回响应归属 | **建议：时间分界**（`LOOP_START` 等 `devPending === 0`），不引入归属 FIFO | 循环期间上游被阻塞，分界之后 `sync.io.resp` 的每一条都属于循环读回；比 `devOwner` FIFO 少一组状态 |

---

## 6. 实施计划

### 6.1 阶段划分与合入顺序

| 阶段 | 内容 | 依赖 |
| :--- | :--- | :--- |
| A | **poll 搬回 SCHED**：`QueenSchedCtrl` 新增 `0x02..0x05` 与 `pollInterval`/`pollTimeout` 输出；`QueenEndpointSync` 删窗口分支、poll 改输入、删 `io.wrErr`、新增 `devPending` 输出；`QueenTop` 的两条 kind=1 fault 源改接；`QueenEndpointSyncSpec`/`QueenTopSpec`/`QueenConfigPathSpec`/`QueenSchedCtrlSpec` 同步 | 无（可独立先行） |
| B | 循环块寄存器 + 合法性 + 接线：新增 `QueenLoopReplay` 骨架（拦截 `0x300..0x3FF`、报 `io.wrErr`/`loopErr`，不执行循环）、`QueenConfig.loopParticipants`、`QueenTop` 接线（resp 合并与归属分流、fault kind=1/6、`idle`）、`QueenLoopReplaySpec` 窗口/合法性用例 | A |
| C | 循环执行：`LOOP_START`/`LOOP_NSTEP`/`LOOP_NRAW`/`LOOP_LEFT`、表项与原始槽、rd/wr/raw 三相、读回累加、abort/flush/idle | B |
| D | SCHED 侧循环状态与终止：`0x7A..0x7D`、`QueenSchedCtrl` IO、`QueenTop` 接线、`QueenSchedCtrlSpec` 与 `2026-12-10` opt 文档同步 | C |
| E | 文档同步 + 顶层端到端 + `*Queen*` 全量回归 | A..D |
| F | 重新发射 `src/queen/verilog`（2026-12-11 裁定：与循环机制一并发射，不单独发） | E |

每阶段单独回归；A/B/C/D 可合并成一次回归但**分开提交**。

### 6.2 修改点（文件 × 改动）

| 文件 | 改动 |
| :--- | :--- |
| 新增 `QueenLoopReplay.scala` | 循环块寄存器（`LOOP_ITER`/`LOOP_START`/`LOOP_NSTEP`/`LOOP_NRAW`/`LOOP_LEFT`/`LOOP_ADDR[k]`/`LOOP_STEP[k]`/`LOOP_RAW_{INST,RS1,RS2}[j]`/`en_k`/`rawEn_j`/`iterValid`）、`0x300..0x3FF` 拦截与拒绝、`pass`/`run` 两态与 rd/wr/raw 三相、合成 `QRD`/`QWR1`/原始槽注入、读回累加、循环寄存器读的 `devPending` 门控应答、合法性检查与 `wrErr`/`loopErr`/`loopErrCode`、`abort`/`flushing`/`idle` |
| [QueenConfig.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenConfig.scala) | 新增 `loopParticipants: Int = 4`（`require(1..16)`、`require(qrdDepth >= loopParticipants)`）；`faultKindWidth` 的 `require` 注释改为容纳 kind 0..6 |
| [QueenEndpointSync.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointSync.scala) | 删除窗口分支与 `pollInterval`/`pollTimeoutReg` 本地寄存器；新增 `io.pollInterval`/`io.pollTimeout` 输入与 `io.devPending` 输出；删除 `io.wrErr`；`supported`/`aloneDone` 收敛到四类同步命令 |
| [QueenSchedCtrl.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala) | 新增 `0x02..0x05` poll 寄存器（`wrLegal` 不受 `w1` 门控、`POLL_INTERVAL` 写 0 报 `wrErr`、`rdLegal` 与数据 mux）与 `pollInterval`/`pollTimeout` 输出；新增 `loopState`/`loopLeft`/`loopAbort` IO 与 `0x7A..0x7D`；寄存器映射注释同步 |
| [QueenTop.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala) | 例化两个 `QueenLoopReplay(cfg, 0/1)`，插在 `decoder.io.gemm`/`decoder.io.dma` 与 `gemmSync.io.in`/`dmaSync.io.in` 之间（[:88-89](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L88)）；`qrd.io.resp(q)` 改为 §3.6 的合并与归属分流（[:82-83](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L82)）；两条 `FaultSrc(sync.io.wrErr, 1, …)` 改为接循环控制器（[:206-207](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L206)）；`srcs` 末尾追加两条 `FaultSrc(loop.io.loopErr, 6, q.U, loop.io.loopErrCode)`（[:197-219](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L197)）；`dispatchIdle` 与 `flush.io.drained` 纳入两个 `idle`（[:141-144](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L141)、[:153](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L153)）；`gemmSync.io.pollInterval`/`pollTimeout` 接 `schedCtrl` |
| 测试 | 新增 `QueenLoopReplaySpec`（窗口读写与可读性、拒绝路径、合法性、轮数、读回累加数值、原始槽发射顺序与执行位置、abort、flush、idle、随机流量 + 参考模型）；`QueenSchedCtrlSpec` 改 `0x7A` 保留用例并补 `0x02..0x05` 与 `0x7A..0x7D`；`QueenEndpointSyncSpec` 删窗口用例、poll 改由输入驱动；`QueenTopSpec` 补端到端循环用例与 poll 搬移回归；`QueenConfigPathSpec` 补新参数封装 |
| 文档 | `queenISA.md`（poll 寄存器搬 SCHED 的软件义务、循环块寄存器表、原始槽编码约束、SCHED `0x7A..0x7D`、kind=6 码表、DSA 不得占用 `0x300..0x3FF`、验收项）；`queenHarewareInterface.md`（§15.1 窗口表与「设备不得占用」义务、设备侧「写对后读可见」义务、kind=6、poll 寄存器新位置、新增循环章节）；`spec.md`（§8.3.1 SCHED 寄存器表、§8.3.2 窗口表、QN-F021、异常表、§14.1 限制、Feature 条目与版本号）；`2026-12-08` opt 文档的 Q-6 / T-1 / D-13 / §5.7 行；`2026-12-10` opt 文档的 `0x7A` 保留说明 |

### 6.3 验收点

1. **无循环零 diff**：不写任何循环块寄存器时，`QueenLoopReplay` 逐拍透传，三个下游模块与各自 spec 无 diff；`io.gemmResp` 的行为与现状一致。
2. **poll 搬移**：SCHED `0x02..0x05` 读写口径正确（`POLL_INTERVAL` 复位 8、写 0 报 `wrErr` 且保持原值、`POLL_TIMEOUT` 复位 0）；一条 `QWR2` 可同拍写 `0x02/0x03`；`QueenEndpointSync` 的 `POLL_EQ` 间隔/超时由 SCHED 驱动；`0x300..0x31F` 不再是 poll 窗口（写报 `wrErr`、读 `err=1`）。
3. **窗口拦截与可读**：`QWR1` 写本队列循环块不出现在下游命令流上；写另一条队列的块或 `0x380..0x3FF` 报 `wrErr`（kind=1）且不转发给设备；`QRD` 读循环块由循环控制器应答，`devPending =/= 0` 时不抢先应答；`LOOP_START`/保留偏移读回 `err=1`/`data=0`。
4. **轮数与顺序**：`LOOP_ITER = N` 时下游恰好收到 N 轮，每轮顺序为「`NSTEP` 条读回 → `NSTEP` 条写 → `NRAW` 个原始槽」；`LOOP_START` 之后恢复直通，同组内排在 `LOOP_START` 之后的 lane 在循环结束后按原序转发。
5. **读回累加数值**：第 i 轮写回的数据 = 第 i 轮轮首设备值 + `step`（32 位回绕）；`step = 0` 时每轮同值；多表项同地址各自独立；未写过的表项不参与（`LOOP_START` 报 code 3）。
6. **原始槽**：每个原始槽独占一组注入；`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 每轮各执行一次且不发到设备；`FENCE`/`WAIT_*`/`TRACE_TAG` 由端点控制器消费；`RUN` 每轮下发一次且 `swTag` 逐字相同；非法原始槽（funct3/cmd/bit25/endpoint）写入报 kind=6/code 4 且不置 `rawEn_j`。
7. **响应归属**：`LOOP_START` 在 `devPending =/= 0` 时原地等待；进入 `run` 后 `sync.io.resp` 全部归循环控制器、tracker 不收到循环读回的应答；指令流 QRD 的应答仍回 tracker 且写回顺序不变。
8. **合法性**：§3.7 的各类非法情形各自报 `loopErr`（顶层 `fault{kind=6, endpoint=队列, code}`）；配置期非法不 abort、启动校验失败不进入 `run`、运行期非法 abort 且配置寄存器保留；`LOOP_STATE` 的「已 abort」位 sticky 到下一次 `LOOP_START` 或 flush。
9. **读回错误**：设备读回 `err=1` 报 kind=6/code 6 并 abort；abort 后不再注入后续命令。
10. **SCHED 状态与终止**：循环执行期间 `QRD endpoint=SCHED` 读 `0x7A..0x7C` 能拿到执行中/剩余轮数/已 abort；写 `0x7D` 立即终止对应队列的循环且配置寄存器保留；`0x7A..0x7C` 写报 `wrErr`、`0x7D` 读报 `err=1`。
11. **flush**：循环中途 flush，执行态清零、配置寄存器保留、`idle` 在循环期间为 0、flush 后不残留循环命令。
12. **寄存器**：`LOOP_ITER`/`LOOP_NSTEP`/`LOOP_NRAW`/`LOOP_ADDR[k]`/`LOOP_STEP[k]`/`LOOP_RAW_*[j]`/`LOOP_LEFT` 复位值与读写口径符合 §3.2；保留偏移写报 code 2、读报 `err=1`。
13. **参数化**：`loopParticipants` 取不同值（含 K=16）时表项数、寄存器解码与 `qrdDepth` 约束随之变化。
14. **回归**：`*Queen*` 全量绿（当前基线 214 项）。

### 6.4 非目标

- 不做多层循环（P-3）。
- 不做地址步进（P-7）；不步进原始槽的任何字段。
- 不缓存首轮写入值（已裁定读回累加）。
- 不做指令流循环体录制/重放（已裁定改为寄存器表）。
- 不新增指令、不改 ISA 编码、不改设备侧寄存器排布、不占设备配置空间。
- 不改 `QueenCmdQueueMem` 的指针、提交与取指逻辑。
- 不改 `QueenEndpointCtrl`/`QueenDsaAdapter`/`QueenQrdTracker`/`QueenMemMaster`/`QueenMemArbiter`。
- 不做「队列停机」机制；非法循环只报 fault（配置期/启动期不启动，运行期 abort）。
- 不做多 Score 越权检测（D-8 远期规划）。

---

## 7. 风险

| 编号 | 风险 | 缓解 |
| :--- | :--- | :--- |
| R-1 | 原始槽是软件手写的指令字、绕过前端合法性检查，非法编码会注入下游并触发 `QueenEndpointSync`/`QueenEndpointCtrl`/`QueenDsaAdapter` 的 assert | 写入 `LOOP_RAW_INST[j]` 时校验 funct3/cmd/bit25/endpoint，非法报 code 4 且不置 `rawEn_j`（P-9）；验收点 6 |
| R-2 | 读回在途笔数超过 `QueenEndpointSync.devPending` 的位宽会回绕 | `require(cfg.qrdDepth >= cfg.loopParticipants)`（P-19）；验收点 13 |
| R-3 | 响应归属依赖「`LOOP_START` 等 `devPending === 0`」这一时间分界，若被绕过会把指令流 QRD 的应答喂给循环控制器 | `LOOP_START` 未满足时原地等待（P-16）；`run` 态 `io.in.ready = 0` 挡住新指令流 QRD；验收点 7 |
| R-4 | 读回依赖设备「先接受的写对后接受的读可见」；真实设备若把写延后到 `RUN` 才生效，读回会拿到旧值 | 写进 `queenHarewareInterface.md` 的设备侧义务；`QueenDsaRegIf` 的 shadow 语义已满足；接真实 WorkerBee/ForagerBee 前须核对 |
| R-5 | `RUN` 的 `swTag` 在 N 轮内重复 | 文档写明；若设备侧要求 tag 唯一，改用设备侧计数器或不在原始槽里放 `RUN` |
| R-6 | 原始槽里的 `POLL_EQ` 用的是 SCHED 配的 poll 间隔/超时；循环期间软件若改 poll 配置会改变循环内行为 | 文档写明 poll 是初始化期静态配置、运行期不改（§3.8） |
| R-7 | `0x300..0x3FF` 改由循环控制器接管后不再由 `QueenEndpointSync` 报 `wrErr`，与三份文档现有的描述冲突 | 阶段 E 必须把三处寄存器表改成实际寄存器表并同步 fault 口径；验收点 2/3 |
| R-8 | poll 搬回 SCHED 后与本队列的 `POLL_EQ` 不再同流有序 | 文档写成软件义务（初始化期配置、入队前写好）；验收点 2 |
| R-9 | 循环中途 flush：已注入下游的那部分命令无法收回 | `io.idle` 纳入 `dispatchIdle` 与 `flush.io.drained`；flush 后清执行态，不残留循环命令；验收点 11 |
| R-10 | `LOOP_START` 出现在一组中间时，本模块的 `alone`/`fwdLen` 切分与另两个模块叠加，三级各自切分容易出边界错 | 沿用同一套 `firstIdx`/`pick`/`alone` 形态；随机流量 + 参考模型测试覆盖「`LOOP_START` 在组首/组中/组尾」三种位置 |
| R-11 | 软件把表项配置写在 `LOOP_START` 之后会被判为「运行期改表」 | 文档写明顺序：先表项与 `LOOP_ITER`/`LOOP_NSTEP`/`LOOP_NRAW`，再 `LOOP_START`；运行期窗口写报 code 3 |
| R-12 | 循环期间队列流整体停在本级，软件只能靠 SCHED 侧状态观测；`LOOP_ABORT` 无法收回已注入的命令 | 文档写明 abort 语义与「已注入命令不可收回」；`LOOP_STATE` 提供执行中/剩余轮数/abort 位 |
| R-13 | `0x7A` 由保留地址改为 `LOOP_STATE`，与 `QueenSchedCtrlSpec` 现有用例和 `2026-12-10` opt 文档冲突 | 阶段 D 一并修改；验收点 10 |
| R-14 | 步进项与原始槽共 52 个地址，64 地址块只剩 12 个保留偏移 | 后续扩展若超 64 地址需重新对齐块基址或改用 128 地址块；本轮不做 |

---

## 8. 文档变更记录

| 日期 | 内容 |
| :--- | :--- |
| 2026-12-11 | 建档：Q-6 循环机制独立实施计划（机制、寄存器、合法性、阶段划分、验收点、风险），§5 列出 16 项待裁定 |
| 2026-12-11 | 并入七项裁定：D-8 改远期规划（故障码从 kind=5/code 2 改为 kind=6）；插入点确认为内存取指之后；`loopParticipants` 上限 16、循环块改 `0x340..0x3BF`（64 地址）；循环寄存器可读且读等 `devPending === 0`；状态与终止走 SCHED `0x7A..0x7D`；步进改为只 QWR1 的读回累加；§5 重排为 18 项，§6 阶段增至 A–F |
| 2026-12-11 | 并入两项补充裁定：**poll 配置寄存器搬出 DSA 地址段**（SCHED `0x02..0x05`，`0x300..0x3FF` 整段留给循环控制器，循环块下移为 `0x300..0x33F`/`0x340..0x37F`、`0x380..0x3FF` 保留，`QueenEndpointSync` 删窗口分支与 `io.wrErr`）；**循环体改为寄存器表**（16 步进项 + 4 原始槽、`LOOP_NSTEP`/`LOOP_NRAW`、发射顺序 = 寄存器顺序），删除循环体缓存/`LOOP_BEGIN`/`LOOP_END`/`loopBodyMax`/设备口 mux/`devOwner` 归属 FIFO/`drained` 门控，改为向 `QueenEndpointSync.io.in` 注入合成命令 + 时间分界的响应归属；§5 重排为 20 项，§6 阶段 A 改为 poll 搬移 |

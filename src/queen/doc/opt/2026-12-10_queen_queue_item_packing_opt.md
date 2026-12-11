# Queen 指令队列内存包格式紧凑化与读侧 outstanding — 2026-12-10

## 0. 文档说明

### 0.1 来源与范围

来源：用户 2026-12-10 指令 —— 「先列清楚现在的打包格式……尽量压缩格式……pack 侧尽量打包凑满 256bits 后才写入（未用满时等待下笔命令，除非超时才写入内存，超时寄存器可配，默认 8 cycle）；读侧需要支撑 outstanding，暂定为 8，可配置」；同日两次裁定：先定「三种位宽 80/48/32」，再收缩为「**只要 80/48 两种槽宽，256 bit 内最多 5 个 48 bit 槽占 240 bit，开头 16 bit 留给包 header**；header 每槽 2 bit（bit 2k = 槽 k 是否有效、bit 2k+1 = 槽 k 类型），最多 5 槽；后一槽的取数点由前一槽推断，且前一槽必定有效」。实测前提：大部分场景只有 1～2 条 lane 有效。

第三轮裁定（2026-12-10）：① `2×QWR2 + 2×QWR1` 放不下没有问题；② `QRD` 密度下降没有问题；③ 槽内保留 2 bit `endpoint`，方便 debug；④ 包头 bits[15:10] 保留恒 0；⑤ 超时寄存器**只用一个**、8 bit 即可，两条队列共用（`0x7A` 保持保留）；⑥ 命令中含 `QCTRL RUN` 时立即封包。

范围：只覆盖 `QueenCmdQueueMem`（GEMM/DMA 两条内存队列）的**队列项编码**、**写侧打包/封口**、**读侧在途深度**，以及为支撑读侧 outstanding 必须同步改的 `QueenMemArbiter` 在途额度、`QueenConfig` 新参数、`QueenSchedCtrl` 超时寄存器。**不改**指令编码、不改 SCHED 端点通路（SCHED 不走内存队列）、不改下游三个模块的接口。

对应关系：本计划是 `2026-12-08_queen_hive_control_plane_opt.md` 中 **T-2（队列项写入内存的格式紧凑化，D-4 第二阶段）** 的具体化，并顺带把 T-5 中「顺序 outstanding」那部分落成 `queueReadOutstanding`；T-5 的**乱序预取**已于 2026-12-11 裁定不做，本计划不含乱序部分。计划批准后需回写该文档的 T-2 / D-4 / D-20 行状态（已完成）。

### 0.2 章节导航

| 章节 | 内容 |
| :--- | :--- |
| §1 | 现状：当前打包格式逐字节描述、浪费量化、改格式会碰到的硬约束 |
| §2 | 目标格式：16 bit 包头 + 80/48 两种槽宽、槽内前缀与载荷、容量算术与代价 |
| §3 | 写侧：打包累加器、凑满/超时封口、准入与容量口径、提交边界与 flush |
| §4 | 读侧：outstanding、包缓冲、槽解析与 4-lane 重打包、仲裁器在途额度 |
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

**本计划当前状态：`已实施`（阶段 A..E 全部落地；此后 Q-6 循环机制又新增 14 项用例，`*Queen*` 共 228 项）。§5 裁定项已全部关闭并按裁定实现：P-1（16 bit 包头）、P-2（接受 QRD 密度代价）、P-3（单个 8 bit 超时寄存器 `0x79`）、P-4（0 = 不等待）、P-5（`RUN` 与 `QRD` 都当拍封口）、P-6（保留 `QRD` 的 `rd`）、P-7（槽缓冲深度 8、不跨包）、P-8（读 outstanding 默认 8、上限 64）、P-9（写侧在途上限改为 config `queueWriteInflight`，默认 2）、P-10（`cmdRingDepth` 默认 32）、P-11（读在途数暴露进 `Q_OSTATE`）、P-12（保留 endpoint）、P-13（包头保留位恒 0）。实施中相对计划的三处偏离：① 阶段 D 顺带修了解码器的合法性折叠——openGroup 改为按「这批命令本身」折叠而非按本拍是否 fire，否则资源反压会让排在开组写后面的 `RUN` 被误报成空组 trap；② 读侧 AR 条件由计划的 `rdInflight < N && pktQ.io.enq.ready` 收紧为 `rdInflight + pktQ.count < N`，否则包缓冲会溢出；③ 容量必须在 admit 时就按包预约，计划原先设想在封口时 stall，实测会死锁。**

---

## 1. 现状：当前打包格式

### 1.1 队列项布局（定长 64 字节）

`QueenCmdQueueMem` 把「一个 accept 周期内属于本端点的全部 lane（最多 4 条）」打成一项，定长 64 字节（`itemBytes = 64`，[QueenCmdQueueMem.scala:19](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L19)），逐字节布局：

| 字节偏移 | 内容 | 说明 |
| :--- | :--- | :--- |
| `0..11` | lane 0：`inst[31:0]`、`rs1[31:0]`、`rs2[31:0]` | 每条命令固定 12 字节 |
| `12..23` | lane 1 | 同上 |
| `24..35` | lane 2 | 同上 |
| `36..47` | lane 3 | 同上 |
| `48..51` | valid 掩码，bit i = lane i 有效 | 高 28 位恒 0 |
| `52..63` | 保留，恒 0 | 12 字节纯填充 |

打包/解包：`packItem`（[QueenCmdQueueMem.scala:70](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L70)）/ `unpackItem`（[QueenCmdQueueMem.scala:86](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L86)）。掩码固定在偏移 48，因此 `require(lanes <= 4)`（[QueenCmdQueueMem.scala:32](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L32)）。

**关键特征：每条命令不管类型都占 12 字节。** `QRD` 也带两个 32 位操作数（恒 0）、`QWR1` 也带 `rs2`（恒 0）、`QCTRL` 的 `rs1`/`rs2` 索引也各占 5 位、opcode 7 位恒 `0x0b`、各类保留位也照存。

### 1.2 现状数据通路

写侧：`itemQ`（`Queue(ItemEntry, 3)`，[QueenCmdQueueMem.scala:132](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L132)）→ `cur*` 快照寄存器 → AW 握手后**下一拍**才发 W（WVALID 不得依赖 AWREADY）→ `wrQ`（flow `Queue(RespEntry, 2)`）配对 B 响应。在途写上限 `wrInflight = 2`。

读侧：三态机 `idle / receiving / presenting`（[QueenCmdQueueMem.scala:186](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L186)），**在途读深度 1，不预取**：`canFetch = rdState === idle && !flushing && enabled && rptr =/= cwptr`。一项 = 2 拍 R（256 位总线），拍数据存 `rdBeats`，`io.out.bits := unpackItem(rdItem)` 一次性吐 4-lane 组。

地址与对齐：`aw/ar addr = base + (idx << 6)`；基址必须 64 字节对齐（`cfgErr` 含 `io.base(5,0) =/= 0`，[QueenCmdQueueMem.scala:58](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L58)）；容量单位 = 项，`span = cap << 6`；`beats = ceil(64 / beatBytes)`，256 位总线下恒为 2。

提交边界：`isBoundary`（[QueenCmdQueueMem.scala:102](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L102)）= 项内含 `funct3 == 2`（QRD）或 `funct3 == 3 && cmd == 9`（RUN）；`cwptr` 只在**边界项**的写响应返回后推进。

准入（[QueenCmdQueueMem.scala:251](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala#L251)）：`io.in.ready := flushing || (enabled && itemQ.io.enq.ready && room)`，`io.admit` 再为「本拍入队 + 下拍入队」多留一格。

### 1.3 浪费量化

| 场景 | 有效字节 / 64 | 浪费 | 总线事务 |
| :--- | :--- | :--- | :--- |
| 4 lane 全满 | 52（4×12 + 4） | 19% | 写 2 拍 + 读 2 拍 |
| 2 lane 有效（实测常见） | 28 | 56% | 写 2 拍 + 读 2 拍 |
| 1 lane 有效（实测最常见） | 16 | **75%** | 写 2 拍 + 读 2 拍 |

1 lane 场景下，一条命令的信息量是 12～20 字节，却要消耗 64 字节写 + 64 字节读共 128 字节总线事务。**实测 1～2 lane 有效是主流，因此当前格式的密度损失主要来自「定长 64 字节 + 每条固定 12 字节」两条。**

### 1.4 改格式会碰到的硬约束

1. **下游接口是 4-lane 整包**：`QueenEndpointSync` → `QueenEndpointCtrl` → `QueenDsaAdapter` 全部消费 `Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))`。新格式必须重新组装成 4-lane 组，或改下游接口（本计划选前者，见 §4.2）。
2. **下游实际读取的 `inst` 字段**（决定哪些位不能丢）：
   - `QueenDsaAdapter`：`inst(14,12)` funct3、`inst(29,26)` cmd、`regBase = Cat(inst(11), inst(29,25))`、`inst(29,20)` regAddr（[QueenDsaAdapter.scala:85](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaAdapter.scala#L85)）。
   - `QueenEndpointCtrl`：`funct3`、`cmd`、`inst(11,7)` aux（[QueenEndpointCtrl.scala:87](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointCtrl.scala#L87)）。
   - `QueenEndpointSync`：`funct3`、`cmd`、`inst(29,20)` addr、`inst(11,7)` `io.sw.index`、`inst(25)` `io.sw.clr`、`inst(19,15) =/= 0` `io.sw.assign`、`inst(8,7)` `atomicOp`（[QueenEndpointSync.scala:96](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointSync.scala#L96)）。
   - **可丢**：opcode（7 位，恒 `0x0b`）、`rs2` 寄存器索引（5 位）、`QWR1`/`QRD`/`QCTRL` 的 `rs1` 索引（仅 `SIGNAL_TIMELINE` 需要「是否非 x0」1 位）、所有保留位。
   - **操作数槽位**：`QWR2`→`rs1`+`rs2`；`QWR1`→`rs1`；`QRD`→无；`RUN`→`rs2`；`TRACE_TAG`/`SIGNAL_*`/`WAIT_*`→`rs1`；`POLL_EQ`→`rs1`(addr)+`rs2`(expected)；`ATOMIC_RMW`→`rs1`(addr)+`rs2`(operand)；`FENCE`→无。
3. **读侧在途额度被仲裁器卡死**：`QueenMemArbiter.rOrder = Queue(UInt(2.W), 2)`、`arSpace = arGrant === MEM.U || rOrder.io.enq.ready`（[QueenMemArbiter.scala:36](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenMemArbiter.scala#L36)、[QueenMemArbiter.scala:69](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenMemArbiter.scala#L69)）——**两条队列合计最多 2 笔在途读**。要做 8 笔 outstanding 必须同步扩 `rOrder`。
4. **队列流量共用一个固定 ID** `queueAxiId = memInflightDepth + 1`，同 ID 保序，响应只能靠发出序 FIFO 路由。
5. **SCHED 端点不走内存队列**：`QueenDsaDecoder` 用单条 `schedBits` 寄存器旁路（[QueenDsaDecoder.scala:99](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala#L99)），因此 `FLUSH`（SCHED-only）永不进队列，`SIGNAL_*` 只有 GEMM/DMA 版本会进队列。

---

## 2. 目标格式：16 bit 包头 + 80 / 48 两种槽宽

### 2.1 设计目标

1. 只有两种槽宽：type1 = **80 bit**（两操作数）、type2 = **48 bit**（一操作数 / 只有 rd）。**取消 type3**，`QRD` 与 `FENCE` 归入 type2。
2. 一个包固定 **256 bit**：开头 **16 bit 包头** + **240 bit 载荷**，载荷里最多 **5 个槽**（5 × 48 = 240 恰好填满）。
3. 包头每槽 2 bit：`bit 2k` = 槽 k 是否有效、`bit 2k+1` = 槽 k 类型；槽 k 的起始位由前面各槽的类型推断（`16 + Σ_{j<k} width(type_j)`），且**前一槽必定有效**（有效位构成前缀）。
4. 只存下游真正需要的位（§1.4 第 2 条），逐类型有效位对齐用户口径 75 / 47 / 20。
5. 下游三个模块**零改动**：读侧解析后重打包成 4-lane 组再吐 `io.out`。
6. 写侧凑满 256 bit 才写内存；未满则等下一条命令，除非超时（可配，默认 8 cycle）才写。
7. 读侧支持 outstanding（默认 8，可配）。

### 2.2 包布局

```
包 bits [15:0]     包头（16 bit）
  bit 2k           槽 k 有效（k = 0..4），1 = 有命令
  bit 2k+1         槽 k 类型，0 = type2（48 bit）、1 = type1（80 bit）
  bits [15:10]     保留，恒 0
包 bits [255:16]   载荷（240 bit），槽从 bit 16 起紧密排布，不跨包
槽 k 起始位 = 16 + Σ_{j<k} (type_j ? 80 : 48)
```

**不变量（打包侧必须保证，读侧断言）**：

1. **前缀有效**：槽 k 有效 ⇒ 槽 0..k-1 全部有效。解析器遇到第一个无效槽即停。
2. **不越界**：有效槽的 `起始位 + 槽宽 ≤ 256`。解析器同时用「剩余位不足」作为第二道停止条件。

**包头带来的解析收益**：5 个槽的起始位可以由 5 个类型位**并行**算出（前缀和），不需要串行逐槽走；同时类型位与槽内 `funct3`/`cmd` 冗余（可推导），但放在包头让偏移计算脱离槽内容，时序更友好。

### 2.3 槽内布局与逐类型有效位

槽内开头是 5 bit 前缀，其后是载荷；**槽内不再需要 valid 位**（有效性在包头）：

```
bits [4:3]   endpoint   0 = GEMM、1 = DMA、3 = SCHED
bits [2:0]   funct3     0 = QWR2、1 = QWR1、2 = QRD、3 = QCTRL
bits [..]    载荷（QCTRL 的 cmd 在载荷低 4 位）
```

| 类型 | 槽宽 | 命令 | 载荷字段 | 载荷位 | 含前缀 | 余量 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| type1 | 80 | `QWR2`（funct3=0） | regBase 6 + data0 32 + data1 32 | 70 | **75** | 5 |
| type1 | 80 | `ATOMIC_RMW`（funct3=3, cmd=8） | cmd 4 + op 2 + addr 32 + operand 32 | 70 | **75** | 5 |
| type1 | 80 | `POLL_EQ`（funct3=3, cmd=6） | cmd 4 + addr 32 + expected 32 | 68 | 73 | 7 |
| type2 | 48 | `QWR1`（funct3=1） | regAddr 10 + data 32 | 42 | **47** | 1 |
| type2 | 48 | `SIGNAL_EVENT`（cmd=4） | cmd 4 + flag 1 + aux 5 + mask 32 | 42 | 47 | 1 |
| type2 | 48 | `SIGNAL_TIMELINE`（cmd=3） | cmd 4 + aux 5 + rs1IdxNonZero 1 + seq 32 | 42 | 47 | 1 |
| type2 | 48 | `WAIT_EVENT`（cmd=1） | cmd 4 + aux 5 + mask 32 | 41 | 46 | 2 |
| type2 | 48 | `WAIT_TIMELINE`（cmd=2） | cmd 4 + aux 3 + target 32 | 39 | 44 | 4 |
| type2 | 48 | `TRACE_TAG`（cmd=5） | cmd 4 + swTag 32 | 36 | 41 | 7 |
| type2 | 48 | `RUN`（cmd=9） | cmd 4 + swTag 32 | 36 | 41 | 7 |
| type2 | 48 | `QRD`（funct3=2） | regAddr 10 + rd 5 | 15 | **20** | 28 |
| type2 | 48 | `FENCE`（cmd=0） | cmd 4 | 4 | 9 | 39 |

与用户口径逐条对齐：`QWR2` = 5 + 70 = **75** ✓、`QWR1` = 5 + 42 = **47** ✓、`QRD` = 5 + 15 = **20** ✓、`POLL_EQ`/`ATOMIC_RMW` 与 `QWR2` 同为两操作数（73 / 75）✓、其余 QCTRL 与 `QWR1` 同为一操作数（41～47）✓。**valid 位移到包头后，槽内有效位与用户给的 75/47/20 完全一致，无需额外位。**

类型判定（打包侧与解析侧共用）：`funct3 == 0` 或（`funct3 == 3` 且 `cmd ∈ {6, 8}`）→ type1；其余 → type2。

解包时按前缀重建 32 位 `inst`：opcode 填 `0x0b`、保留位填 0、寄存器索引填 0（`SIGNAL_TIMELINE` 按 `rs1IdxNonZero` 填 `x1`/`x0`），操作数回填到 §1.4 第 2 条列出的槽位。**重建后的 `inst`/`rs1`/`rs2` 在「下游读取的字段」上与原值完全一致**，这是往返测试的判据。

### 2.4 容量算术（16 bit 包头 + 240 bit 载荷，最多 5 槽）

| 组合 | 载荷位 | 槽数 | 结论 |
| :--- | :--- | :--- | :--- |
| 5 × type2 | 240 | 5 | ✓ 恰好填满（用户口径「最多 5 个 48 命令」） |
| 3 × type1（3 条 `QWR2`） | 240 | 3 | ✓ 恰好填满（用户口径「最多 3 条 QW2」） |
| 1 × type1 + 3 × type2 | 224 | 4 | ✓ |
| 2 × type1 + 1 × type2 | 208 | 3 | ✓ |
| 4 × type2 | 192 | 4 | ✓ |
| 3 × type2 + 1 × type1 | 224 | 4 | ✓ |
| **2 × type1 + 2 × type2** | **256** | 4 | **✗ 超 240（见 §2.5）** |
| 1 × type1 + 4 × type2 | 272 | 5 | ✗ |
| 3 × type1 + 1 × type2 | 288 | 4 | ✗ |
| 6 × type2 | 288 | 6 | ✗ 槽数上限 5 |

**单包槽数上限 5**，因此读侧每个包最多产生 2 个 4-lane 输出拍（4 + 1）。

### 2.5 两个已确认接受的代价

1. **「2 条 `QWR2` + 2 条 `QWR1`」不再成立（已确认接受）。** 2×80 + 2×48 = 256 bit 恰好填满整个包，**任何包头都放不下**（上一轮无包头方案恰好能装）。有包头后最接近的组合是 `2×type1 + 1×type2`（208 bit）或 `1×type1 + 3×type2`（224 bit）。用户 2026-12-10 确认无需保留 2+2。
2. **`QRD` 密度下降（已确认接受）。** 取消 type3 后 `QRD`（信息 20 bit）占 48 bit 槽，浪费 28 bit，单包最多 5 条 `QRD`（上一轮 32 bit 槽可放 8 条）。`FENCE`（9 bit）同理。用户 2026-12-10 确认无需保留窄槽。

**包头 bits[15:10] 保留恒 0**（5 槽只用 10 bit，已裁定）。若将来要扩到更多槽或加包级信息，这是唯一余量。

---

## 3. 写侧：凑满 / 超时封口

### 3.1 打包通路

```
io.in（≤4 lane，本端点已筛好）
   │  逐 lane 编码成定宽槽（80 / 48）
   ▼
entQ   槽缓冲，深度 8（每条 = {slot(80 bit), isType1, boundary}）
   │  每拍取 1 条，按 fill 移位或进累加器，同时写包头对应 2 bit
   ▼
acc    256-bit 累加器（低 16 bit 为包头）+ fill（载荷已用位）+ cnt（槽数）+ boundary + idleCnt
   │  封口
   ▼
pktQ   封口包缓冲，深度 2（与在途写上限解耦）
   │
   ▼
AW/W 状态机（沿用现状：AW 握手后下一拍才发 W）
   │
   ▼
wrQ    B 响应配对 FIFO，深度 W = cfg.queueWriteInflight
```

- `entQ` 承接「accept 到入队有一拍延迟」与「一次 accept 最多 4 条」，深度 8 保证连续两拍满批也不反压 CPU，维持 D-5「收下即应答」。
- 每拍最多追加 1 条（可优化为「一拍追加所有放得下的槽」，非必需）。
- 追加操作：`acc[16+fill +: w] := slot`，包头 `acc[2*cnt] := 1`、`acc[2*cnt+1] := isType1`；`fill := fill + w`，`cnt := cnt + 1`。
- **80 / 48 都是 16 的倍数**，所以槽边界恒为 16 bit 整数倍，移位器只需 16 个位置（0/16/…/240）。
- **`pktQ` 深度固定 2，与在途写上限 W 解耦**：`pktQ` 只负责解耦打包器与 AW/W 状态机（状态机约 2 拍处理一包），在途写数量由 `wrQ` 深度 W 约束。这样调大 W 只放大 `wrQ`（每条只有槽号 + 边界标志，几位宽）与仲裁器的 `bOrder`/`awOrder`，**不需要放大 256 bit 的包缓冲**——写侧调大的代价确实远小于读侧（§5 P-9）。

### 3.2 封口条件

按优先级：

1. **放不下**：待追加槽宽 > `240 - fill`（且 `cnt > 0`）→ 先把当前累加器封口入 `pktQ`，该槽作为新累加器的第一条。
2. **凑满**：`cnt == 5`（槽数到上限），或追加后 `240 - fill < 48`（剩余放不下最短的 type2 槽）→ 立即封口。
3. **含边界槽立即封口（已裁定）**：追加的槽是 `QCTRL RUN`（`funct3 == 3 && cmd == 9`）或 `QRD`（`funct3 == 2`）→ **当拍封口，不等凑满也不等超时**。边界槽因此恒为包内最后一个槽，`cwptr` 语义与现状完全一致。`QRD` 也立即封口的理由：它同样是提交边界，且要等读侧真正执行完才经 `asyncRd` 应答，多等 `PACK_TIMEOUT` 拍会直接拉长 CPU 阻塞时间。
4. **超时**：`acc` 非空且 `idleCnt == PACK_TIMEOUT` → 封口。`idleCnt` 自**最后一条追加**起每拍 +1，追加时清零；封口后清零。

`PACK_TIMEOUT = 0` 表示不等待（槽一到就封口，等价于现状「一项一写」的最坏密度），见 §5 P-4。

### 3.3 超时寄存器

建议放在 SCHED 地址空间 `0x79`（当前为保留区，`queenISA.md` 第 2.4 节保留行 `0x79..0x3FF`）。**只用一个 8 bit 寄存器，两条队列共用**（已裁定）；`0x7A..0x7D` **自 2026-12-11 起由 Q-6 循环机制占用**（`0x7A LOOP_STATE`、`0x7B/0x7C LOOP_LEFT_*`、`0x7D LOOP_ABORT`，已实施）。

| 地址 | 名称 | 读写 | 说明 |
| :--- | :--- | :--- | :--- |
| `0x79` | `Q_PACK_TIMEOUT` | RW | 打包超时（cycle），8 bit，复位 8；0 = 不等待；GEMM/DMA 两条队列共用 |

访问方式与 `0x70..0x73` 一致：**只能由 `QWR1` 写**（`QueenSchedCtrl.qwr1` 需加 `0x79`，[QueenSchedCtrl.scala:97](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala#L97)），读通路加 `isQPackTimeout`；**不随 flush 复位**（配置类寄存器，与 `Q_BASE_*`/`Q_CAP_*` 一致）。位宽 8 bit（0..255），复位值 8。

两条队列共用一个超时值意味着不能分别调优；实测若发现两条队列的最优超时差异明显，再拆成两个寄存器——但 `0x7A..0x7D` 已被循环机制占用，只能落在 `0x7E`/`0x7F`。

### 3.4 准入与容量口径

- **容量单位由「项（64 字节）」改为「包（32 字节）」**：`Q_CAP_*` 语义变为包数；`cmdRingDepth` 默认值建议 16 → 32，使环字节容量保持 1 KB（§5 P-10）。
- **基址对齐由 64 字节放宽到 32 字节**：`cfgErr` 判据从 `io.base(5,0) =/= 0` 改为 `io.base(4,0) =/= 0`；`span = cap << 5`。
- 准入（`io.admit` / `io.in.ready`）改为两条同时成立：
  1. 槽缓冲：`entQ.count + inCnt + 1 <= entQDepth`（`inCnt` = 本批有效 lane 数）。
  2. 包容量：`awptr - rptr + ceil((fill + pendBits + inBits) / 240) <= cap`，其中 `pendBits` 为 `entQ` 内槽宽之和（累加寄存器维护），`inBits` 为本批槽宽之和（按 240 bit 载荷折算包数）。该式保证「已写入未消费 + 打包中/待写（含本批）」不越过 `cap`。
- `cap = 0` 仍为「不准入」（D-8 已回退为该语义）；配置非法仍报 kind=5/code 1（判据随对齐与单位变化）。

### 3.5 提交边界与 flush

- 边界判定不变（`QRD` 或 `RUN`），但粒度由「项」变为「包」：`cwptr` 在**含边界槽的包**的写响应返回后推进；无边界包永不取指。软件约定「每组配置写必须以 `RUN` 或 `QRD` 收尾」不变。
- flush：清 `entQ`、累加器、`pktQ`；`awptr/cwptr/rptr/reqPtr` 归零；已发 AW 或 W 的那一包必须把突发发完（现状 `partial` 规则保留）；迟到的 B/R 响应按在途计数吞掉（`deadWr` 上限 `W = cfg.queueWriteInflight`，`deadRd` 上限扩到 `queueReadOutstanding × beats`）。
- flush 期间上游仍 `ready = 1` 接受并丢弃（现状行为保留）。

---

## 4. 读侧：outstanding 与槽解析

### 4.1 在途读与包缓冲

- `QueenConfig` 新增 `queueReadOutstanding: Int = 8`（`require(>= 1 && <= 64)`，见 §5 P-8）与 `queueWriteInflight: Int = 2`（`require(>= 1 && <= 16)`，见 §5 P-9）。
- 指针分离：`reqPtr`（已发 AR 的下一个包）、`rptr`（已消费完的包）、`cwptr`（已提交）。发 AR 条件：`reqPtr =/= cwptr && rdInflight < N && pktQ.io.enq.ready && !flushing && enabled`。
- `pktQ`：`Queue(UInt(256.W), N)`。同 ID 保序，响应按请求序入队，**无需重排序**。
- 在途计数 `rdInflight`：`ar.fire` +1、`r.last` 握手 −1。

### 4.2 槽解析与 4-lane 重打包

- 解析器持有当前包 `pkt`。**起始位并行算出**：读包头 5 个类型位，做前缀和得 `off[0..4]`（`off[0] = 16`），再按 `off[k] + width ≤ 256` 与 `valid[k]` 判定槽 k 是否存在。
- 每拍解一个槽：取 `pkt >> off[k]` 的低 80 bit，按前缀的 `funct3`（QCTRL 再读载荷低 4 bit `cmd`）定类型与字段位置，解码成 `QueenDsaCommand`。
- 输出寄存器 `grp[4]`：攒满 4 条或包内槽用完即 `io.out.valid`，不足 4 条的槽位 `valid = 0`。
- **不变量 1：组不跨包。** 单包最多 5 槽 → 最多 2 个输出拍（4 + 1）。
- **不变量 2：有效 lane 为前缀。** 现状 `selectLanes` 会产生非连续有效 lane（如 `{0,2}`），`QueenEndpointCtrl` 已能处理（`firstIdx` / `base` + `room`，[QueenEndpointCtrl.scala:32](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenEndpointCtrl.scala#L32)）；重打包产生的「前缀有效」是现状合法输出的子集，**下游零改动**。
- **不变量 3：边界条目必为所在组最后一条。** 由 §3.2 封口条件 3 保证，因此 `RUN` 不会与后续条目同组，程序序与现状一致。
- **断言**：包头前缀有效（`!valid(k) || valid(k-1)`）、保留位 `pkt[15:10] == 0`、有效槽不越界。

### 4.3 仲裁器在途额度（必须同步改）

`QueenMemArbiter` 的 `rOrder` 深度 2 会把 8 笔在途读卡死（`arSpace = arGrant === MEM.U || rOrder.io.enq.ready`）。改为：

- `rOrder` 深度 = `2 * cfg.queueReadOutstanding`（两条队列各 N 笔）。
- `bOrder` 深度 = `2 * cfg.queueWriteInflight`（现状硬编码 4，即 2 队列 × 2）。
- `awOrder` 深度 = `cfg.memInflightDepth + 2 * cfg.queueWriteInflight`（现状 `memInflightDepth + 4`，`+4` 就是 2 队列 × 2）。
- 队列 ID 段仍整段交给 `QueenMemMaster` 自己路由，不受影响。

### 4.4 flush / idle / 观测

- flush：清 `pktQ`、解析器、`grp`、`reqPtr`；`deadRd` 按 `rdInflight × beats - 已收拍数` 吞掉在途 R 响应。
- `io.idle`：`count == 0 && entQ 空 && acc 空 && pktQ 空 && 无在途写 && 无在途读 && 解析器空 && deadWr == 0 && deadRd == 0`。
- **`Q_OSTATE`（`0x78`，只读）扩位暴露读在途数（已裁定）**：

  ```
  bit 0                                   empty
  bits [wW : 1]                           wrOutstanding   wW = log2Ceil(W + 1)
  bits [wW + wN : wW + 1]                 rdOutstanding   wN = log2Ceil(N + 1)
  ```

  即 `Cat(rdOutstanding, wrOutstanding, empty)`，总宽 `1 + log2Ceil(queueWriteInflight + 1) + log2Ceil(queueReadOutstanding + 1)`（默认 W=2、N=8 时为 1 + 2 + 4 = 7 bit）。`QueenConfig` 加 `def qStateWidth`，`QueenDsaDecoder.io.qState` 与 `QueenSchedCtrl.io.qState` 由 `UInt(3.W)` 改为 `UInt(cfg.qStateWidth.W)`，`qField` 仍 pad 到 32 bit。地址 bit0 选队列的规则不变（`0x78` 恒给 GEMM 队列）。

---

## 5. 裁定项（需确认后才能开工）

| 编号 | 议题 | 建议 | 影响 |
| :--- | :--- | :--- | :--- |
| P-1 | 包头 16 bit vs 0 bit 包头 + 槽内 1 bit valid | **已裁定：16 bit 包头** | 代价是 `2×QWR2 + 2×QWR1` 放不下，用户已确认接受（§2.5） |
| P-2 | 取消 type3 后 `QRD` 占 48 bit 槽、浪费 28 bit | **已裁定：接受** | 单包最多 5 条 `QRD`（原 32 bit 槽 8 条），用户已确认接受（§2.5） |
| P-3 | `PACK_TIMEOUT` 寄存器 | **已裁定：单个 `0x79 Q_PACK_TIMEOUT`，8 bit，两条队列共用**，QWR1-only，复位 8，不随 flush 复位 | `0x7A..0x7D` 已被 Q-6 循环机制占用；两条队列不能分别调超时 |
| P-4 | `PACK_TIMEOUT = 0` 的语义 | **已裁定：0 = 不等待**（立即封口） | 不加 `cfgErr` 判据 |
| P-5 | 边界槽是否立即封口 | **已裁定：`RUN` 与 `QRD` 都当拍封口** | 边界槽恒为包内最后一个槽；`QRD` 立即封口避免拉长 CPU 阻塞时间 |
| P-6 | `QRD` 槽是否省 `rd` | **已裁定：保留** | 在途表已在 accept 时存 `rdIndex`，下游不读 `rd`；省不到槽宽 |
| P-7 | 槽缓冲深度与是否允许槽跨包 | **已裁定：深度 8，不允许跨包** | 覆盖「连续两拍满批 4 条」 |
| P-8 | `queueReadOutstanding` 默认值与上限 | **已裁定：默认 8，上限放宽到 64**（`require(>= 1 && <= 64)`） | 代价是包缓冲 `N × 256 bit` 存储与 `rOrder` 深度 2N；两条队列合计 2N 笔在途读需 SoC 从口支持（见 §7 R-5 / R-10） |
| P-9 | 写侧在途上限是否可配 | **已裁定：新增 `QueenConfig.queueWriteInflight`（默认 2，`require(>= 1 && <= 16)`）**，与读侧对称 | 只需放大 `wrQ`（每位宽）与仲裁器 `bOrder`/`awOrder`；`pktQ` 深度固定 2，不随之放大（§3.1） |
| P-10 | `cmdRingDepth` 默认值 | **已裁定：32**（包），保持环 1 KB | — |
| P-11 | 读在途数是否进 `Q_OSTATE` | **已裁定：暴露**，`Q_OSTATE` 扩位为 `{rdOutstanding, wrOutstanding, empty}` | 位宽随 W / N 参数化，见 §4.4 |
| P-12 | 槽内 2 bit `endpoint` 是否省掉（队列自带端点身份，下游不读 `inst(31,30)`） | **已裁定：保留**，方便 debug | 读侧断言槽内 endpoint 与队列身份一致，可查出错端点入队的 bug |
| P-13 | 包头 bits[15:10] 用途 | **已裁定：保留恒 0** | 唯一余量，留给将来扩槽数或包级信息 |

### 5.1 P-9 / P-11 说明（均已裁定）与外部确认项

**P-9 写侧在途上限（已裁定：改为 config `queueWriteInflight`，默认 2）**：每条队列同时最多允许几笔「AW 已发出、B 响应还没回来」的写。它由 `wrQ`（B 响应配对 FIFO）深度决定——B 响应按发出序返回，`wrQ` 记每笔的槽号与边界标志，满了就不能再发 AW，否则响应回来无处配对。现状是硬编码 `wrInflight = 2`（`wrQ` 深度 2，`QueenMemArbiter.bOrder` 深度 4、`awOrder` 深度 `memInflightDepth + 4`）。调大的收益是写吞吐（不必等 B 就能发下一包），代价只落在 `wrQ`（每位只有槽号 + 边界标志）、`bOrder`/`awOrder` 深度与 flush 的 `deadWr` 计数位宽——**256 bit 的 `pktQ` 深度固定 2，不随 W 放大**（§3.1），所以写侧调大的代价远小于读侧。

**P-11 `Q_OSTATE`（已裁定：暴露读在途数）**：`0x78` 只读调试寄存器，原 3 bit = `{empty, wrOutstanding}`，地址 bit0 选队列（故 `0x78` 恒给 GEMM 队列），软件正常运行不轮询。现扩位为 `{rdOutstanding, wrOutstanding, empty}`，位宽随 W / N 参数化（§4.4）。注意 `isQOstate` 只解码 `0x78`，`0x79` 空闲，因此超时寄存器放 `0x79` 不冲突。

**外部确认项（不阻塞设计，但阻塞集成）**：两条队列合计最多 `2N` 笔在途读（N = `queueReadOutstanding`，默认 8、上限 64）+ `2W` 笔在途写（W = `queueWriteInflight`，默认 2、上限 16），远超 `QueenConfig.memInflightDepth = 8`；队列走独立 ID 段不受 `QueenMemMaster` 在途表约束，但 SoC 从口的 outstanding 能力需集成方确认（`Axi4Config` 当前未设 `readIssuingCapability` / `writeIssuingCapability`）。N / W 的实际取值应按集成方能力定，`require` 上限只是防止荒谬配置。

---

## 6. 实施计划

### 6.1 阶段划分与合入顺序

| 阶段 | 内容 | 依赖 |
| :--- | :--- | :--- |
| A | 槽编解码 + 包头 + 写侧打包/封口/超时 + 容量与对齐口径（`QueenCmdQueueMem` 写侧；读侧解析与重打包保持深度 1） | §5 全部已裁定，可开工 |
| B | 读侧 outstanding + `QueenMemArbiter.rOrder` 扩深 | A |
| C | `QueenSchedCtrl` 新增单个 `0x79 Q_PACK_TIMEOUT`（8 bit，两队列共用）+ `QueenTop`/`QueenDsaDecoder` 连线 | A |
| D | 解码器准入口径 + 测试参考模型同步 | A |
| E | 文档同步（`queenISA.md` §2.4、`queenHarewareInterface.md` 第 4/15 章、`spec.md` 版本、`2026-12-08` opt 文档 T-2/D-4/D-20 行） | A..D |

每阶段单独回归；A 与 B 可合并成一次回归但**分开提交**。

### 6.2 修改点（文件 × 改动）

| 文件 | 改动 |
| :--- | :--- |
| [QueenCmdQueueMem.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenCmdQueueMem.scala) | `itemBytes` 64 → 32；`packItem`/`unpackItem` 换成 80/48 定宽槽编解码 + 16 bit 包头（含 `inst` 重建）；新增 `entQ`（槽缓冲，深度 8）、256-bit 累加器与封口/超时逻辑、`pktQ`（深度固定 2）；`wrInflight` 硬编码 2 → `cfg.queueWriteInflight`（`wrQ` 深度、`deadWr` 与 `io.wrOutstanding` 位宽随之参数化）；容量与对齐口径（`base(4,0)`、`span = cap << 5`、包单位、载荷 240 bit 折算）；读侧 `pktQ(N)` + 包头并行偏移 + 槽解析器 + 4-lane 重打包 + `reqPtr`/`rdInflight` + 新增 `io.rdOutstanding` 输出；`deadRd` 上限扩到 `N × beats`；`io.idle` 口径；包头/越界/端点断言 |
| [QueenConfig.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenConfig.scala) | 新增 `queueReadOutstanding: Int = 8`（`require(1..64)`）、`queueWriteInflight: Int = 2`（`require(1..16)`）、`def qStateWidth`；`cmdRingDepth` 默认 32 并注明单位为包 |
| [QueenMemArbiter.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenMemArbiter.scala) | `rOrder` 深度 2 → `2 * cfg.queueReadOutstanding`；`bOrder` 深度 4 → `2 * cfg.queueWriteInflight`；`awOrder` 深度 `memInflightDepth + 4` → `memInflightDepth + 2 * cfg.queueWriteInflight`；复核 `arSpace` |
| [QueenSchedCtrl.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenSchedCtrl.scala) | `qwr1` 增加 `0x79`；新增单个 `qPackTimeoutReg`（8 bit，复位 8）+ `io.qPackTimeout` 输出 + 读通路 `isQPackTimeout`；`0x7A` 仍按保留地址处理；`io.qState` 位宽 `UInt(3.W)` → `UInt(cfg.qStateWidth.W)` |
| [QueenTop.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala) | `decoder.io.qPackTimeout := schedCtrl.io.qPackTimeout`（[QueenTop.scala:73](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenTop.scala#L73) 旁） |
| [QueenDsaDecoder.scala](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/scala/main/QueenDsaDecoder.scala) | 新增 `io.qPackTimeout` 输入（8 bit）并同时接到两条队列；`io.qState` 位宽 `UInt(3.W)` → `UInt(cfg.qStateWidth.W)`，拼接改为 `Cat(q.io.rdOutstanding, q.io.wrOutstanding, q.io.empty)`；`admit` 依赖的语义不变（仍在队列模块内） |
| 测试 | `QueenCmdQueueMemSpec`（编解码往返、包头、容量算术、凑满/超时、拆包、`RUN` 立即封口、边界提交、flush、随机流量、outstanding）、`QueenDsaDecoderSpec`（admit 与参考模型）、`QueenSchedCtrlSpec`（`0x79` 读写、QWR2 越权报 `wrErr`、`0x7A` 仍为保留地址）、`QueenTopSpec` / `QueenConfigPathSpec`（端到端与封装） |
| 文档 | `queenISA.md` §2.4（对齐 32 字节、容量单位包、`0x79 Q_PACK_TIMEOUT`、提交边界按包）、`queenHarewareInterface.md` 第 4/15 章、`spec.md` 版本与 QN-F 条目、`2026-12-08` opt 文档 T-2 / D-4 / D-20 行 |

### 6.3 验收点

1. **编解码往返**：随机命令流 pack → unpack 后，下游读取的字段（`funct3`/`cmd`/`inst(29,20)`/`inst(11)`/`inst(11,7)`/`inst(25)`/`inst(8,7)`/`inst(19,15)` 非零标志）与操作数槽位（§1.4 第 2 条）逐条一致。
2. **包头正确性**：有效位构成前缀、类型位与槽内 `funct3`/`cmd` 一致、保留位为 0、槽起始位 = `16 + Σ width`；读侧对违反前缀有效或越界的包报断言。
3. **容量算术**：§2.4 表中「✓」组合恰好装进 1 包；`5×type2`（240）与 `3×type1`（240）恰好填满不越界；「✗」组合正确拆包、顺序不变。
4. **凑满 / 超时**：未满包在 `Q_PACK_TIMEOUT` 拍后写入；期间新命令到达则不写入且不丢命令；`Q_PACK_TIMEOUT = 0` 立即写；`cnt == 5` 或剩余 < 48 bit 时不等超时；两条队列共用同一个 8 bit 超时值。
5. **边界提交**：`RUN`/`QRD` 追加后当拍封口（不等凑满/超时）；含 `RUN`/`QRD` 的包在其写响应返回后 `cwptr` 推进；无边界包不取指；包内边界之前的槽随包一起提交且顺序正确；边界槽为包内最后一个。
6. **读侧 outstanding**：连续发 N 笔 AR、响应延迟不同（仍按序返回）时按包序派发；`rptr` 与包序一致；`pktQ` 满时停发 AR；`rdInflight` 不越过 N。
7. **写侧在途上限**：W 取不同值时 `wrQ` 深度、`deadWr` 位宽与仲裁器 `bOrder`/`awOrder` 深度随之变化；在途写不超过 W；`pktQ` 深度保持 2，不随 W 放大。
8. **重打包**：5 个 type2 槽的包产生 2 个输出拍（4 + 1）；包内槽用完时不足 4 条的槽位 `valid = 0`；组不跨包。
9. **flush**：未封口的累加器与 `entQ` 丢弃；已发 AW/W 的突发发完；在途 R 响应吞掉；预取未消费的包丢弃；flush 后 `idle` 为真且 `deadWr/deadRd` 归零。
10. **容量 / 对齐**：基址 32 字节对齐检查、`cap` 越界、`cap = 0` 不准入；`admit` 在最坏批次下不越过 `cap`。
11. **寄存器**：`0x78` 读回 `{rdOutstanding, wrOutstanding, empty}`（位宽 = `cfg.qStateWidth`）；`0x79` 读回 `Q_PACK_TIMEOUT`，QWR1 可写、QWR2 写报 `wrErr`；`0x7A..0x7D` 是循环状态与终止寄存器（见 `2026-12-11_queen_loop_mechanism_opt.md` §3.8）。
12. **回归**：`*Queen*` 全量绿（当前基线 206 项）。

### 6.4 非目标

- 不改指令编码、不改 SCHED 端点通路。
- 不改下游 `QueenEndpointSync` / `QueenEndpointCtrl` / `QueenDsaAdapter` 的接口与逻辑。
- 不改 `QueenMemMaster` 的 poll/atomic 在途表与 ID 段。
- 不做 Q-6 循环机制、不做乱序预取（本次 outstanding 为固定深度、按序取已提交包）。
- `queueWriteInflight` 默认 2（可配，不随本次改动提高默认值）；不新增 `Axi4Config` 的 issuing capability 字段。
- 不重新发射 `src/queen/verilog`（另有待办，需显式指示）。

---

## 7. 风险

| 编号 | 风险 | 缓解 |
| :--- | :--- | :--- |
| R-1 | 256-bit 移位器的面积与时序 | 80/48 都是 16 的倍数，槽边界恒为 16 bit 整数倍，移位量只有 16 个取值（0/16/…/240），**不需要全粒度桶形移位器** |
| R-2 | 槽解析与重打包的顺序/边界正确性（最多 5 槽/包、2 个输出拍） | 三个不变量（§4.2）+ 包头断言；随机流量测试覆盖槽数 1..5 与「恰好填满 / 余 16 bit」两种尾部 |
| R-3 | `2×QWR2 + 2×QWR1` 因包头放不下 | **已确认接受**（2026-12-10）；退化组合见 §2.4 / §2.5 |
| R-4 | `QRD` 占 48 bit 槽、浪费 28 bit | **已确认接受**（2026-12-10）；若 QRD 密集流量成为瓶颈再评估 |
| R-5 | 读在途 `2N` 笔（N 默认 8、上限 64）超出 SoC 从口能力 | 外部确认项（§5.1 末）；`queueReadOutstanding` 可配，集成方按从口能力取值 |
| R-10 | 包缓冲 `N × 256 bit` 随 N 线性增长（N=8 → 2 Kb，N=64 → 16 Kb） | 默认 8 时代价可接受；N 取大值前需确认综合是否推断为 RAM 而非寄存器堆，并复核 `deadRd` 计数位宽。写侧 W 只放大 `wrQ`（每位宽）与 `bOrder`/`awOrder`，`pktQ` 固定 2，代价远小于读侧 |
| R-6 | 容量单位与对齐变化（项→包、64→32 字节）影响现有软件 | 文档同步为强制项；`cmdRingDepth` 默认翻倍保持环字节容量 |
| R-7 | 新增 `0x79` 占用当前保留区 | 已确认 `QueenSchedCtrl` 与 `queenISA.md` 均未使用该区；仍需确认无其他模块解码该地址 |
| R-8 | 超时等待引入额外执行延迟（未满包要等最多 `PACK_TIMEOUT` 拍） | 边界包立即封口（P-5）；`PACK_TIMEOUT` 可配且 0 = 不等待 |
| R-9 | 打包缓冲与 flush / 边界提交的交互复杂 | 沿用现状 `partial` 规则与 `deadWr/deadRd` 吞响应机制；flush 场景单独一组定向测试 |

---

## 8. 文档变更记录

| 日期 | 内容 |
| :--- | :--- |
| 2026-12-10 | 初版：现状 64 字节格式逐字节描述与浪费量化、逐类型有效位预算（QWR2 75 / QWR1 47 / QRD 20 / POLL 73 / ATOMIC 75 / 单操作数 QCTRL 41～47 / FENCE 9）、写侧凑满/超时封口与准入口径、读侧 outstanding 8 与仲裁器 `rOrder` 扩深、裁定项、阶段 A..E 与验收点、风险 |
| 2026-12-10 | 按用户裁定改为三类固定槽宽 80 / 48 / 32：6 bit 槽头（valid + endpoint + funct3）+ 载荷；`2×80+2×48` 恰好 256 bit 故不能有包头 |
| 2026-12-10 | 按用户再次裁定收缩为**两种槽宽 80 / 48 + 16 bit 包头**：取消 type3（`QRD`/`FENCE` 归入 type2）；包头每槽 2 bit（bit 2k 有效、bit 2k+1 类型），最多 5 槽，bits[15:10] 保留；槽 k 起始位由前缀类型位并行推断，前缀有效为不变量；槽内 valid 位取消，槽内有效位回到 75 / 47 / 20 整；§2.4 容量表按 240 bit 载荷重算（5×type2 = 240、3×type1 = 240 恰好）；§2.5 显式列出两个代价（`2×QWR2+2×QWR1` = 256 放不下；`QRD` 浪费 28 bit）；新增 P-12（endpoint 是否省）、P-13（包头保留位），P-1 改为包头有无二选一，P-2 改为 QRD 密度代价；验收点新增「包头正确性」；风险新增 R-3 / R-4 |
| 2026-12-10 | 第三轮裁定落地：§2.5 两项代价标记「已确认接受」（`2×QWR2+2×QWR1` 放不下、`QRD` 密度下降）；P-12 保留槽内 2 bit `endpoint`（方便 debug，读侧加端点一致性断言）；P-13 包头 bits[15:10] 保留恒 0；**§3.3 超时寄存器由两个改为单个 `0x79 Q_PACK_TIMEOUT`（8 bit，两条队列共用）**，`0x7A` 保持保留，`QueenSchedCtrl`/`QueenTop`/`QueenDsaDecoder` 改动点同步；§3.2 封口条件 3 改为「含 `QCTRL RUN` 当拍封口」（已裁定），`QRD` 是否同样立即封口留给 P-5（建议同 `RUN`）；R-3 / R-4 由风险降级为已接受代价；§0.3 状态行更新为「已裁定 P-1/P-2/P-3/P-12/P-13 + RUN 立即封口，剩余 P-4..P-11」 |
| 2026-12-10 | 第五轮裁定落地，**§5 裁定项全部关闭**：**P-9 写侧在途上限改为 config `queueWriteInflight`（默认 2，`require(1..16)`）**，与读侧对称——`wrQ` 深度、`deadWr`/`wrOutstanding` 位宽、仲裁器 `bOrder`（4 → `2W`）与 `awOrder`（`memInflightDepth + 4` → `memInflightDepth + 2W`）随之参数化，**`pktQ` 深度固定 2 不随 W 放大**（§3.1 写明写侧调大代价远小于读侧）；**P-11 `Q_OSTATE` 扩位暴露读在途数**（§4.4 给出 `{rdOutstanding, wrOutstanding, empty}` 布局，位宽 = `1 + log2Ceil(W+1) + log2Ceil(N+1)`，`QueenConfig` 加 `def qStateWidth`，`QueenDsaDecoder`/`QueenSchedCtrl` 的 `qState` 由 3 bit 改为参数化位宽）；确认 `isQOstate` 只解码 `0x78`，`0x79` 空闲故超时寄存器不冲突；§6.2 / §6.3 / §7 R-10 同步；验收点新增「写侧在途上限」与「寄存器」两条 |
| 2026-12-10 | **阶段 A..E 全部落地并转「已实施」**：A（槽编解码 + 16 bit 包头 + 写侧打包/封口/超时 + 容量与对齐口径）、B（读侧 outstanding + `QueenMemArbiter.rOrder` 扩深 + 读侧解析器 `grpBase` 前进修复）、C（`QueenSchedCtrl` `0x79` + `QueenTop`/`QueenDsaDecoder` 连线 + `qState` 位宽 + `packTimeout` 改 IO）、D（解码器准入口径 + 测试参考模型同步，含 openGroup 折叠不再依赖本拍 fire 的合法性修正）、E（`spec.md` 升 `v11.0.0`、`queenISA.md` §2.4、`queenHarewareInterface.md` 第 4/15 章、`2026-12-08` opt 的 T-2/D-4/D-7/D-20 行与修订记录）。`QueenCmdQueueMemSpec` 15 项、`QueenSchedCtrlSpec` 16 项、`QueenDsaDecoderSpec` 18 项，`*Queen*` 合计 214 项全绿。三处偏离记在 §0.3 状态行 |
| 2026-12-10 | 第四轮裁定落地：**P-5 `QRD` 也当拍封口**（§3.2 封口条件 3 改为「`RUN` 或 `QRD`」，并写明 `QRD` 的理由是它同样要等读侧执行完才经 `asyncRd` 应答）；P-4 确认 0 = 不等待；P-6 保留 `QRD` 的 `rd`；P-7 确认槽缓冲深度 8、不跨包；**P-8 上限由 16 放宽到 64**（`require(>= 1 && <= 64)`，代价是包缓冲 `N × 256 bit`，新增 R-10，R-5 改为按 `2N` 表述）；P-10 确认 `cmdRingDepth` 默认 32；新增 §5.1 解释 P-9（`wrInflight` 写侧在途上限，建议保持 2）与 P-11（`0x78 Q_OSTATE` 调试寄存器，建议不动），两者仍待确认；§0.3 状态行更新 |
| 2026-12-11 | Q-6 循环机制占用 SCHED `0x7A..0x7D`（`LOOP_STATE`/`LOOP_LEFT_GEMM`/`LOOP_LEFT_DMA`/`LOOP_ABORT`），本文件 P-3 的「`0x7A` 保持保留」与「拆成 `0x79`/`0x7A`」的备选路径相应作废 |

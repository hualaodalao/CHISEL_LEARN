# Queen 硬件规格

文档版本：`v12.0.1`

修订日期：`2026-12-11`

## 版本控制

### 文档版本规则

采用 `v主版本.次版本.修订号`：

- 主版本：外部可见规格契约发生不兼容变更。
- 次版本：新增兼容功能描述或规格章节，不改变既有契约。
- 修订号：修正文案、排版或引用，不改变功能契约。

文档版本不等于 RTL 版本、芯片型号或寄存器值。每次发布同步更新首页版本、日期和修订记录；日期使用 `YYYY-MM-DD`。影响功能契约的修改须注明相关 Feature ID；章节移动不改变 Feature ID。

### 修订记录

| 版本号 | 日期 | 修改内容 | 相关 Feature ID |
|---|---|---|---|
| v12.0.1 | 2026-12-11 | **文案纠正，不改功能契约**。§14.1 三行设备侧结论按当前 RTL 更正：`WorkerBee`/`ForagerBee` 顶层均已直接例化 `QueenDsaRegIf` + `QueenDsaCompletion`，hwSignal/traceTag/`swTag`/completion/`deviceIdle`/flush 握手齐全，`cmd.ready = Mux(hasRun, startReady, Mux(hasRd, resp.ready, true.B))` 已满足 13.6（纯写恒可收、写不占 resp）；旧 `WorkerBeeRegIf`/`FbRegIf` 的 `acceptBatch` 反压与 START 回 err 问题已消失，真正的缺口改为「`QueenTop` 未例化真实设备」。「出口读口常开」改为按内存队列口径描述（`reqPtr =/= cwptr` 且有余量就发 `AR`，不按下游需求门控）。§14.2 不支持项相应改为顶层集成；polling/atomic 物理地址空间归属按 2026-12-11 裁定改为**由 SoC 集成定义、不属于 Queen 交付范围**。顶层交付范围补上循环控制器、六类 fault | QN-F012、QN-F013、QN-F026、QN-F038 |
| v12.0.0 | 2026-12-11 | **新增循环控制器 `QueenLoopReplay`（不兼容的寄存器变更）**。每条 GEMM/DMA 队列在队列读侧与 `QueenEndpointSync` 之间新增一级循环控制器，接管本队列 `0x300+0x40q` 循环块内的 `QWR1`/`QRD`：块内访问就地生效或由 Queen 应答、不转发给设备，另一条队列的块与 `0x380..0x3FF` 保留段写报 `wrErr`（fault kind=1）、读回 `err=1`。循环块寄存器 `LOOP_ITER`(RW)/`LOOP_START`(WO)/`LOOP_NSTEP`(RW)/`LOOP_NRAW`(RW)/`LOOP_LEFT`(RO)/`LOOP_ADDR[k]`(RW,10 bit)/`LOOP_STEP[k]`(RW)/`LOOP_RAW_INST|RS1|RS2[j]`(RW)，`k < loopParticipants`、`j < 4`，**全部不随 flush 复位**。写 `LOOP_START` 且校验通过后按 `LOOP_ITER` 轮重复「读回 → 写回（设备值 + `LOOP_STEP[k]`）→ 注入 `LOOP_NRAW` 个原始槽」三相；执行态期间到达的设备读应答归循环、其余时间归指令流，`LOOP_START` 等本队列设备侧在途读清空才生效。原始槽只接受 `QCTRL`（funct3=3、cmd ∈ {0,1,2,3,4,5,6,8,9}、bit25 仅 cmd=4 可为 1、endpoint 等于本队列号），注入后走与指令流相同的后续通路：`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 由端点同步执行点消费、`RUN` 每轮下发一次。**新增 fault kind=6**（循环控制器，endpoint 恒为发起循环的队列号；code 0=`LOOP_ITER` 未配置或写 0、1=`LOOP_ADDR[k] >= 0x300`、2=保留偏移、3=`LOOP_START` 校验失败、4=原始槽指令字非法、6=设备读回 `err=1`），同拍优先级排在 wrErr 之后、内存错误之前。**poll 配置搬回 SCHED**：`POLL_INTERVAL`/`POLL_TIMEOUT` 从队列侧窗口 `0x300+0x10q` 迁到 SCHED `0x02..0x05`，`0x300..0x3FF` 整体让给循环块。**SCHED `0x7A..0x7D` 落地**：`LOOP_STATE`(RO)/`LOOP_LEFT_GEMM`(RO)/`LOOP_LEFT_DMA`(RO)/`LOOP_ABORT`(WO)。新增编译期参数 `loopParticipants`（默认 4，`require(1..16)` 且 `<= qrdDepth`）。`QueenEndpointSync` 端口随之变化：删除 `wrErr`，新增 `devPending`(输出)、`pollInterval`/`pollTimeout`(输入) | QN-F021、QN-F025、QN-F032、QN-F037、QN-F038 |
| v11.0.0 | 2026-12-10 | **内存队列的项由 64 字节定长整包改为 32 字节的打包后队列包（不兼容的内部格式变更，软件可见的基址对齐与容量单位随之改变）**。`QueenCmdQueueMem` 写侧新增 256 bit 打包累加器：命中该端点的 lane 被拆成 **80 bit（双操作数）/ 48 bit（单操作数或仅 rd）** 两种定宽槽，凑进 240 bit 载荷，一包最多 5 个槽；16 bit 包头里 bit `2k` = 槽 k 有效、bit `2k+1` = 槽 k 类型，`k = 0..4`，bit `[15:10]` 恒 0，有效位必须构成前缀。**封口条件**：凑满、下一槽放不下、`cnt == 5`、剩余不足 48 bit、槽是 `RUN` 或 `QRD`（当拍立即封口），或等满新增 SCHED 寄存器 **`0x79 Q_PACK_TIMEOUT`**（RW，8 bit，**两条队列共用**，复位 8，**0 = 不等待**；配置类寄存器，不随 flush 复位）。`2×type1 + 2×type2`（256 bit）放不下必须拆包，属已接受的密度损失。**容量单位由「项」改为「包」**：`cmdRingDepth` 默认 16 → **32**（保持 1 KB），基址对齐由 64 字节放宽到 **32 字节**（`cfgErr` 判据 `base(4,0)`、`span = cap << 5`），最坏批次下 `Q_CAP_*` 至少要 `instructionLanes + 2`。**读侧新增 outstanding**：新增 `QueenConfig.queueReadOutstanding`（默认 8，`require(1..64)`）与 `queueWriteInflight`（默认 2，`require(1..16)`）；指针分离为 `reqPtr`/`rptr`/`cwptr`，读包缓冲深度 = `queueReadOutstanding`；解析器把槽按序重组成**前缀有效的 4-lane 组**，组不跨包，**下游看到的 lane 位置不再等于 CPU 发出时的 lane 编号**（只保证组内与组间的相对顺序）。`QueenMemArbiter` 的 `rOrder` 深度 2 → `2 × queueReadOutstanding`、`bOrder` 4 → `2 × queueWriteInflight`、`awOrder` → `memInflightDepth + 2 × queueWriteInflight`。`0x78 Q_OSTATE` 由 `{empty, wrOutstanding}`（3 bit）改为 `{rdOutstanding, wrOutstanding, empty}`（位宽 `cfg.qStateWidth`，默认 7）；`0x79` 被 `Q_PACK_TIMEOUT` 占用后 DMA 队列的状态读不到了（`0x78` 恒给 GEMM）。**前端合法性改为只取决于这批命令本身**：openGroup 的折叠不再依赖本拍是否 fire，资源反压整批延后时排在开组写后面的 `RUN` 不会再被误报成空组 trap | QN-F002、QN-F003、QN-F004、QN-F006、QN-F032、QN-P001、QN-P002 |
| v10.0.0 | 2026-12-09 | **`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 的执行点从 SCHED 搬到各端点队列（不兼容的 ISA 与寄存器变更）**。新增 `QueenEndpointSync`（GEMM/DMA 各一个，接在队列读侧与 `QueenEndpointCtrl` **之间**）：每端点一套 poll 状态机与超时中止、`ATOMIC_RMW` 发出即放行、`SIGNAL_EVENT`/`SIGNAL_TIMELINE` 按本队列程序序执行。**endpoint 合法性放开**：`POLL_EQ`(cmd 6)/`ATOMIC_RMW`(cmd 8) 只允许 GEMM/DMA，`SIGNAL_TIMELINE`(3)/`SIGNAL_EVENT`(4) 允许 GEMM/DMA/SCHED（原来这四条都必须是 SCHED）；`RUN`/`FENCE` 仍 GEMM/DMA 专属，`WAIT_*` 仍不可发 SCHED。**`POLL_EQ` 只阻塞本队列队头**，另一条队列照常执行；SCHED 通路的 fault 清除写不再被任何队列里未完成的 `POLL_EQ` 挡住。**删除 SCHED `0x02 POLL_INTERVAL` / `0x03 POLL_TIMEOUT`**（读回 `err=1/data=0`，写报 `wrErr`），改为每条队列自己的 Queen 内部窗口 **`0x300..0x3FF`**：`0x300+0x10q` = `POLL_INTERVAL`（RW，复位 8，写 0 非法）、`0x301+0x10q` = `POLL_TIMEOUT`（RW，复位 0=禁用），q=0 GEMM / 1 DMA；`0x320..0x36F` 预留给循环参数、`0x370..0x3FF` 保留。窗口地址的 `QWR1`/`QRD` 在队列读侧被 Queen 拦截，**不转发给设备**：`QWR1` 只接受本队列的窗口地址，`QRD` 由 Queen 直接应答，且必须等该端点已转发给设备的 QRD 全部应答后才应答（保序）。两条队列的 poll/atomic 经 `RRArbiter` 共用**一个** `QueenMemMaster`，用 `pollOwner` 在途 FIFO 把 `rdData`/`err` 路由回发起端点。`QueenSyncState.io.sw` 由 1 路改为 3 路（GEMM/DMA/SCHED），同拍多路显式赋值同一条 timeline 时抑制该次赋值并报 kind=2。**kind=3 fault 的 endpoint 由固定 3 改为实际端点**（0=GEMM、1=DMA），kind=2 仍属 SCHED | QN-F006、QN-F018、QN-F019、QN-F021、QN-F022、QN-F023、QN-F025、QN-F026、QN-F032、QN-F037 |
| v9.0.0 | 2026-12-09 | **新增顶层 APB4 从口 `eventApb`（不兼容的顶层端口变更）**：事件区开放总线侧「写 1 置位」，供 SoC 内其它主机发布事件。新增 `QueenEventSlave`（复用 `src/utils/bus/amba4/apb` 的 `Apb4`/`Apb4Config`，`useSlaveError = true`，地址宽 32、数据宽 32）：只解码 `0x40..0x5F`（事件组 0..31），`PWDATA` 按位作为置位掩码、`PSTRB` 未覆盖的字节按 0 处理，`PREADY` 恒 1，访问在 access 相位当拍生效；读访问与事件区以外的写访问不产生任何副作用并回 `PSLVERR`。`QueenSyncState` 新增第三个置位源 `remote`（`Valid{group, mask}`），并入同一表达式 `events(g) := (events(g) & ~swClr) | hwSet | swSet | remoteSet`——远端源**只能置位**，与本地清零同拍逐位置位优先，与硬件/软件置位同拍按位或；flush 仍清零。本地读通路（`QRD endpoint=SCHED` 读 `0x40..0x5F`）与 `io.events` 输出不变。SoC 侧地址译码与互联接入由集成方完成 | QN-F023、QN-F036 |
| v8.0.0 | 2026-12-09 | **GEMM/DMA 指令队列由片上 SRAM FIFO 改为内存队列（不兼容的内部结构变更，顶层端口仍是一个 `memAxi`）**。新增 `QueenCmdQueueMem`（GEMM/DMA 各例化一个）：队列项定长 **64 字节**（lane i 占 12 字节 `inst`/`rs1`/`rs2`，偏移 48 处 4 字节 valid 掩码，其余保留），经 AXI4 写进系统内存；写侧 `in.fire` 即应答（`inst.fire` 语义不变），**已提交写指针只在 `RUN`/`QRD` 边界项的 B 响应返回后推进**，读侧只取已提交段、在途读深度 1（不预取）。`cmdRingDepth`（默认 16）改为**每端点内存队列条目数上限**，软件配的 `Q_CAP_*` 不得超过它；队列复位后**关闭**（`Q_CAP_* = 0`），软件必须先经 SCHED 写好 `Q_BASE_*`/`Q_CAP_*` 才能发第一条该端点指令。新增 `QueenMemArbiter` 做两级仲裁：poll/atomic（`QueenMemMaster`）严格优先，两条队列之间轮询；队列写与取指共用固定 ID `queueAxiId = memInflightDepth + 1`，与原子 ID 段（`1..memInflightDepth`）和读/内部读-改-写的 ID 0 都不重叠，响应靠发出序 FIFO 路由回原主口。新增 SCHED 寄存器区 **`0x70..0x78`**（`Q_BASE_GEMM/DMA`、`Q_CAP_GEMM/DMA`、`Q_WPTR_GEMM/DMA`、`Q_RPTR_GEMM/DMA`、`Q_OSTATE`），**只能由 `QWR1` 访问**（`QWR2` 的 `regBase` 只有 6 位，够不到 `0x70` 以上）。新增 **fault kind=5「指令队列」**（code 0=队列访存总线错误、1=基址/容量配置非法；endpoint 0=GEMM 队列、1=DMA 队列、3=SCHED 配置）。`qrdDepth` 定为**系统内 QRD 总数上限**（已 accept 未执行 + 执行中 + 已应答未退休），仍按 accept 分配。flush 清队列指针、未发出的项丢弃、在途响应按计数吞掉；已开头的 AW/W 突发必须发完。**D-8 越权（`SRC_ALLOW`）暂缓**：`QueenConfig` 无 `numSources`、`QueenIssue` 无 `source` 字段，故只落地「`Q_CAP_* = 0` 时该队列不准入」 | QN-F002、QN-F003、QN-F004、QN-F008、QN-F026、QN-F032 |
| v7.0.0 | 2026-12-09 | **polling/atomic 访存口由 `memReq/memResp` 换成 AXI4 主口 `memAxi`（不兼容的顶层端口变更）**。`QueenConfig.memDepth` 更名为 **`memInflightDepth`**，把含义写死为「`QueenMemMaster` 在途表槽数 = 同时可接受的 `POLL_EQ`/`ATOMIC_RMW` 请求数上限」，避免与队列深度、总线 outstanding 混淆。`QueenMemMaster` 改为 AXI4 主口前端：`memDataBits` 默认 256（可选 32/64/128/256/512/1024）、全部单拍 32 位窄访问（`len=0`/`size=2`、`strb` 只置位目标 lane）；读与内部读-改-写固定 ID 0，`extAtomic=true` 时原子事务用唯一 ID=在途槽号+1，响应按 ID 归槽后**按请求序退休**——不再要求总线整体按请求序返回，只需满足 AXI「同 ID 按序、异 ID 可乱序」；同地址后发者等前笔完成；一笔写只要 AW/W 有一通道已握手就先补完另一通道。`ATOMIC_RMW` 新增 `SWAP`（`aux=2'b11`，无条件覆盖）；`extAtomic=true` 走 AXI5 ATOP（`ADD=0x10`/`CLR=0x11`/`SET=0x13` AtomicStore、`SWAP=0x30` AtomicSwap），`false` 走 Queen 内部先读后写（非原子，软件须保证目标地址期间不被并发写）。flush 期间停发命令、未发出的条目直接退休并抑制 `rdData`/`err`。**QRD 读错误改为照常写回**：出错读不再静默出队，以 `asyncRd` 回 `data=0xdeadbeef` 并同时记 fault kind=4，避免 CPU 侧等不到写回而挂死或重复完成 | QN-F008、QN-F009、QN-F021、QN-F022、QN-F026 |
| v6.6.0 | 2026-11-27 | **GEMM/DMA 由共享命令 ring 改回各自私有 FIFO，存储从寄存器阵列改为可推断 SRAM**。原共享 ring 用 `Mem`（组合读）+ 两个读口，发射为 64×388 触发器阵列；现每端点一条 `chisel3.util.Queue(..., useSyncReadMem = true, hasFlush = true)`，即 1 写口 + 1 同步读口。库实现靠**前瞻读地址**（本拍若出队就提前读下一槽）让 SRAM 自身的输出寄存直接充当出口，故不需要额外出口寄存即维持每拍一条，出口延迟与原组合读版本相同（N+2）。`cmdRingDepth` 语义改为**每端点**槽数，默认 64→16；`inst.ready` 的 GEMM/DMA 准入由共用一条 `ringReady` 改为各看自己的余量，容量池化取消。删除 `writePtr`/双游标/`min(游标)` 回收记账。SCHED 1 级暂存、端点控制器、adapter、RegIf 全部零改动——它们只按 lane 序走数组，不依赖包边界。共享 ring 的原始理由（CPU 侧一条空槽判断，见 `DEEP_RESEARCH_hw_scheduler.md` 4.2）由本次反转取代，该文档作为历史评审记录保留不改。**顺带删除 `QueenDsaCommand.pc`**：该字段自 v6.4.0 起已无消费者，此前靠 firtool 死字段消除才不占位；换成 `SyncReadMem` 后写口驱动整个 bundle，firtool 不再消除它，发射宽度回升到 516 bit。现从 bundle 与前端 `pendingPc` 一并删除，每包存储宽度真实回到 388 bit（−24.8%），`pcWidth` 仍服务 `QueenIssue`/`QueenTrap`/`QueenQrdEntry` | QN-F003、QN-P002、QN-P003 |
| v6.5.1 | 2026-11-25 | **契约纠正：flush 不复位寄存器**。原 13.2/13.8/13.10.5 要求「flush 后公共契约区寄存器取复位值」，与 RTL 实际行为不符且无必要——flush 要清的是在途工作与已采样未应用的上下文，不是软件写入的配置。现明确：**只有 reset 复位寄存器，flush 一律不复位**（公共区与私有区都不复位）；credit 仍须与 Queen 重新对齐。因此 `QueenDsaRegIf` **不需要 flush 端口**，设备也不必给它包复位门控，13.10.5 里那条「要设备自己加」的说明作废。**参数化与清理**：新增 `faultKindWidth`（默认 3，`require >= 3` 以容纳 kind 0..4），`faultKind` 端口/寄存器/读回不再硬编码 3 bit；`xlen` 补 `require(== 32)`（数据通路固定 32 位），`QueenDsaRegIfConfig` 里重复的 xlen 检查删除；删除零消费者的死参数 `slotDepth`/`instWidth` 及 14.1 对应的「未使用的参数」行。顺带修 12 处陈旧实现状态描述（QN-F020 仍写「当前不产生记录」、VPU 旁带仍写「错误上报 TBD」、fault 表仍写「VPU fault 目标契约 + 冻结队列」、同步源仍写「双端点」、debug 段仍写 TRACE_TAG 未实现等） | QN-F020、QN-F023、QN-F025、QN-F029、QN-F031、QN-F034 |
| v6.5.0 | 2026-11-24 | **CPU 侧接口对齐 `RvvCore`（接入同一 Scalar Core 的 VPU 参考实现）**。**删除 `qrdRetire` 端口与 `QueenRetire` bundle**：`QWR/QCTRL` 在 `inst.fire` 即退休，`QRD` 的结果已由 `asyncRd` 完整表达（`addr`=rd 索引、`data`=读值），退休端口只是同一事件的第二个握手且字段重复；`rd=x0` 与读错误改为 Queen 内部出队、不通知 CPU。RvvCore 标量侧同样只有 `async_rd_*`、无退休通告（其 `rd_rob2rt_o` 是向量 ROB 写回，不是标量退休）。**读错误从同步 trap 改为异步 fault**：新增 **kind=4**（endpoint=读来源、code 恒 0，设备只回一个 err 位），`faultKind` 因此由 2 bit 扩为 **3 bit**，fault 源由八个增为九个（优先级插在内存错误之后、timeline 回退之前）；**trap cause 9（`rdError`）废止**，`trap` 只由前端驱动、cause 收为 1..8——与 RvvCore 的 `trap_valid_o` 只接 frontend 同构。理由：读错误是指令早已退休后的异步错误，带旧 pc 的同步 trap 无法精确恢复。**源操作数改为交织单向量** `regRead = Vec(2L, Flipped(Valid(xlen)))`，`[2i]`=rs1、`[2i+1]`=rs2，与 RvvCore 的 `reg_read_valid/data[2N]` 逐位对齐（接口文档 3.4 早已如此规定，此前 RTL 是两个独立向量）。保留 `trap.cause` 字段（RvvCore 无 cause，Queen 是超集，Scalar Core 可忽略）。软件代价：失去「哪条读错了」的同步异常，须读 SCHED `FAULT_*`；`rd=x0` 纯副作用读完成后无通告，靠 `IDLE` | QN-F007、QN-F008、QN-F009、QN-F025、QN-F028 |
| v6.4.0 | 2026-11-24 | **端点协议统一 + trace 字段收敛**。接口文档 6/7/8 合成一章「DSA 端点接口」：不再按 WorkerBee/ForagerBee 原生接口写「adapter 建议行为」，改为一套 GEMM/DMA/VPU 共同遵守的 Queen 协议 + 端点适用性表；删除已不存在的「完成通知」章与 VPU 错误旁带节，其后章号整体前移（原 16→13、17→14、18→15），跨文档交叉引用同步修。**不兼容的 completion 变更**：`QueenDsaCompletion` 删 `pc` 与 8-bit `cmdTag`，改为 `{swTag, hwTag, error, code, hwSignal}`；`QueenNativeCmd` 同步删 `pc/cmdTag`，`RUN` 的 `rs1` 改为忽略、`rs2` 仍为 `swTag`；设备公共区 `0x0A0` 由 `TRACE_CTRL` 改作 **`TRACE_TAG`**（RW，复位 0，持久副本），`RUN` 的 rs2 非 0 覆盖它、为 0 沿用寄存器值，`QueenDsaRegIf` 删 `startPc/startTag`、只留 `startSwTag`。**`TRACE_TAG` 指令在派发口消费即吐记录**：新增 `gemmTrace/dmaTrace/schedTrace` 三个独立 `Valid(QueenTraceRecord{swTag,hwTag})` 输出，`swTag` 取指令 rs1、`hwTag` 恒 0，三端点可同拍各一条；指令永不下发设备（路由本已如此，此前只是静默吞掉）。**VPU 接入 completion**：新增 `vpuCompletion` 输入，`QueenSyncState.completion` 由 Vec(2) 扩为 Vec(3)，VPU 的 `error/code` 与 GEMM/DMA 同权进 fault（endpoint=2，优先级在 completion(DMA) 之后），flush 期间丢弃并计入静默窗扰动；**不加** VPU 命令口/`deviceIdle`/flush 握手，VPU 排空是设备侧义务而非硬件保证。顺带修同族陈旧项：fault kind=3 码表补 `2=POLL_EQ 超时`、优先级链补内存错误与 VPU、接口文档验证清单重号（30–33 出现两次）重排。**副产面积收益**：删掉 adapter 的 `pc` 透传后，ring/adapter 整包里的 `pc` 再无消费者，firtool 将其消除，每包存储宽度由实际 516 bit 降为 388 bit（−24.8%），与 12.1 早已声明的 388 对齐 | QN-F012、QN-F013、QN-F025、QN-F030、QN-F031、QN-F034、QN-F035 |
| v6.3.1 | 2026-11-24 | **QN-F007 重新定性为已实现**：契约收为「只有 QRD 是异步返回」——`QWR1/QWR2/QCTRL` 的退休点就是 `inst.fire`，Queen 侧不为它们设 entry 或退休端口（补硬件不产生任何可观测差异，唯一能挂的 trace 归因已裁定 TBD）；fire 时的容量预留早已实现。5.3 去掉「目标契约」标题。修正与 RTL 不一致的陈旧描述：trap cause 3 的保留 cmd 范围改为 7 或 11..15（10 是合法 `FLUSH`）、cause 4 补 `endpoint=2'b10` 与 `FLUSH`；2.1 第 3 条不再是「全部尚未实现」；删除 VPU 边界里残留的 `vpuNotifyPulse`（v6.0.0 已删 notify）；QRD entry 字段补 `dummy`；10.1 小结不再把 polling 超时列为未定义；删除 10.1 里把 timeline 回退写成「同步错误/随 CPU trap 处理」的陈旧重复行（正确行是异步 fault kind=2）；明确 fault **不自动冻结队列**、是否 flush 由软件决定；5.5 去掉「目标契约」标题；术语表 entry 改为只属 QRD | QN-F006、QN-F007、QN-F030 |
| v6.3.0 | 2026-11-24 | `endpoint=2'b10`（VPU）误路由从「指令永久滞留、只能 reset」改为**前端报 trap cause 4**；新增 SCHED `0x03 POLL_TIMEOUT`（RW，复位 **0=禁用**）：一条 `POLL_EQ` 的最大 cycle 数，到期报 **kind=3/code=2** 并**中止该命令、放行派发点**（否则软件连清 fault 的写都发不进去），在途 READ 未回时须等它回来才放行（无 transaction ID，防陈旧响应配错比较器），超时后不再发 READ，**是否 flush 由软件决定**；`POLL_INTERVAL`/`POLL_TIMEOUT` 均不随 flush 复位，`0x02/0x03` 相邻可由一条 `QWR2` 同拍写。trace 记录流与 VPU 同步旁带裁定为 **TBD：只保留契约与接口位置，不实现**；设备侧（WorkerBee/ForagerBee）按本规格自行对齐，不属 Queen 交付范围 | QN-F006、QN-F021、QN-F025 |
| v6.2.0 | 2026-11-24 | polling/atomic 与 flush 落地：新增 `QueenMemMaster`（`memDepth` 默认 **8** 笔在途、无 transaction ID、**响应按请求序返回是总线硬义务**、`memResp.ready` 恒 1）与顶层 `memReq/memResp`；`POLL_EQ` 阻塞 SCHED 派发点直到读值相等、`ATOMIC_RMW` 发出即放行，两者**均无 CPU 可见完成通知**（推翻 v6.0.0 的「通路待定」）；SCHED 新增 `0x01 RECOVER`(WO)、`0x02 POLL_INTERVAL`(RW，复位 8，写 0 非法)。新增 `QueenFlushCtrl`：三触发源（`RECOVER` 写 / `QCTRL FLUSH` cmd=10 / CPU `flushReq` 端口）、两侧**四相 req/ack**、前端接受并丢弃、在途 QRD 回 `rdValid=1/data=0xdeadbeef/trap=0`、DSA 队列全丢、迟到 completion 丢弃、event/timeline/fault/openGroup 清零（`POLL_INTERVAL` 保持）；顶层新增 `flushReq/flushAck` 与两路 `gemmFlushReq/ACK`、`dmaFlushReq/ACK`，**`flushReq` 按 sys 级广播语义实现：整个 req 有效期间 Queen 停在 flush 态，排空后还要静默 `flushQuietCycles`（默认 8）拍无扰动才拉 ack，任何新指令 fire/迟到 completion/总线响应都重新计数**；fault 新增 **kind=3**（code 0=总线错误、1=地址未对齐）成为第七个源；`idle` 纳入内存主接口与 flush 控制器；`QueenQrdEntry` 加 `dummy` 位；`QueenConfig` 加 `memDepth`/`flushQuietCycles` | QN-F021、QN-F022、QN-F025..QN-F028、QN-F032、QN-F033 |
| v6.1.0 | 2026-11-19 | QRD 读通路落地：新增 `QueenQrdTracker`（前端 accept 时按 lane 序多推入口、`qrdDepth` 默认 16 可配、三来源响应 FIFO、按程序序退休），顶层新增 `asyncRd`/`qrdRetire`/`gemmResp`/`dmaResp`，读错误走 `qrdRetire.trap` + cause 9（`rdError`）；`QueenSchedCtrl` 折入 Scheduler 寄存器前端（`0x00 FAULT_CLEAR` WO、`0x40..0x5F EVENT`、`0x60..0x67 TIMELINE`、`0x68..0x6B FAULT_*`、`0x6C IDLE`，连续 QWR 切片一拍并行执行、QRD/SIGNAL/TRACE 独占一拍）；**删除顶层 `faultClear` 端口**，清除只能由软件写 SCHED `0x00` 触发；SCHED `wrErr` 成为第六个 fault 源；`idle` 纳入在途读表；新增设备硬义务「同端点读响应必须按请求序返回」 | QN-F008、QN-F009、QN-F023、QN-F025、QN-F028、QN-F032 |
| v6.0.0 | 2026-11-18 | 不兼容的 ISA 变更：**删除 Queen 侧完成通知机制**（notify 位、notifyPulse、四来源 COUNT/ACK/PENDING/ENABLE 全部移除），`inst[25]` 除 `SIGNAL_EVENT` 的 set/clr 外收为保留位（trap cause 7 更名为 `bit25`）；CPU 感知完成改走设备自己的中断 + 同步状态读。新增 `QueenEndpointCtrl`（GEMM/DMA 队头消费 FENCE/WAIT_EVENT/WAIT_TIMELINE/TRACE_TAG）与 `QueenSchedCtrl`（每拍一条 SIGNAL_EVENT/SIGNAL_TIMELINE）；`QueenSyncState` 加软件写口（逐位置位优先、软件与硬件自增累加、显式回退抑制并报 fault）；fault 加 2-bit `kind` 并接入 `wrErr`；顶层删除 `scheduler` 外露端口、新增 `wrErr` 输入与 `irq` | QN-F011、QN-F015..QN-F020、QN-F023..QN-F025、QN-F028、QN-F029 |
| v5.0.0 | 2026-11-18 | 不兼容的完成接口变更：`QueenDsaCompletion` 由 `Decoupled{sequence,error,code,hwSignal}` 改为 `Valid{pc,cmdTag,swTag,error,code,hwSignal}`，Queen 无条件接收、每端点每拍至多一条、两端点同拍必须全吸收；取消 sequence/tag 归档与乱序重排，`pc/cmdTag/swTag/hwSignal` 改由**设备**在 `start` 当拍采样并回传（`QueenDsaRegIf` 删 hwLatch、改组合输出）；completion 绕过 adapter 直入 `QueenTop`；新增 `QueenSyncState`（32 event 组 + 8 timeline，硬件源同拍按位或/计数相加）、最新一条 fault + level `faultIrq` + `faultClear`、三层强 idle（decoder/adapter/`deviceIdle`）；`QueenConfig` 新增 `faultCodeWidth/eventGroupCount/timelineCount` | QN-F012、QN-F013、QN-F014、QN-F023、QN-F025、QN-F028、QN-F029、QN-F031 |
| v4.2.0 | 2026-11-18 | 新增顶层 `QueenTop`（decoder + 两个 adapter）并把 `QueenElaborate` 发射目标换成它；配置通路首次整条打通并用 `QueenDsaRegIf` 端到端验证到 `start` pulse；删除遗留 V1 簇（`Queen`/`QueenInterface`/`QueenISAEnum`/`WorkerBeeQueenAdapter`）与未接入的 `QueenCpuMultiLaneInterface` | QN-F001..QN-F006、QN-F030、QN-F031 |
| v4.1.0 | 2026-10-30 | 通用寄存器接口类名统一加 `Queen` 前缀（`QueenDsaRegIf/QueenDsaRegIfConfig/QueenDsaRegIfAddr/QueenDsaRegResp`）；删除 `ERR_STATUS/ERR_CODE/ERR_CLEAR` 与 `localErr` 端口，公共区块 3 整块保留——无命令归属的本地错误改由设备中断 `INT_RAW` + 私有 `statusRegs` 承载，与既有 completion/wrErr 三条通路不再重复 | QN-F031、QN-F029 |
| v4.0.0 | 2026-10-30 | beat 切分改为「只有 QWR 可合并、QCTRL/QRD 独占」，流控收为设备单一 `cmd.ready` 并删除 Queen 侧 `readyStart` 端口；写不占 resp 通道、改写 per-lane `wrErr` pulse；因 RUN 独占 beat 而撤销设备侧「同 beat 写进快照」义务；新增 QN-F031 通用 DSA 寄存器接口 `QueenDsaRegIf`（`queen/scala/common`，中断按 IntrRFMS4 语义、0x60 对齐，配置/状态数量可配） | QN-F030、QN-F031、QN-F029 |
| v3.0.0 | 2026-10-30 | 不兼容的 DSA 配置接口变更：`QueenNativeCmd` 由 `{isStart,regAddr,data}` 改为 `{op,reg0Addr,reg1Addr,data0,data1}`，`QWR2` 原生透传为一条双地址写；出口由单条串行改为 `Decoupled(Vec(nativeWidth, Valid(...)))` 并行 beat，新增 `nativeLanes` 参数（0=对齐 instructionLanes）；确立 beat 切分规则（遇首条 RUN 截断且以它收尾、全无效切片跳过、只有含 RUN 的 beat 被 ready_start 门控）与设备侧同拍写进 RUN 快照义务 | QN-F030、QN-F012、QN-F013 |
| v2.4.0 | 2026-10-30 | 细化 `HW_SIGNAL_TARGET/MASK` 位排布、编码示例与锁存/读回时序，明确公共契约区寄存器不参与设备双 bank 切换、一条 RUN 只指向一个 group/timeline；确立“Queen 要的状态一律走握手端口”原则，删除设备侧 `CFG_CREDIT/DEV_STATUS/DONE_*/ERR_PC/ERR_TAG` 与 trace/signal 的 last-value 观测寄存器，块 2 整块保留、块 3 收窄为无命令归属的本地错误 | QN-F029、QN-F020、QN-F030 |
| v2.3.0 | 2026-10-30 | 设备流控改为两个独立 ready：`ready_start`（设备产生，只门控 RUN）与 `ready_rd`（即 resp.ready，来自 Queen QRD 响应通路），WRITE 无 ready 门控；adapter 端口由 credit 计数改为 `readyStart: Bool`，删除 `cfgCreditWidth`；新增接口文档第 16 章规定 DSA 设备寄存器分区（公共区 0x080..0x0FF 按 32 槽分 4 块）、signal/trace/状态/错误寄存器用法与软件流程 | QN-F030、QN-F020、QN-F029 |
| v2.2.0 | 2026-10-30 | 派发级 adapter 落地：`QueenDsaAdapter` 把整包串行化为设备寄存器写与启动命令，credit 只门控 `RUN`；`QueenDsaCommand` 增加 `pc`；新增 `cfgCreditWidth` 参数 | QN-F030、QN-F012、QN-F013 |
| v2.1.0 | 2026-10-30 | 前端合法性检查与同步 trap 落地：`inst` 改为 `QueenIssue{pc,inst}`，新增 `trap{pc,inst,cause}` 与 cause 编码表，每端点 openGroup 位与空组 `RUN` 检查已实现；`RUN.rs1` 高 24 位改为忽略（操作数次拍才返回，不能作前端非法条件） | QN-F006、QN-F030 |
| v2.0.0 | 2026-10-30 | 不兼容编码变更：弃用 `macroEop`，`QWR2.regBase` 借 `inst[11]` 扩为 6 bit（0..62，63 非法），新增 `QCTRL RUN`（cmd=9）作为唯一 DSA 启动命令；配置寄存器归 DSA 所有，Queen 不再保存影子与快照，改为按序转发配置写并按设备 credit 准入 | QN-F006、QN-F010（已移除）、QN-F012、QN-F013、QN-F029、QN-F030 |
| v1.2.0 | 2026-10-30 | GEMM/DMA 由各自 FIFO 改为共享命令 ring（各持游标，槽在两侧游标都越过后回收），SCHED 改为 1 级暂存；`inst.ready` 按端点资源预约；`FENCE`/`WAIT_EVENT`/`WAIT_TIMELINE` 的 `endpoint=SCHED` 定为非法编码 | QN-F001、QN-F002、QN-F003、QN-F004、QN-F005、QN-F015、QN-F016、QN-F017 |
| v1.1.0 | 2026-10-30 | 增加 GEMM/DMA 硬件完成信号源，event/timeline 改为软件 signal 与硬件完成双更新源；软件 signal 保持不变 | QN-F023、QN-F029 |
| v1.0.0 | 2026-10-30 | 首次发布。依据 `queenISA.md` 与 `queenHarewareInterface.md` 建立 Queen V2 目标契约，并按当前 RTL 标注实现状态 | 全部 |

## 1. 文档说明

### 1.1 目的

本文定义 Queen 的外部可见行为、设计边界和交付配置。Queen 目前已落地命令派发数据通路、GEMM/DMA 内存指令队列与两级访存仲裁、端点控制器（FENCE/WAIT/TRACE 消费）、SCHED 同步指令执行与寄存器前端、event/timeline 双更新源、最新一条 fault、多层强 idle、QRD 在途表/顺序写回、polling/atomic 内存主接口与 flush 恢复；trace 记录流的下游归档与真实设备侧命令映射仍属于目标契约，尚未实现。本文把这两部分分开陈述：已实现部分按当前 RTL 的实际行为写，目标部分按 `queenISA.md` 与 `queenHarewareInterface.md` 的契约写，并在每项功能上标注实现状态。路线图、性能优化计划和未定事项不作为当前能力。

### 1.2 范围

本文包含：

- Scalar Core 与 Queen 之间的指令、源操作数、异步写回、trap 和中断接口（无退休通告端口）。
- Queen 内部按 endpoint 组织的命令队列（GEMM/DMA 为系统内存队列，SCHED 为片上单级暂存），以及 GEMM/DMA adapter 到原生 DSA 接口的转换职责。
- `QCTRL` 八条有效命令（FENCE、WAIT_EVENT、WAIT_TIMELINE、SIGNAL_TIMELINE、SIGNAL_EVENT、TRACE_TAG、POLL_EQ、ATOMIC_RMW）的目标语义与执行位置；`cmd=4'b0111` 为保留非法编码。
- SCHED 侧 QWR/QRD 寄存器访问、polling/atomic 系统内存主接口、flush 恢复与 trace 管理。
- event/timeline 的两类更新源：软件 `SIGNAL_*` 指令，以及 GEMM/DMA 完成驱动的硬件信号源。
- 编译期参数、复位行为、异常上报与已知实现限制。

本文不包含：

- RISC-V 标量核本身的指令集与流水线行为，仅定义其对 Queen 的接口义务。
- GEMM、DMA、VPU 三个 DSA 的内部实现，仅定义 Queen 依赖的接口契约。
- 中断控制器、地址映射表、操作系统与驱动模型。
- 资源申请、分配与回收协议。软件通过 Queen 资源寄存器申请 event/timeline，具体寄存器定义不在本文范围内，`queenISA.md` 第 8 节同样将其留给寄存器表。

### 1.3 术语与规范性用语

“必须”表示强制契约；“应”表示推荐要求；“可”表示可选能力。“不适用”表示模块确实无该项；“待确认”表示信息或验证尚未完成。

| 术语/符号 | 定义 | 单位或适用范围 |
|---|---|---|
| Queen | NPU core 内负责 DSA 命令派发与共享同步资源的硬件单元 | 本文对象 |
| Scalar Core | 单线程标量控制 CPU，Queen 的上游 | 外部对端 |
| endpoint | 指令目标单元，2-bit 编码 `inst[31:30]` | 00 GEMM / 01 DMA / 10 VPU / 11 SCHED |
| lane | 同一周期内 CPU 可并行提交的指令通道 | 0..instructionLanes-1，编号小者为程序序在前 |
| entry | 一条已接受 QRD 及其操作数的存储单元 | 只有 QRD 有 entry；其余指令 fire 即退休，不占 entry |
| slot / 包 | 一次原子入队的 lane 集合 | 一个 slot 最多含 instructionLanes 条指令 |
| 次拍操作数 | `inst.fire` 次一周期返回的 `rs1/rs2` | 相对 `inst.fire` 周期 +1 |
| native command | DSA 自身的命令格式 | GEMM `WorkerBeeCmd` / DMA `FbCmd` |
| 强 idle | 设备与 adapter 均无在途工作的状态 | 见 5.6 与 `queenHarewareInterface.md` 5.3 |
| QRD | 读取一次 DSA 寄存器的 Queen 指令 | 唯一需要 CPU 等待响应的指令 |

### 1.4 参考资料与适用基线

| 资料 | 版本或路径 | 用途 |
|---|---|---|
| Queen ISA | `src/queen/doc/queenISA.md` | 指令编码、语义与软件可见行为 |
| Queen 硬件接口 | `src/queen/doc/queenHarewareInterface.md` | 顶层接口形状与握手契约 |
| 规格模板 | `src/doc/spec_template.md` | 本文结构与 Feature ID 规则 |
| 派发数据通路 RTL | `src/queen/scala/main/QueenDsaDecoder.scala`、`QueenDsaAdapter.scala` | 已实现行为的唯一事实源 |
| 顶层与发射入口 | `src/queen/scala/main/QueenTop.scala`、`QueenElaborate.scala` | 配置通路集成边界与 verilog 发射 |
| 通用设备寄存器接口 | `src/queen/scala/common/QueenDsaRegIf.scala` | 设备侧契约参考实现 |
| 编译期参数 | `src/queen/scala/main/QueenConfig.scala` | 参数与校验 |

## 2. 模块概述

### 2.1 定位与职责

Queen 处在 Scalar Core decoder 与 GEMM、DMA 两个 DSA 之间，承担三件事：

1. 接收 Scalar Core 按 endpoint 分流后送来的指令，把指令与其次拍源操作数合并成一条完整的命令条目。
2. 按 endpoint 把条目分入 GEMM/DMA 各自的**内存指令队列**与 SCHED 的单级片上暂存，保持同端点内的程序序；SCHED 侧不执行条件等待，派发路径不被等待阻塞。
3. 把这些条目解释为 DSA 原生命令与 polling/atomic 内存事务，并维护 fault 状态与中断。

VPU 不属于 Queen 的调度范围。目标为 VPU 的配置、RUN、WAIT 和 TRACE 指令由 Scalar Core decoder 直接送入 VPU 前端；Queen 不建立 VPU 命令队列，也没有到 VPU 的命令输出接口，`endpoint=2'b10` 误路由进来一律报 trap。Queen 与 VPU 之间只有 `vpuCompletion` 输入（已实现，与 GEMM/DMA 同权进 sync 与 fault）与同步资源查询（仍 TBD，只保留契约）。

当前交付的 RTL 覆盖第 1、2 条全部，以及第 3 条中除 trace 记录流下游与 VPU 同步查询外的全部内容；真实设备侧的命令映射与 completion 生成由设备按本规格自行对齐（`WorkerBee`/`ForagerBee` 已对齐，`QueenTop` 尚未例化真实设备）。

### 2.2 系统边界

| 外部对象 | 与本模块的交互 | 外部承担的责任 |
|---|---|---|
| Scalar Core decoder | 输入 `inst`（`pc`+`inst`）、次拍交织 `regRead[2L]`；输出 `asyncRd`、`trap`、`irq`、`idle` | 按 endpoint 分流，VPU 指令不得送入 Queen；已 fire 指令的源操作数必须在约定周期返回且不得撤销 |
| GEMM DSA | Queen 输出 native 命令与读请求，接收 response、completion、fault、强 idle | 提供命令接收握手、完成与错误回传、真实 idle |
| DMA DSA | Queen 输出 `FbCmd`，接收 `FbDone`、occupancy、busy | 提供 tag 回传、错误回传与资源占用查询 |
| VPU | 输入 `vpuCompletion`（已实现）；`vpuSyncQuery`/`vpuSyncValue` 仍 TBD，只保留契约。**无命令口、无 `deviceIdle`、无 flush 握手** | 自行保证 VPU 侧指令顺序、WAIT 阻塞与标量写回/退休；自行保证 flush 期间不残留旧 context |
| 系统内存 | Queen 以**一个** AXI4 主口 `memAxi` 访问（`extAtomic=true` 时带 AXI5 ATOP）：GEMM/DMA 队列的写入与取指、`POLL_EQ`/`ATOMIC_RMW` 三者共用，经 `QueenMemArbiter` 两级仲裁 | 提供队列存储空间与 polling/atomic 事务所需的原子语义与时序；AXI 同 ID 按序返回、异 ID 可乱序；`W` 跟随 `AW` 顺序 |
| 时钟复位环境 | 单时钟域，同步复位 | 跨时钟集成时在边界增加 CDC 结构 |

### 2.3 总体框图

```text
Scalar Core decoder
   │ inst[lanes] / rs1,rs2[lanes]（次拍）
   ▼
┌──────────────────────────── Queen ────────────────────────────┐
│ 前端合并 ──> endpoint 分流 ──┬─ 内存队列（GEMM/DMA 各一条）─┬─ 端点同步执行点 ─┬─ GEMM adapter ──> GEMM
│   (已实现)     (已实现)       │    QueenCmdQueueMem         │  QueenEndpointSync └─ DMA  adapter ──> DMA
│                              │                             │  （poll/atomic/signal + 0x300..0x3FF 窗口）
│                              └─ SCHED 暂存 ─ SchedCtrl ──┬─> 同步资源 / fault
│                                                          └─> SIGNAL_*（SCHED 侧）
│                       两个执行点 ─RRArbiter─> QueenMemMaster（poll/atomic）
│                                        三主口 ──> QueenMemArbiter ──> memAxi
│ asyncRd / trap / irq / idle  <── 前端与 Scheduler
└───────────────────────────────────────────────────────────────┘
   VPU：completion / sync query ──> Scheduler 汇总
```

## 3. 功能清单（Feature List）

### 3.1 Feature ID 规则

模块代号为 `QN`。功能、性能、debug 三类独立编号，`xxx` 为从 001 开始的三位十进制序号。ID 不是寄存器地址、指令操作码或错误码，不因章节移动而变化。移除条目保留原 ID 并标记“已移除”。只有“已实现”行构成当前能力索引；`待确认`、`未实现` 不构成支持承诺。

### 3.2 功能清单

| Feature ID | 功能名称 | 实现状态 | 适用条件与主要约束 | 契约章节 |
|---|---|---|---|---|
| QN-F001 | 多 lane 指令接收与次拍源操作数合并 | 已实现 | 每 lane 独立 `Decoupled` 接收；`rs1/rs2` 为无 ready 的 `Valid`，仅在 fire 次一周期采样 | 5.1 |
| QN-F002 | endpoint 分流与整包 lane 有效标记 | 已实现 | 按 `inst[31:30]` 分入 GEMM/DMA/SCHED；`2'b10` 无目标队列；每包保留原始 lane 位置 | 5.2 |
| QN-F003 | GEMM/DMA 各一条内存指令队列与 SCHED 暂存 | 已实现 | GEMM/DMA 各持一个 `QueenCmdQueueMem`：把命中该端点的 lane 拆成 80/48 bit 定宽槽、攒进 256 bit 累加器、封口成定长 32 字节包经 AXI4 写入系统内存（16 bit 包头 + 240 bit 载荷，最多 5 槽）；基址/容量由 SCHED `0x70..0x73` 配置，`Q_CAP_* = 0` 时该队列不准入，容量单位是包；已提交写指针只在含 `RUN`/`QRD` 边界槽的包的 B 响应返回后推进，读侧按包序取已提交段、在途读深度 `queueReadOutstanding`；SCHED 仍为片上 1 级暂存且指令原样透传 | 5.2 |
| QN-F004 | 整包出队握手与背压保持 | 已实现 | 出口为整包 `Decoupled`；`valid && !ready` 期间 payload 不变 | 5.2 |
| QN-F005 | 入口背压与 lane 接受规则 | 已实现 | 不要求连续前缀；`inst.ready` 按目标资源容量预约，规则见 5.1 | 5.1 |
| QN-F006 | 指令合法性检查与同步 trap | 已实现 | 检查 opcode/funct3/cmd/保留位/`regBase=63`/endpoint 约束（含 `endpoint=2'b10` 误路由；`RUN`/`FENCE`/`POLL_EQ`/`ATOMIC_RMW` 只允许 GEMM/DMA；`WAIT_*` 不可发 SCHED；`SIGNAL_*` 三端点均可；`FLUSH` 固定 SCHED）/`inst[25]` 规则/空组 `RUN`；只报程序序最早一条，其后 lane 不 fire；设备寄存器地址与执行期错误不在前端检测 | 5.3 |
| QN-F007 | 前端请求 entry 与退休时序 | 已实现 | **只有 QRD 是异步返回**：`QWR1/QWR2/QCTRL` 在 `inst.fire` 即满足 CPU 侧退休条件，Queen 侧不再为它们设 entry 或退休端口；`QRD` 的结果只由 `asyncRd` 表达，没有退休通告端口（QN-F008/F009）。fire 时已按目标资源容量预留空间（内存队列在途写槽/SCHED 暂存/在途读表），次拍操作数不可暂停 | 5.3 |
| QN-F008 | QRD 顺序读响应表 | 已实现 | `QueenQrdTracker`：前端 accept 时按 lane 序分配 entry（一拍最多 `instructionLanes` 条），`qrdDepth` 个在途槽；GEMM/DMA/SCHED 各一个响应 FIFO 缓存早到响应，跨端点乱序到达仍按请求序写回；同端点响应保序是设备义务，故 entry 不存 regAddr。`qrdDepth` 是**系统内 QRD 总数上限**（已 accept 未执行 + 执行中 + 已应答未退休） | 5.4 |
| QN-F009 | 异步标量写回 `asyncRd`（无退休端口） | 已实现 | 只有表头可驱动 `asyncRd`；`rd=x0` 不写回但仍执行读取，由 Queen 内部出队、不通知 CPU；**读错误照常以 `asyncRd` 写回 `0xdeadbeef` 哨兵值**（不产生 trap），同时记 fault kind=4；`asyncRd` 反压期间表头保持 | 5.4、接口 3.8 |
| QN-F010 | 配置影子寄存器与 `macroEop` 原子快照 | 已移除 | 配置寄存器归 DSA 所有，Queen 不保存影子、不生成快照；由 QN-F030 取代 | 5.5 |
| QN-F011 | 端点执行队列与顺序保持 | 已实现 | `QueenEndpointCtrl` 整包寄存 + lane 游标，按 lane 序消费控制命令并转发 QWR/QRD/RUN 切片；条件未满足只停本端点队头，其后 lane 不越过 | 5.6 |
| QN-F012 | GEMM adapter 与设备完成回传 | 部分实现 | `QueenDsaAdapter` 已把整包展开为 native beat，`RUN` 独占 beat 提交；completion 由设备直接回 `QueenTop`，不经 adapter，Queen 不做 tag 归档。设备侧 `QueenNativeCmd`→WorkerBee 命令映射未实现 | 5.6 |
| QN-F013 | DMA adapter 与设备完成回传 | 部分实现 | 与 GEMM 同一 adapter 与 completion 通路；tag→sequence/pc 映射已取消，`swTag` 由设备在 `start` 当拍采样后随 completion 回传，`FbDone.err` 由设备放进 `error/code`。设备侧 DMA 配置前端未实现 | 5.6 |
| QN-F014 | DSA 强 idle 判定 | 部分实现 | Queen 侧多层合成已实现：decoder（两条内存队列 `idle` + SCHED 空 + 无 pending）、SCHED 控制器、两端点控制器（`!active`）、adapter（`!active && deviceIdle`），顶层取全部之与；队列 `idle` 须覆盖在途写、已开头的 AW/W 突发与在途读；设备 `deviceIdle` 须覆盖命令、执行、内存响应与未回传 completion，不能只看 `busy` | 5.6 |
| QN-F015 | `FENCE`（仅 GEMM/DMA 本地） | 已实现 | 队头等 `adapter.idle`（含设备强 idle）；`endpoint=SCHED`/`VPU` 为非法编码；不产生 CPU 可见事件 | 5.7 |
| QN-F016 | `WAIT_EVENT` | 已实现 | 条件 `(event[group] & rs1) == rs1`；只查询不消费，不通知 CPU | 5.7 |
| QN-F017 | `WAIT_TIMELINE` | 已实现 | 条件 `(int32_t)(completed[id] - target) >= 0`，8 个 32-bit timeline；回绕后仍正确判定 | 5.7 |
| QN-F018 | `SIGNAL_TIMELINE` | 已实现 | endpoint 可为 GEMM/DMA/SCHED，在**该端点自己的队列**里按程序序执行；按 `rs1` 索引是否为 `x0` 决定自增或赋值，不看读回值；显式回退抑制更新并报 fault(kind=2)；同拍多路显式赋值同一条 timeline 时抑制该次赋值并同样报 kind=2 | 5.7 |
| QN-F019 | `SIGNAL_EVENT` | 已实现 | endpoint 可为 GEMM/DMA/SCHED，在该端点自己的队列里执行；`inst[25]` 为 set/clr；与硬件置位同拍冲突时逐位置位优先 | 5.7 |
| QN-F020 | `TRACE_TAG` | 部分实现 | 在端点控制器/SCHED 控制器按 lane 序消费，不停等派发，并在消费当拍吐出记录（QN-F034）；记录流下游的协议、格式与存储未定 | 5.7、接口 6.2 |
| QN-F021 | `POLL_EQ` | 已实现 | endpoint 只能是 GEMM/DMA，在**本队列的 `QueenEndpointSync`** 执行：4-byte 对齐 32-bit 读，重读间隔由 SCHED `0x02+2q POLL_INTERVAL` 给出（复位 8，写 0 非法）；**只阻塞本队列队头**，另一条队列与 SCHED 通路照常推进；SCHED `0x03+2q POLL_TIMEOUT`（复位 0=禁用）到期报 kind=3/code=2 并中止本命令、放行本队列，在途 READ 未回时须等它回来，是否 flush 由软件决定；不产生 CPU 可见完成通知 | 5.7、8.3.1 |
| QN-F022 | `ATOMIC_RMW` | 已实现 | endpoint 只能是 GEMM/DMA，在本队列的 `QueenEndpointSync` 执行；`aux[1:0]` 为 ADD/CLR/SET/SWAP，必须映射为真实原子事务；**发出即放行**，最多 `memInflightDepth` 笔在途（两条队列共用一个 `QueenMemMaster`）；不产生 CPU 可见完成通知 | 5.7 |
| QN-F023 | timeline/event 资源、三端点软件源与 VPU 只读查询 | 部分实现 | `QueenSyncState` 已实现 32 event group × 32 bit 与 8 timeline × 32 bit、只读视图、硬件源（同拍三端点按位或/计数相加）、**三路软件源**（GEMM/DMA/SCHED 各一个 `QueenSyncWrite`，同拍按位或/按次累加，不丢任何一路；同拍多路显式赋值同一条 timeline 时抑制该次赋值并报 kind=2）与事件区总线从口的远端置位源（QN-F036，只置位）；软件读通路已由 SCHED `QRD` 落地（QN-F032）；VPU 查询未实现 | 5.8 |
| QN-F024 | 完成通知计数与 level 中断 | 已移除 | V2 删除 Queen 侧通知机制：设备工作完成由设备自己的中断块上报，跨引擎条件由 event/timeline 表达。`POLL_EQ/ATOMIC_RMW` 已裁定为无 CPU 可见完成通知 | 5.8 |
| QN-F025 | 异步 fault 汇总与恢复 | 已实现 | 只保留最新一条 `{valid, kind, endpoint, code}` + level `faultIrq`/`irq`；十八源固定优先级（completion GEMM/DMA/VPU > wrErr GEMM 端点/DMA 端点/GEMM 循环块/DMA 循环块/SCHED > 循环控制器 GEMM/DMA > 内存错误 GEMM/DMA > QRD 读错误 > timeline 回退 > 队列总线错误 GEMM/DMA > 队列配置非法 GEMM/DMA），新错误优先于清除；清除由软件写 SCHED `0x00` 或 flush 清状态触发，顶层无 `faultClear` 端口；kind 0/1/2/3/4/5/6 分别为设备执行错误/写非法地址/回退/内存错误/QRD 读错误/指令队列（code 0=队列访存总线错误、1=基址/容量配置非法）/循环控制器（code 见 8.3.2），不瓜分设备码空间；**kind=3 的 endpoint 是发起该命令的端点（0=GEMM、1=DMA）**，**kind=6 的 endpoint 恒为发起该循环的队列号**，kind=2 仍属 SCHED；不带 pc 归因 | 5.8 |
| QN-F026 | polling/atomic 系统内存主接口 | 已实现 | `QueenMemMaster`：AXI4 主口（`memDataBits` 默认 256、`memInflightDepth` 默认 8 笔在途）；全部单拍 32 位窄访问（`len=0`/`size=2`，`strb` 只置位目标 lane）；读与内部读-改-写固定 ID 0，`extAtomic=true` 时原子事务用唯一 ID=槽号+1，响应按 ID 归槽、**退休按请求序**；同地址后发者等前笔完成；`extAtomic` 双路径（AXI5 ATOP / Queen 内部先读后写）；未对齐不发请求直接报 fault；flush 期间停发命令、未发出条目直接退休并抑制 `rdData`/`err`。**GEMM 与 DMA 两个端点执行点经 `RRArbiter` 共用这一个 `QueenMemMaster`**，在途 `pollOwner` FIFO 记下每笔请求的发起端点，把 `rdData`/`err` 路由回去；它与两条指令队列共用顶层一个 `memAxi`，经 `QueenMemArbiter` 仲裁：poll/atomic 严格优先于队列流量，两条队列之间轮询 | 5.9 |
| QN-F027 | flush/reset 与不可撤销边界 | 已实现 | `QueenFlushCtrl`：三触发源（SCHED `0x01 RECOVER` 写 / `QCTRL FLUSH` cmd=10 / sys 广播 `flushReq`），两侧四相 req/ack；**req 有效期间全程停在 flush 态**；排空后再静默 `flushQuietCycles` 拍无扰动才回 ack，扰动重新计数；前端接受并丢弃、在途 QRD 回 `0xdeadbeef`、DSA 队列全丢、内存队列指针清零且未发出的项丢弃（在途响应按计数吞掉，已开头的 AW/W 突发必须发完）、迟到 completion 丢弃、event/timeline/fault/openGroup 清零；`inst.fire` 为不可撤销边界 | 5.9 |
| QN-F028 | `idle` 与 busy 状态输出 | 已实现 | `QueenTop.idle` = 前端 + SCHED 控制器 + 两端点控制器 + 两 adapter（含设备强 idle）+ 在途读表（含响应 FIFO）+ 内存主接口 + flush 控制器全部空闲；队列 `idle` 含在途写与在途读 | 5.9 |
| QN-F029 | GEMM/DMA 硬件完成信号源 | 已实现 | 目标为设备公共区 `0x080/0x081`，`RUN` 前由 `QWR` 写入；`QueenDsaRegIf` 组合给出目标，设备在 `start` 当拍采样并随 completion 回传，Queen 当拍置位 event 或自增 timeline；不经过 SCHED 暂存 | 5.8 |
| QN-F030 | 配置写转发、`RUN` 提交与配置流控 | 已实现 | `QueenDsaAdapter` 按 lane 序并行展开为 native 命令，`QWR2` 为一条双地址写；只有写可合并 beat，`QCTRL`/`QRD` 独占 beat；流控收为设备单一 `cmd.ready`，无 `ready_start` 端口；`swTag` 透传。completion 接收与强 idle 属 QN-F012/F013/F014 | 5.5 |
| QN-F031 | 通用 DSA 寄存器接口参考实现 | 已实现 | `queen/scala/common/QueenDsaRegIf`：4 lane 并行 beat、单 ready、写不占 resp（per-lane `wrErr` pulse）、shadow/live 双组、`RUN` 当拍 dump 与 `start` pulse、signal 目标与 trace 上下文组合输出（设备 `start` 当拍采样，本模块不锁存）、`IntrRFMS4` 语义中断（0x60 对齐）、配置/状态数量可配；无 `ERR_*` 寄存器，本地错误走中断+状态 | 5.5、接口 14 |
| QN-F032 | SCHED 寄存器前端与同步状态软件读通路 | 已实现 | `QueenSchedCtrl` 就地实现 `0x00 FAULT_CLEAR`(WO)、`0x01 RECOVER`(WO)、`0x40..0x5F EVENT`、`0x60..0x67 TIMELINE`、`0x68..0x6B FAULT_*`（均 RO）、`0x70..0x79` 指令队列配置与观测（`Q_BASE_*`/`Q_CAP_*`/`Q_PACK_TIMEOUT` RW、`Q_WPTR_*`/`Q_RPTR_*`/`Q_OSTATE` RO，**只接受 `QWR1`**）；连续 QWR 切片一拍并行执行、QRD/SIGNAL/TRACE/FLUSH 独占一拍；非法写走 per-lane `wrErr`、非法读回 `err=1/data=0`；不复用 `QueenDsaRegIf`（SCHED 无 RUN、无双组、读的是 Queen 架构状态）。`0x02..0x05` 是两条队列的 poll 配置（`POLL_INTERVAL_*`/`POLL_TIMEOUT_*`，RW，不随 flush 复位），`0x7A..0x7D` 是循环状态与终止（`LOOP_STATE`/`LOOP_LEFT_GEMM`/`LOOP_LEFT_DMA` 只读、`LOOP_ABORT` 只写）；`POLL_EQ`/`ATOMIC_RMW` 不由 SCHED 执行 | 8.3.1 |
| QN-F033 | `FLUSH` 指令 | 已实现 | `QCTRL cmd=4'b1010`，endpoint 固定 SCHED，aux/flag 为 0；与写 `0x01 RECOVER`、CPU `flushReq` 端口共用同一条恢复流程 | 5.9 |
| QN-F034 | `TRACE_TAG` 派发口记录出口 | 已实现 | `TRACE_TAG` 由端点控制器/`QueenSchedCtrl` 在派发口消费（本已如此），消费当拍从 `gemmTrace`/`dmaTrace`/`schedTrace` 吐出 `QueenTraceRecord{swTag=rs1, hwTag=0}`；三端口独立无 ready、可同拍各一条；指令不下发设备。记录流下游协议与格式仍 TBD | 接口 6.2 |
| QN-F035 | VPU completion 接入 | 已实现 | `vpuCompletion` 输入与 GEMM/DMA 同权：`hwSignal` 进 `QueenSyncState`（Vec(3) 同拍按位或/计数相加）、`error/code` 进 fault（kind=0、endpoint=2）；flush 期间丢弃并计入静默窗扰动。无 VPU 命令口/`deviceIdle`/flush 握手，VPU 排空由设备侧保证 | 接口 6.1、5.4 |
| QN-F036 | 事件区 APB4 从口（只开放置位） | 已实现 | `QueenEventSlave` 接顶层 `eventApb`（APB4，地址宽 32、数据宽 32、`useSlaveError = true`）：只解码 `0x40..0x5F`，`PWDATA` 按位写 1 置位、`PSTRB` 未覆盖字节按 0 处理，`PREADY` 恒 1；读访问与窗口外写访问无副作用并回 `PSLVERR`；远端源只能置位、不能清除，与软件清零同拍逐位置位优先，与硬件/软件置位同拍按位或；flush 仍清零。本地 `QRD` 读通路不变；SoC 侧地址译码与互联接入由集成方完成 | 5.8、接口 7 |
| QN-F037 | 端点同步执行点与队列侧 Queen 内部寄存器窗口 | 已实现 | `QueenEndpointSync`（GEMM/DMA 各一个）接在队列读侧与 `QueenEndpointCtrl` 之间：消费本队列的 `POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_EVENT`/`SIGNAL_TIMELINE`，其余命令原样转发；`POLL_EQ` 只钉本队列队头。`0x300..0x3FF` 的 `QWR1`/`QRD` 由上游的 `QueenLoopReplay` 消费（QN-F038），到不了这一级；本级端口随之去掉 `wrErr`、新增 `devPending`/`pollInterval`/`pollTimeout` | 5.7、8.3.2 |
| QN-F038 | 循环控制器 | 已实现 | `QueenLoopReplay`（GEMM/DMA 各一个）接在队列读侧与 `QueenEndpointSync` 之间，拦截本队列 `0x300+0x40q` 循环块内的 `QWR1`/`QRD`：就地生效或由 Queen 本地应答，**都不转发给设备**；另一条队列的块与 `0x380..0x3FF` 保留段写报 `wrErr`、读回 `err=1`；循环块配置寄存器不随 flush 复位，flush 只清执行态。`LOOP_START` 校验通过后按 `LOOP_ITER` 轮重复「读回 → 写回（设备值 + `LOOP_STEP[k]`，32 位回绕、不缓存首轮值）→ 注入 `LOOP_NRAW` 个原始槽」三相；执行态（含排空）期间到达的设备读应答归循环、其余时间归指令流，`LOOP_START` 等本队列设备侧在途读清空才生效，因此两段响应不会混序；设备读回 `err=1` 或写 `0x7D LOOP_ABORT` 立即 abort，abort 后等在途读排空才把响应归属还给指令流。`loopParticipants`（默认 4，`require(1..16)` 且 `<= qrdDepth`）决定步进寄存器个数，原始槽固定 4 个 | 5.7、8.3.1、8.3.2、接口 15.1 |

### 3.3 性能清单

| Feature ID | 通路/性能项目 | 实现状态 | 位宽、带宽或接受/发射/完成率 | 并行能力、成立条件与瓶颈 | 关联功能/契约章节 |
|---|---|---|---|---|---|
| QN-P001 | Scalar Core 指令接受通路 | 已实现 | 每 lane 32 bit；最多 `instructionLanes` 条/周期（默认 4） | 各 lane 独立握手；GEMM/DMA lane 各看自己内存队列的 `admit`（在途写槽与 `Q_CAP_*` 余量），SCHED lane 独立按 1 级暂存准入 | QN-F001、QN-F005；12.2 |
| QN-P002 | 内存队列与 SCHED 暂存的入队/出队率 | 已实现 | 每端点在途写上限 `queueWriteInflight` 笔（默认 2）、在途读深度 `queueReadOutstanding` 笔（默认 8，按包序、不乱序预取）；SCHED 1 包/周期 | 一个 32 字节包最多 5 个槽；队列吞吐受总线往返时延与仲裁限制，写侧吞吐还受 `queueWriteInflight` / B 延迟约束；SCHED 深度 1 使连续 SCHED 命令按 1 条/2 周期接受 | QN-F003、QN-F004；12.2 |
| QN-P003 | GEMM/DMA/SCHED 三条出口并行推进 | 已实现 | 3 条独立出口 | GEMM/DMA 各持私有内存队列，一侧停住只钉住自己的队列，另一侧照常出队；SCHED 与两者互不阻塞 | QN-F002、QN-F003；12.2 |
| QN-P004 | 次拍操作数合并延迟 | 已实现 | 固定 1 周期采样窗 | 只覆盖 `inst.fire` 后紧邻的一周期，不可暂停 | QN-F001；12.2 |

### 3.4 Debug 清单

| Feature ID | Debug feature | 实现状态 | 观测/控制能力、适用条件与主要约束 | 契约章节 |
|---|---|---|---|---|

当前交付没有内建 debug 能力：无 trace 缓冲与归档、无内部状态访问端口、无故障注入。仿真断言和波形属于验证设施，不计入 debug 功能。`TRACE_TAG` 是产品功能（QN-F020/F034，记录已产生但下游未定），不为它分配 debug ID。

## 4. 架构说明

### 4.1 子模块划分

| 子模块或逻辑块 | 职责 | 相互依赖 |
|---|---|---|
| 前端合法性与 trap（`QueenDsaDecoder` 内） | 组合判定各 lane 编码合法性，按 lane 序折叠 openGroup，报程序序最早的非法指令 | 先于 fire；非法 lane 及其后 lane 不 fire |
| 前端合并（`QueenDsaDecoder` 内） | 锁存本拍接受的 `inst`，在次拍与 `rs1/rs2` 合并为 `QueenDsaCommand` | 输入来自 Scalar Core；输出为 4-lane 包 |
| endpoint 分流（`QueenDsaDecoder` 内） | 用 `inst[31:30]` 给每 lane 打标 | 依赖前端合并结果 |
| GEMM/DMA 内存指令队列（`QueenCmdQueueMem`） | 每端点一个：把命中 lane 拆成 80/48 bit 定宽槽攒进 256 bit 累加器，按凑满/放不下/`cnt==5`/剩余<48 bit/`RUN` 或 `QRD`/超时封口成定长 32 字节包经 AXI4 写入内存；边界提交（在途写表记「该包是否含 `RUN`/`QRD` 边界槽」，B 响应返回后才推进已提交写指针）；读侧在途深度 `queueReadOutstanding`，解析器把槽重组成前缀有效的 4-lane 组；基址/容量检查与 `cfgErr`；flush 清指针、丢弃未发出的包、吞掉迟到响应 | 写与取指共用固定 ID `queueAxiId`；出口仍接端点控制器的整包 `Decoupled`；`admit`/`idle`/`busErr`/`cfgErr`/`wptr`/`rptr`/`rdOutstanding`/`wrOutstanding`/`empty` 回送 decoder 与 `QueenSchedCtrl` |
| SCHED 暂存 | 1 级整包暂存，无游标、无等待，不写内存 | 同上 |
| 内存仲裁（`QueenMemArbiter`） | 已实现：三主口（`QueenMemMaster`、GEMM 队列、DMA 队列）到顶层一个 `memAxi` 的两级仲裁——poll/atomic 严格优先，两条队列之间 AW/AR 各自轮询；用发出序 FIFO 保证 `W` 跟随 `AW` 顺序，并按「队列 ID 走发出序 FIFO、其余 ID 整段交 `QueenMemMaster`」路由 B/R 响应 | 队列命令登记不下（响应路由 FIFO 满）时不出 `AW`/`AR` |
| 端点同步执行点（`QueenEndpointSync`） | 已实现，GEMM/DMA 各一个：接在队列读侧与端点控制器之间，消费本队列的 `POLL_EQ`（poll 状态机 + 超时中止）、`ATOMIC_RMW`（发出即放行）、`SIGNAL_EVENT`/`SIGNAL_TIMELINE`（转成一次 `QueenSyncWrite`），并拦截 `0x300..0x3FF` 窗口地址的 `QWR1`/`QRD`（由 Queen 自己应答，不转发设备）；其余命令原样转发 | 队列读侧出口 → 端点控制器入口；内存请求经 `RRArbiter` 进 `QueenMemMaster`，`rdData`/`err` 按 `pollOwner` 路由回本执行点；读响应接 `QueenQrdTracker` 对应端点的响应 FIFO；窗口写错误走本端点的 `wrErr` |
| 端点控制器（`QueenEndpointCtrl`） | 已实现，GEMM/DMA 各一个：整包寄存 + lane 游标，按 lane 序消费 `FENCE/WAIT_*/TRACE_TAG`，把队头连续 QWR/QRD/RUN 切片转发给 adapter | 接在端点同步执行点出口与 adapter 之间；`FENCE` 取 `adapter.idle`，`WAIT_*` 取同步资源视图 |
| SCHED 控制器（`QueenSchedCtrl`） | 已实现：连续 QWR 切片一拍并行执行、其余命令各独占一拍；就地实现 SCHED 寄存器映射（8.3.1），输出 `QueenSyncWrite`、读响应、`wrErr`、`faultClear`、`flushTrig`，并执行 `SIGNAL_EVENT`/`SIGNAL_TIMELINE`（`POLL_EQ`/`ATOMIC_RMW` 已迁到端点同步执行点） | 接在 SCHED 暂存出口；读响应送 `QueenQrdTracker` 的 SCHED 来源 FIFO；`0x70..0x79` 队列寄存器读写送 decoder |
| QRD 在途表（`QueenQrdTracker`） | 已实现：前端 accept 时按 lane 序多推入口，`qrdDepth` 个 entry `{pc, rdIndex, source, dummy}`；GEMM/DMA/SCHED 各一个响应 FIFO；按程序序驱动 `asyncRd` 并内部出队；flush 期间全部 entry 回 `0xdeadbeef` | 准入余量回送 decoder；`resp.ready` 恒 1；同端点响应保序是设备义务 |
| 派发 adapter（`QueenDsaAdapter`） | 每端点一个：整包寄存 + beat 起点游标，按 `nativeWidth` 并行展开；写合并、`QCTRL`/`QRD` 独占 | 接在端点控制器之后；流控由设备单一 `cmd.ready` 表达 |
| 通用 DSA 寄存器接口（`QueenDsaRegIf`） | 设备侧参考实现：shadow/live、RO 状态、中断四寄存器、公共契约区、`start` pulse 与 signal/trace 上下文组合输出 | 位于 `queen/scala/common`，由 DSA 例化；不锁存在途上下文，不含 completion 生成与执行逻辑 |
| 同步状态（`QueenSyncState`） | 已实现：32 event group × 32 bit、8 timeline × 32 bit，硬件完成源 + 三路软件 SIGNAL（GEMM/DMA/SCHED）+ 事件区远端置位共五个更新源，外露只读视图与回退/赋值冲突报告 | 硬件源同拍三端点按位或/计数相加；三路软件源同拍按位或/按次累加、逐位置位优先；远端源只置位；VPU 查询未实现 |
| 事件区从口（`QueenEventSlave`） | 已实现：APB4 从口，只解码事件区 `0x40..0x5F`，按写 1 置位给出 `Valid{group, mask}` | 供 SoC 内其它主机发布事件；读访问与窗口外写访问回 `PSLVERR` 且无副作用；接入 `QueenSyncState` 的第三个置位源 |
| GEMM 设备前端 | 目标契约：`QueenNativeCmd`→WorkerBee 命令映射、上下文采样、completion 与 `deviceIdle` 生成 | 设备侧工作，未实现 |
| DMA 设备前端 | 目标契约：寄存器写 + `RUN` 组装 `FbCmd`、上下文采样、`FbDone`→completion | 设备侧工作，未实现 |
| 内存主接口（`QueenMemMaster`） | 已实现：AXI4 主口，`memInflightDepth` 笔在途（每槽同时最多一笔总线事务）；读与内部读-改-写固定 ID 0、原子事务唯一 ID=槽号+1；响应按 ID 归槽、按请求序退休；READ 结果送 `POLL_EQ` 比较器，ATOMIC 只看 error；`r.ready`/`b.ready` 恒 1 | AXI 只需满足「同 ID 按序、异 ID 可乱序」；flush 期间停发命令、未发出条目直接退休并抑制输出；作为 `QueenMemArbiter` 的最高优先级主口 |
| flush 控制器（`QueenFlushCtrl`） | 已实现：三触发源汇聚，两侧四相 req/ack；先设备握手、再等全排空、再静默 `flushQuietCycles` 拍无扰动、然后清架构状态、最后回 CPU ack；`flushReq` 有效期间全程停在 flush 态 | 向 decoder/两端点控制器/两 adapter/SCHED 控制器/QRD 表/内存主接口/两条内存队列广播 `flushing` 电平与 `start`/`clearState` pulse |
| 顶层 `QueenTop` | 已实现：例化 `QueenDsaDecoder`（内含两条 `QueenCmdQueueMem`）、两个 `QueenEndpointSync`、两个 `QueenEndpointCtrl`、两个 `QueenDsaAdapter`、`QueenSchedCtrl`、`QueenSyncState`、`QueenEventSlave`、`QueenQrdTracker`、`QueenMemMaster`、`QueenMemArbiter` 与 `QueenFlushCtrl`，外露 CPU 侧 `inst/regRead/trap/asyncRd/flushReq/flushAck`、两端点 native beat 与读响应、两端点 completion/wrErr/deviceIdle/flushReq/flushAck、AXI4 主口 `memAxi`、APB4 从口 `eventApb` 与 `idle/events/timelines/fault*/irq` 输出 | 配置、完成、同步、读回与恢复通路的集成边界；SCHED 暂存出口已内部消费不再外露；trace 管理尚未接入 |

`QueenTop` 是当前的发射目标（`QueenElaborate` → `src/queen/verilog`）。遗留 V1 簇（`Queen`、`QueenInterface`、`QueenISAEnum`、被整体注释且引用不存在 `WbConfig` 的 `WorkerBeeQueenAdapter`）已删除，`QueenCpuInterface.scala` 保留 V2 的 `QueenIssue/QueenTrap/QueenTrapCause/QueenAsyncRd`（`QueenRetire` 已删除）。

配置、完成、同步、读回与恢复通路已整条闭环验证：`QueenTop` 直接对接两个 `QueenDsaRegIf` 与一个假 DSA（`start` 当拍采样上下文、延迟若干拍回传 completion、四相 flush ack），指令流经 native beat 落到设备寄存器、`RUN` 产生 `start` pulse，completion 回到 Queen 后置位 event，进而解除同端点队头 `WAIT_EVENT` 的阻塞并放行其后的配置写与 `RUN`；`QRD` 经在途表按程序序写回 GPR，软件可读同步状态与 fault 记录并写 SCHED `0x00` 清除 fault；三个 flush 触发源都能把卡在 `WAIT` 后面的在途 QRD 以 `0xdeadbeef` 写回并清零架构状态。真实设备执行与 trace 管理仍在这条通路之外。

### 4.2 数据通路与控制通路

已实现的通路是纯组合合并加两级存储：

1. `pending(i)` 每周期取 `io.inst(i).fire`，`pendingInst(i)` 在 fire 时锁存指令字。因此一包的有效 lane 恰好是本拍 fire 的 lane，位置不变。
2. `batch(i)` 为组合 `Wire`：`valid` 取 `pending(i)`，`inst` 取锁存值，`rs1/rs2` 取本拍 `io.rs1/rs2(i)` 且仅在 `pending(i)` 为真时有效，否则填 0。
3. 同一 4-lane 包按端点掩码后分别交给 GEMM/DMA 各自的内存队列，命中该端点的 lane 被拆成 80/48 bit 定宽槽攒进 256 bit 累加器，封口后写成一个 32 字节包；SCHED lane 另写一份到 1 级片上暂存（指令原样透传，不过打包）。未命中的 lane 不进队列。
4. GEMM/DMA 队列包经 `QueenMemArbiter` 写进系统内存（固定 ID `queueAxiId`）；含 `RUN`/`QRD` 边界槽的包的 B 响应返回后已提交写指针才推进，读侧据此取包、解析槽并按槽序重组成前缀有效的 4-lane 组交给 `QueenEndpointSync`；`io.scheduler` 直连暂存出口交给 `QueenSchedCtrl`。

队列之后是端点执行层：GEMM/DMA 各有一个 `QueenEndpointSync`（消费本队列的 poll/atomic/signal 并拦截 Queen 内部窗口）、一个 `QueenEndpointCtrl` 与一个 adapter，把配置写与 `RUN` 转发到设备；SCHED 侧是同步资源与寄存器前端。这些部件的输入是队列条目，输出不回写前端；唯一的反向通路是 completion、fault 与读写响应。

### 4.3 内部资源组织

| 资源 | 组织方式 | 所有权与访问 |
|---|---|---|
| 每 lane `pending` 位 | 1 bit × instructionLanes | 前端独占写 |
| 每 lane `pendingInst` | 32 bit × instructionLanes | 前端独占写 |
| GEMM/DMA 内存指令队列 | 每端点一个 `QueenCmdQueueMem`：片上只有槽缓冲（深度 8）、256 bit 打包累加器、封口后的包缓冲（深度固定 2）、在途写表（深度 `queueWriteInflight`）、读包缓冲（深度 `queueReadOutstanding`）与包解析器；**队列本体在系统内存**（`Q_BASE_*` 起、每包 32 字节、`Q_CAP_*` 包） | 前端只写本端点队列，读侧只读自己的；已提交写指针 `cwptr` 只在边界包 B 响应返回后推进，`rptr` 只在整包用完后推进；两端点容量与内存区都不共享 |
| SCHED 暂存 | 1 个整包槽 | 前端只写，Scheduler 只读 |
| QRD 在途表 | 已实现（`QueenQrdTracker`），`qrdDepth` 个 entry（默认 16）`{pc, rdIndex(5), source(2), dummy(1)}` + 计数寄存器 + 读写物理索引；三个来源各一个深度 `qrdDepth` 的响应 FIFO | 前端 accept 时按 lane 序多推入口，写回时按程序序出表；物理索引 `% qrdDepth`，与计数分离故深度不必是 2 的幂 |
| 每端点 openGroup 标志 | 已实现，1 bit × 2（GEMM/DMA） | `QWR` 置位、`RUN` 清零，按 lane 序折叠，用于空组 `RUN` 检查 |
| 设备 `cmd.ready` | 单一流控入口，按 beat 内容分类 | 纯写恒 1；`RUN` beat 由设备 credit 与命令队列决定，归还点由设备自定；`QRD` beat 由设备读处理能力决定（Queen 侧 `resp.ready` 恒 1） |
| adapter beat 状态 | 已实现，每端点 1 个整包寄存 + `base` 起点游标（`log2Ceil(lanes+1)` bit） | beat 长度与掩码为组合逻辑；整包发完后才接受下一包 |
| event/timeline | 已实现（`QueenSyncState`），32 组 × 32 bit event、8 × 32 bit timeline | 硬件完成源置位/自增；软件 signal 落地后由同一模块修改；事件区总线从口（`QueenEventSlave`）按写 1 置位；各端点只读查询 |
| 设备 completion 上下文 | 不在 Queen 侧存储：`swTag/hwSignal` 由设备采样并随 completion 回传，`hwTag` 由设备自填 | Queen 当拍消费 `hwSignal`/`error`，`swTag/hwTag` 暂不消费 |
| 端点控制器包状态 | 已实现，每端点 1 个整包寄存 + `base` lane 游标 | 控制命令条件为组合判定；转发切片按原序压缩到 lane 0 起 |
| 端点同步执行点状态 | 已实现，每端点 1 套：`pollBusy/pollWait/pollTimer/pollAddr/pollExp/timeoutCnt`；`POLL_INTERVAL`/`POLL_TIMEOUT` 由 SCHED `0x02..0x05` 持有 | 两端点互不影响；`POLL_INTERVAL`/`POLL_TIMEOUT` 不随 flush 复位；窗口地址的 `QRD` 应答受「设备侧 QRD 全部应答」的计数门控 |
| SCHED 控制器包状态 | 已实现，1 个整包寄存 + `base` lane 游标 | 连续 QWR 切片一拍并行执行；QRD/SIGNAL/TRACE 各独占一拍 |
| fault 记录 | 已实现，`{valid, kind(faultKindWidth，默认 3 bit), endpoint(2 bit), code}` 各一份，只保留最新一条 | 十八源固定优先级；软件写 SCHED `0x00` 清 valid，新错误优先于清除 |

## 5. 功能行为规范

### 5.1 指令接收与次拍操作数

| 契约项 | QN-F001 | QN-F005 |
|---|---|---|
| 前置条件 | 复位已释放；`instructionLanes >= 1` | 同左 |
| 输入与触发 | 每 lane 独立 `inst.valid`；`rs1/rs2` 在 fire 次一周期有效 | 各 lane 的 `ready` 由容量决定 |
| 处理语义 | fire 时锁存 32-bit 指令字；次拍把该 lane 的 `rs1/rs2` 合入条目，未 valid 的源填 0 | 不要求连续前缀，任一 lane 可单独 fire；`ready` 口径见下 |
| 输出与完成 | 形成 4-lane 包，交给 endpoint 分流 | `inst.fire` 即完成接收，不等待后端 |
| 边界情形 | 连续两拍都 fire 时，第一拍的 `pending` 在第二拍被覆盖，故两者不会混淆；未接受 lane 的次拍 `rs` 被丢弃 | 上游在 `valid && !ready` 期间必须保持 `inst` 稳定 |
| 异常关联 | 无断言检查源是否按需返回；需要 `rs` 而 `valid=0` 时静默填 0 | 无 |

`inst.ready` 按 lane 的目标资源预约生成：本拍被接受的 lane，其次拍条目必然能写入，且不破坏“每个资源每周期最多写入一个槽”。规则如下：

- GEMM/DMA lane（`2'b00`/`2'b01`）：各看自己内存队列的 `admit`。`admit = flushing || (enabled && entCnt + inCnt + lanes <= 8 && count + entCnt + inCnt + 2 + lanes <= Q_CAP)`，其中 `enabled = !cfgErr && Q_CAP =/= 0`、`entCnt` 为槽缓冲占用、`inCnt` 为本批有效 lane 数、`count` 为已封口未消费的包数。上游 accept 到入队有一拍延迟，故准入要同时为「本拍入队」与「下拍入队」留位；本拍出队释放的槽在同拍即可被预约。两端点容量与内存区不共享。`Q_CAP_* = 0`（复位值）时该队列**不准入**，CPU 一直等 `ready`。最坏批次下 `Q_CAP_*` 至少要 `instructionLanes + 2` 才收得下第一批。
- SCHED lane（`2'b11`）：1 级暂存在本拍入队/出队后占用为 0 时才接受。准入提前一拍，因此连续 SCHED 命令按 1 条/2 周期接受。
- VPU lane（`2'b10`）：`ready` 恒 0。Queen 不接收 VPU 指令，该编码由 Scalar Core decoder 在进入 Queen 前分流。
- QRD lane（`funct3=3'b010`，任意 endpoint）：在上述资源判定之外再叠加在途读表准入 `qrdUsed + 本拍已接受 QRD 数（含本 lane） <= qrdDepth`。计数按 lane 序折叠，故同拍多条 QRD 只有前 `qrdDepth - qrdUsed` 条能 fire。**分配点在 accept 而非派发**，否则排在 WAIT 后面的读会被后发的读超车。读表满只挡住 QRD lane，同包的写/控制 lane 仍可 fire。

同一包内命中不同资源的 lane 相互独立；同一资源在同一包内只占一个槽，因此每个资源每周期只做一次准入判定。包仍是原子单位，不要求连续前缀，次拍 `rs` 仍只有一拍窗口。

### 5.2 endpoint 分流与命令队列

| 契约项 | QN-F002 | QN-F003 | QN-F004 |
|---|---|---|---|
| 前置条件 | 包已形成 | GEMM/DMA：本端点队列 `admit`（配置合法且有余量）；SCHED：暂存空闲 | 出口非空 |
| 输入与触发 | 每 lane 的 `inst[31:30]` | 该包中至少一条 lane 命中该资源 | 下游 `ready` |
| 处理语义 | `2'b00`/`2'b01`→GEMM/DMA，`2'b11`→SCHED；`2'b10` 不命中任何资源 | 按端点掩码后把命中 lane 拆成 80/48 bit 定宽槽攒进 256 bit 累加器，封口后写成 32 字节包写入内存；SCHED lane 另写一份到片上暂存，指令原样透传 | 每次 fire 传输一个前缀有效的 4-lane 向量，只有本端点 lane 有效 |
| 输出与完成 | 每条队列的 `in.valid` 为包内本端点 lane 的或；暂存的 `in.valid` 为包内 SCHED lane 的或 | 一个 32 字节包最多装 5 个槽；写侧 `in.fire` 即完成接收（CPU 侧退休点仍是 `inst.fire`），不等待总线响应 | 出口由读侧包解析器把槽重组成前缀有效的 4-lane 组给出；`valid && !ready` 期间 payload 不变 |
| 边界情形 | 同一包同时命中 GEMM 与 DMA 时分别进两条队列；同时命中 SCHED 时额外占暂存 1 个槽 | 同包内同一端点的多条 lane 逐条入槽；槽在累加器里跨批续攒，直到封口 | **只有含 `RUN`（`funct3=3 && cmd=9`）或 `QRD`（`funct3=2`）槽的包才是提交边界**：该边界包的 B 响应返回后已提交写指针 `cwptr` 才推进到它的下一包，读侧只取 `rptr =/= cwptr` 的已提交段；无边界槽的包永远不提交、不取指、不出现在出口，其后到达的边界包会一并提交它们 |
| 异常关联 | `2'b10` 的 lane 永远无效，其 `ready` 恒 0 | 无 | 下游必须能整包接收，不能选择性消费部分 lane |

槽序是程序序信息：同一批里编号小的 lane 在程序序上更早，读侧按槽序还原顺序。**读侧不再保留原始 lane 位置**：解析器把槽按序重组成从 lane 0 起的前缀有效组，组不跨包，因此下游看到的 lane 位置与 CPU 发出时的 lane 编号无关，只保证组内与组间的相对顺序。

队列包格式（定长 32 字节 = 256 bit，小端）：

| 位域 | 宽度 | 内容 |
|---|---|---|
| `[15:0]` | 16 | 包头：bit `2k` = 槽 k 有效、bit `2k+1` = 槽 k 类型（0 = 48 bit、1 = 80 bit），`k = 0..4`；bit `[15:10]` 恒 0 |
| `[255:16]` | 240 | 载荷：槽 k 起始位 = `16 + Σ_{j<k} 槽宽(j)` |

有效位必须构成前缀（槽 k 有效 ⇒ 槽 0..k-1 都有效），解析器在第一个无效槽处停止。槽宽只有两种：

- **type1（80 bit，双操作数）**：`[79]` 恒 0、`[78:47]` rs2、`[46:15]` rs1、`[14:11]` cmd（仅 QCTRL）、`[10:5]` aux6、`[4:3]` endpoint、`[2:0]` funct3。`funct3 == 0`（QWR2）与 `funct3 == 3 && cmd ∈ {6, 8}`（`POLL_EQ`/`ATOMIC_RMW`）用这一档。
- **type2（48 bit，单操作数或仅 rd）**：`[47:16]` d32、`[15]` f、`[14:5]` a10、`[4:3]` endpoint、`[2:0]` funct3。`QRD` 的 `rd`（5 bit）并入 `d32[4:0]`。

容量算术：240 bit 载荷下 `5×type2`（240）与 `3×type1`（240）恰好填满，`1×type1 + 3×type2`（224）与 `2×type1 + 1×type2`（208）也装得下；`2×type1 + 2×type2`（256）放不下，必须拆包，属已接受的密度损失。`memDataBits = 256` 时一包占 1 拍，`size` 取 `log2Ceil(min(beatBytes, 32))`、`strb` 覆盖整包 32 字节。

GEMM 与 DMA 各持私有队列，因此一个消费者停在队头等待（例如 DMA 队头的 `WAIT_*`）只钉住自己的队列，另一侧照常出队；代价是容量不共享，单端点突发最多只能用满自己的 `Q_CAP_*` 项。SCHED 是纯片上暂存，不写内存、不执行条件等待；`FENCE`/`WAIT_EVENT`/`WAIT_TIMELINE` 的 `endpoint=SCHED` 为非法编码（`queenISA` 7.2、8、9），跨设备顺序在消费者队列一侧表达。

### 5.3 合法性与退休

| 契约项 | QN-F006 | QN-F007 |
|---|---|---|
| 前置条件 | 已实现的前端接收路径 | 已实现的前端接收路径与 QRD 在途表 |
| 输入与触发 | 本拍各 lane 的 `inst`（组合判定，先于 fire） | `inst.fire` |
| 处理语义 | 前端在退休前检查 opcode、funct3、cmd、保留位、`QWR2.regBase=63`、endpoint 约束（含 `endpoint=2'b10` 误路由、`POLL_EQ`/`ATOMIC_RMW` 只能是 GEMM/DMA、`SIGNAL_*` 三端点均可、`FLUSH` 只能指向 SCHED、`FENCE`/`WAIT_*` 不得指向 SCHED、`RUN` 必须指向 GEMM/DMA 且配置组非空）、`RUN` 的 `aux` 必须为 0、除 `SIGNAL_EVENT` 外全部 `QCTRL` 的 `inst[25]` 必须为 0；同周期多条非法时只报程序序最早的一条，其后 lane 不得 fire | fire 时按目标资源容量预留空间（内存队列在途写槽与 `Q_CAP_*` 余量/SCHED 暂存/在途读表），次拍操作数不可暂停。**只有 QRD 是异步返回**：`QWR1/QWR2/QCTRL` 在 fire 即满足 CPU 侧退休条件，Queen 不为它们设 entry 或退休端口；`QRD` 的结果由 `asyncRd` 表达，无退休通告端口 |
| 输出与完成 | 单周期 `trap`（`pc`/`inst`/`cause`），无 ready | 非 QRD 无输出（退休点就是 `inst.fire`）；QRD 只走 `asyncRd`（每周期至多一条），无退休通告 |
| 边界情形 | 后端才能判定的错误不得走 trap，必须走异步 fault 或 QRD 错误响应 | 已接受指令不得由普通流水线 flush 撤销；后端异步错误不得回溯撤销已退休的 QWR/QCTRL |
| 异常关联 | 10.1 | 10.1、10.2 |

`trap.cause` 编码（`trapCauseWidth` 默认 8 bit，0 表示无异常）：

| cause | 含义 |
|---|---|
| 1 | opcode 不是 `custom-0`（`0x0b`） |
| 2 | funct3 保留（`3'b100`..`3'b111`） |
| 3 | `QCTRL.cmd` 保留（7 或 11..15；10 是合法的 `FLUSH`） |
| 4 | endpoint 约束违规：`endpoint=2'b10`（VPU）的任何指令；`FENCE`/`RUN`/`POLL_EQ`/`ATOMIC_RMW` 不是 GEMM/DMA；`WAIT_*` 指向 SCHED；`FLUSH` 不是 SCHED |
| 5 | 保留字段非 0：`QWR2.inst[10:7]`、`QWR1.inst[11:7]`、`QRD.inst[19:15]`，或该 cmd 要求为 0 的 `aux` 位 |
| 6 | `QWR2.regBase=63` |
| 7 | `inst[25]=1` 但该 cmd 不是 `SIGNAL_EVENT`（V2 已删除 notify，该位为保留） |
| 8 | 空配置组 `RUN`（openGroup 为 0） |
| 9 | 已废止。原 `rdError` 改走异步 fault kind=4，不再产生任何 trap |

同一指令命中多项时按上表顺序取最早一项。`RUN` 的 `rs1/rs2` 是次拍返回的操作数值，不参与前端非法判定。cause 1..8 由前端组合判定并经 `trap` 上报；`trap` 只由前端驱动，异步错误一律走 fault。

### 5.4 QRD 读回

| 契约项 | QN-F008 | QN-F009 |
|---|---|---|
| 前置条件 | 在途表有空位（`qrdUsed + 本拍已接受 QRD 数 < qrdDepth`） | 存在表头 QRD 且其来源的响应 FIFO 非空 |
| 输入与触发 | `inst.fire` 当拍按 lane 序分配 entry；端点返回读响应或错误 | 表头响应到达 |
| 处理语义 | 分配点在**前端 accept**，不是派发点：否则排在 WAIT 后面的读会被后发的读超车。entry 只存 `{pc, rdIndex, source, dummy}`，不存 regAddr——同端点响应保序是设备义务，队头只认来源。GEMM/DMA/SCHED 各一个深度 `qrdDepth` 的响应 FIFO 缓存早到响应；`dummy` 置位时不等响应，直接回 `0xdeadbeef` | 正常结果驱动 `asyncRd{addr,data}`；`rd=x0` 执行读取但不写 GPR，响应到达表头即内部出队；读错误以 `asyncRd` 写回 `0xdeadbeef` 并记 fault kind=4 |
| 输出与完成 | 每周期至多一条写回；准入为每条在途 QRD 预留一个响应槽，故 Queen 侧 `resp.ready` 恒 1 | 无退休端口：`rd≠x0` 时出队与 `asyncRd.fire` 同拍（读错误写回哨兵值），`rd=x0` 时直接内部出队 |
| 边界情形 | 写与控制指令不占读响应顺序；一拍最多 `instructionLanes` 条 QRD 同拍分配，写索引前进 popcount，无效 lane 被压缩跳过 | `asyncRd` 反压期间表头与 `addr/data` 保持；读错误写回 `0xdeadbeef` 并记 fault kind=4，不占用同步 `trap` 端口 |
| 异常关联 | 10.1 | 10.1 |

`source` 编码为 0=GEMM、1=DMA、2=SCHED（endpoint 3 映射为 2）。`qrdDepth` 默认 16、可配，`>= 1`；物理索引用 `% qrdDepth` 取槽，与计数寄存器分离，故深度不必是 2 的幂。

`qrdDepth` 是**系统内 QRD 总数上限**：已 accept 但仍在内存队列里未执行 + 执行中 + 已应答未退休，各占一个槽。分配点仍是前端 accept（见上），因此排在 `WAIT_*` 后面尚未取指的读同样占槽；槽满时该 lane 的 `ready` 拉低，排在它前面的写/控制 lane 不受影响。flush 时仍排在队列里未执行的 QRD 由 `markDummy` 一并标为 dummy，写回 `0xdeadbeef` 且不记 fault。

设备义务（见 `queenHarewareInterface.md` 第 13 章）：**同端点的读响应必须按请求序返回**。Queen 不为读响应打 tag、不做同端点重排；跨端点乱序由三个 FIFO 吸收。`READ` beat 的设备 `cmd.ready` 表达设备自己的读处理能力，与 Queen 的在途表容量无关。

### 5.5 配置写转发与 RUN 提交

| 契约项 | QN-F030 |
|---|---|
| 前置条件 | 目标为 GEMM/DMA；`RUN` beat 要求设备 `cmd.ready=1`，纯写 beat 恒可接受、`QRD` 只看读响应通路 |
| 输入与触发 | `QWR1`/`QWR2` 配置写；`QCTRL RUN` 提交 |
| 处理语义 | 配置写按序转发到设备配置寄存器，Queen 不保存影子；`RUN` 关闭当前配置组并启动设备，不携带配置数据；`swTag`（rs2）原样透传 |
| 输出与完成 | `Decoupled(Vec(nativeWidth, Valid(QueenNativeCmd{op, reg0Addr, reg1Addr, data0, data1, swTag})))`，每 beat 至多 `nativeWidth` 条且至多一条 `RUN`；`RUN` 在前端入队后即可退休 |
| 边界情形 | 同一寄存器重复写以最后一条按序处理者为准（中断 W1C/W1S 例外，跨 lane 按位合并）；配置写之间无先后依赖，但 `RUN` 不得越过同端点此前的 `QWR`；openGroup 为 0 时的 `RUN` 为非法指令；`RUN` beat 的 ready 为 0 时只停该 beat，该端点后续指令按序等待 |
| 异常关联 | 空组 `RUN`、`RUN` endpoint 非法在前端报 trap；寄存器地址合法性不在前端检测，设备访问错误走异步 fault 或读错误响应 |

因为 `RUN` 独占 beat，设备用**单一 `cmd.ready`** 即可表达全部流控：纯写 beat 恒 1，`RUN` beat 取设备能否接受新启动，`QRD` beat 取设备自己的读处理能力（Queen 侧 `resp.ready` 恒 1，见接口文档 13.6）。Queen 侧没有 `ready_start`/`ready_rd` 端口，`out.valid` 不依赖设备信号。credit 是设备内部量，只定义为“还能接受多少条 `RUN`”，**归还点由设备自定**（取走配置即还或完成时还），Queen 不看计数、不另设计数器，也不假设归还点。`RUN` 被设备接受即占用一个 credit。credit 为 0 时该 `RUN` beat 在派发级停等，同组配置写已在更早 beat 发出、不受拖累；该端点后续指令按程序序等待，另一端点不受影响。第一版不把 credit 纳入 5.1 的内存队列准入判定。

`QueenDsaAdapter` 的并行展开规则（接口文档 5.2）：一条指令对应一条 native 命令，`QWR2` 是**一条双地址写**（`op=WRITE2`，`reg1Addr=reg0Addr+1`、`data0=rs1`、`data1=rs2`），`QWR1` 一条单写，`RUN` 一条启动命令（`reg0Addr/reg1Addr/data0/data1` 为 0，`swTag` 取 `rs2`；`rs1` 忽略）。

beat 切分：一个 beat 是包内 lane 的连续切片，长度不超过 `nativeWidth`；**只有 `QWR1/QWR2` 可以合并**——首条有效 lane 是写时向后延伸穿过写与无效 lane，停在第一条 `QCTRL`/`QRD` 之前；首条有效 lane 是 `QCTRL`/`QRD` 时该 beat 只含这一条；全无效切片不占 fire 直接跳过；整包全部 beat 发完后才接受下一包；`in.ready` 取当拍 `base`，故末个 beat fire 的**次拍**才拉高，若其后仍有无效 lane 还要再花一拍跳过该切片。

`RUN` 独占 beat 的直接后果：该次启动的全部配置写都在更早的 beat 落进设备 shadow，设备在 `RUN` 当拍 `live := shadow` 即正确，**不存在“同 beat 写进快照”的问题**。

`nativeWidth` 由 `QueenConfig.nativeLanes` 决定，`0` 表示与 `instructionLanes` 对齐（默认 4），范围 `1..instructionLanes`。默认配置下一个 4 条 `QWR` 的包一拍发完。

当前 adapter 处理 `QWR1/QWR2/QRD/RUN`：`QRD` 展开为一条 `op=READ` 命令（`reg0Addr=inst[29:20]`，数据与 tag 字段为 0），独占一个 beat。`FENCE/WAIT/TRACE` 由端点控制器在本级之前消费；其它编码到达 adapter 会停等并触发仿真断言，属已知集成缺口（见 14.1）。

设备侧义务（实现不在本文范围内）：`RUN` 被接受后，后续 `QWR` 不得改变该 `RUN` 已提交的配置；`WRITE2` 的两个寄存器同时生效；设备在 `start` 当拍采样 `swTag` 与 `0x080/0x081` 信号目标，执行完毕后随 completion 原样回传。要重叠配置准备与执行，设备需自行保证配置快照与在途上下文分离（通常需要双缓冲）。

### 5.6 端点执行与 DSA 适配

| 契约项 | QN-F011 | QN-F012 | QN-F013 | QN-F014 |
|---|---|---|---|---|
| 前置条件 | 端点队列非空 | 队列头为 RUN | 队列头为 RUN | 队列空或全速运行 |
| 输入与触发 | 队头条目条件满足 | 队头为配置写或 `RUN` | 队头为配置写或 `RUN` | 每周期评估 |
| 处理语义 | 同端点的 QWR/RUN/FENCE/WAIT/TRACE 严格按入队顺序执行，队头未完成不得推进后续 | 配置写逐条转发为设备寄存器写，`RUN` 转为启动命令；同一配置组的写与启动不得与其它组交错 | 配置写与 `RUN` 转发到设备配置前端，由设备组装 `FbCmd`；设备采样 `swTag` 并随 completion 回传，Queen 不做 tag 映射 | 顶层 `idle` = decoder idle（两条内存队列 `idle` + SCHED 空 + 无 pending）&& SCHED 控制器 idle && 两端点控制器 idle && 两 adapter idle（`!active && deviceIdle`）；设备 `deviceIdle` 须覆盖队列空、无执行、无未完成内存请求/响应、无未回传 completion |
| 输出与完成 | 队头完成才出队 | 设备寄存器写与启动命令 | 设备配置写与启动命令 | 供 fence、`QUEEN_IDLE` 与状态输出使用 |
| 边界情形 | FENCE/WAIT 阻塞时不阻止其它端点 | `valid && !ready` 期间命令保持；credit 不足时停等 | `FbDone` 可乱序返回；Queen 不重排，`hwSignal` 的置位/自增与到达序无关 | `!busy`、`ready=1` 或输入 FIFO 空都不能单独作为 idle |
| 异常关联 | 10.1 | 10.1 | 10.1 | 无 |

`QueenEndpointCtrl` 的已实现行为：整包寄存 + lane 游标，窗口内首条有效 lane 是 `FENCE/WAIT_*/TRACE_TAG` 时独占一拍消费（条件满足才前进），否则把停在它之前的连续 QWR/RUN 切片转发给 adapter；全无效切片不占 fire 直接跳过。转发切片按原序压缩到 lane 0 起，相对顺序不变。`FENCE` 的条件取 `adapter.idle`（已含设备强 idle），`WAIT_*` 取 `QueenSyncState` 的只读视图。控制命令的 funct3 必须为 `3'b011`——`QRD` 的地址位会落在 cmd 字段上，只看 cmd 会把读命令误判为 `WAIT`。其它编码到达本级停等并触发仿真断言。

`QueenSchedCtrl` 的已实现行为：队头连续的 `QWR1/QWR2` 切片一拍并行执行，其余命令独占一拍；`SIGNAL_EVENT/SIGNAL_TIMELINE` 转成一次 `QueenSyncWrite`，`TRACE_TAG` 消费为 no-op，`QRD` 就地回读架构状态，`FLUSH` 触发恢复流程（5.9）。`POLL_EQ`/`ATOMIC_RMW` 不再进 SCHED。

`QueenEndpointSync` 的已实现行为（GEMM/DMA 各一个，接在队列读侧与 `QueenEndpointCtrl` 之间）：按本队列 lane 序消费 `POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_EVENT`/`SIGNAL_TIMELINE`，其余 lane 原样转发给 `QueenEndpointCtrl`（后者仍只接受 `FENCE/WAIT_*/TRACE_TAG` 与 QWR/QRD/RUN 切片）。`POLL_EQ` 在本执行点内完成比较与重读，只钉住本队列队头；`ATOMIC_RMW` 只要 `QueenMemMaster` 有空槽就发出并立刻放行；`SIGNAL_*` 消费当拍给出 `QueenSyncWrite`。地址落在 `0x300..0x3FF` 的 `QWR1`/`QRD` 在本级被拦截、不转发给设备（8.3.2）。

### 5.7 QCTRL 命令

`QCTRL` 的 `cmd` 分配与 `inst[25]` 的复用规则以 `queenISA.md` 第 6 节为准。下表给出各命令在 Queen 内的执行位置与完成条件；`RUN` 的提交与 credit 规则见 5.5。

| 契约项 | QN-F015 `FENCE` | QN-F016 `WAIT_EVENT` | QN-F017 `WAIT_TIMELINE` | QN-F018 `SIGNAL_TIMELINE` |
|---|---|---|---|---|
| 前置条件 | 已入对应队列 | 同左 | 同左 | 已入 endpoint 指定队列（GEMM/DMA/SCHED） |
| 输入与触发 | 队头执行 | 队头执行 | 队头执行 | 该端点的执行点执行 |
| 处理语义 | GEMM/DMA：等本设备强 idle；`endpoint=SCHED`/`VPU` 为非法编码 | 条件 `(event[aux] & rs1) == rs1`；只查询不消费 | 条件 `(int32_t)(completed[aux[2:0]] - rs1) >= 0` | `rs1` 编码为 `x0` 时自增，否则写入 `GPR[rs1]`；显式值不得回退 |
| 输出与完成 | 条件满足即消费该 lane，放行其后命令；不产生 CPU 可见事件 | 同左 | 同左 | 更新 timeline；不产生 CPU 可见事件 |
| 边界情形 | `endpoint=SCHED`/`VPU` 为非法；跨设备顺序改在消费者队列一侧用 wait 表达 | `endpoint=SCHED` 为非法；条件未满足时其后 lane 一律不越过 | `endpoint=SCHED` 为非法；单个 context 内在途距离必须小于 `2^31`；回绕后仍按 signed 距离判定 | 普通命令不得清零 timeline；同拍两路以上显式赋值同一条 timeline 时不静默取一条，整次赋值抑制 |
| 异常关联 | 10.1 | 10.1 | 10.1 | 显式回退、或同拍多路显式赋值冲突，抑制该次赋值并报异步 fault（kind=2，endpoint=SCHED，code=timeline ID）——执行期才发现，指令已退休；同拍硬件自增照常累加 |

| 契约项 | QN-F019 `SIGNAL_EVENT` | QN-F020 `TRACE_TAG` | QN-F021 `POLL_EQ` | QN-F022 `ATOMIC_RMW` |
|---|---|---|---|---|
| 前置条件 | 已入 endpoint 指定队列（GEMM/DMA/SCHED） | 已入 endpoint 指定队列 | 已入 GEMM/DMA 队列；地址 4-byte 对齐 | 同左 |
| 输入与触发 | 该端点的执行点执行 | 在 endpoint 实际派发点执行 | 本队列执行点执行，间隔由 SCHED `0x02+2q` 给出（复位默认 8 周期） | 本队列执行点执行 |
| 处理语义 | `inst[25]=1` 置位，`=0` 清除，作用于 `aux[4:0]` 组与 `rs1` mask | 记录 `rs1` 作为 tracing tag | 发起 32-bit 读，与 `rs2` 比较，相等即完成，否则按间隔重试 | `aux[1:0]` 为 ADD/CLR/SET/SWAP；通过平台原子事务实现 |
| 输出与完成 | 更新 event；不产生 CPU 可见事件 | 在派发口消费当拍吐出 `QueenTraceRecord{swTag=rs1, hwTag=0}`；下游记录流未定 | 比较成功时消费该命令并放行后续；**不产生 CPU 可见完成通知** | 发出即消费该命令；V2 不返回旧值，不产生 CPU 可见完成通知 |
| 边界情形 | 与硬件置位同拍冲突时逐位置位优先 | `endpoint=SCHED` 由 SCHED 控制器消费 | **只阻塞本队列队头**，另一条队列与 SCHED 通路照常执行；失配后等满 `POLL_INTERVAL` 才重读；`POLL_TIMEOUT`（SCHED `0x03+2q`，复位 0=禁用）到期则中止本命令并放行本队列，但在途 READ 未回时不得提前放行 | 最多 `memInflightDepth` 笔在途（两条队列共用）；不支持一致原子的区间只能用于 non-cacheable 独占地址 |
| 异常关联 | 10.1 | 10.1 | 未对齐不发请求，报 kind=3/code=1；总线错误 kind=3/code=0；超时 kind=3/code=2，**endpoint 为发起该命令的端点**；是否 flush 由软件决定 | 同左（无超时） |

`QCTRL FLUSH`（cmd=10，endpoint 固定 SCHED，aux/flag 为 0）与写 SCHED `0x01 RECOVER`、CPU `flushReq` 端口共用同一条恢复流程，见 5.9。

`SIGNAL_EVENT` 和 `SIGNAL_TIMELINE` 是软件侧更新源。GEMM/DMA 的完成还可以作为硬件更新源（QN-F029）写同一套 event/timeline。软件源能置位、清除、赋值和自增；硬件源只能置位 event 和自增 timeline。两条路径的提交与可见性规则相同。

### 5.8 同步资源与 fault

| 契约项 | QN-F023 | QN-F025 | QN-F029 | QN-F036 |
|---|---|---|---|---|
| 前置条件 | 复位完成 | 复位完成 | 设备在 `start` 当拍采样 `HW_SIGNAL_TARGET/MASK`，并随该次工作的 completion 回传 | 事件区 APB4 从口 `eventApb` 已接入 |
| 输入与触发 | 硬件源：GEMM/DMA/VPU 三端点 completion 的 `hwSignal`；软件源：GEMM/DMA 的 `QueenEndpointSync` 与 `QueenSchedCtrl` 各一路 `QueenSyncWrite`，同拍最多三路；远端源：`QueenEventSlave` 每拍至多一条写 1 置位；GEMM/DMA 控制器内部查询，VPU 通过 `vpuSyncQuery` 查询（未实现） | 设备 completion 的 `error/code`（含 VPU）、设备与两端点执行点与 SCHED 的 `wrErr`、polling/atomic 内存错误、QRD 读错误、timeline 显式回退与赋值冲突、两条指令队列的访存总线错误与配置非法 | Queen 直接接收该 RUN 的 completion（不经 adapter）及其回传目标 | access 相位对 `0x40..0x5F` 的写访问 |
| 处理语义 | 32 组 32-bit event、8 个 32-bit timeline；查询只读；更新在时钟沿提交，下一周期各端可见。event：`(cur & ~swClr) | hwSet | swSet | remoteSet`（逐位置位优先，三路软件源按位或）；timeline：软件赋值优先，否则 `cur + hwInc + swInc`（三路软件自增按次累加） | 只保留最新一条 fault 的 `{kind, endpoint, code}`，拉高 level `faultIrq`/`irq` 直到软件写 SCHED `0x00` | 按 completion 回传的采样 target 置位 event 的 group/mask，或自增 timeline；不经过 SCHED 暂存 | `PWDATA` 按位写 1 置位、`PSTRB` 未覆盖字节按 0 处理；`PREADY` 恒 1；只能置位，不能清除 |
| 输出与完成 | `events/timelines` 只读视图，软件经 SCHED `QRD` 读取；`vpuSyncValue` 与查询同周期对齐（未实现） | level 中断保持到软件清除或 reset | 时钟沿提交，下一周期各端点可见 | access 相位 `PSLVERR`：读访问与窗口外写访问为 1，窗口内写为 0 |
| 边界情形 | signal 与 query 同周期时以提交后状态为准；软件赋值与硬件自增同拍时赋值优先（软件协议禁止混用）；显式回退、或同拍多路显式赋值同一条 timeline 时抑制该次赋值（同拍硬件自增照常累加） | 同拍多源按 `completion(GEMM) > completion(DMA) > completion(VPU) > wrErr(GEMM 端点) > wrErr(DMA 端点) > wrErr(GEMM 循环块) > wrErr(DMA 循环块) > wrErr(SCHED) > loopErr(GEMM) > loopErr(DMA) > 内存错误(GEMM) > 内存错误(DMA) > QRD 读错误 > 回退 > 队列总线错误(GEMM) > 队列总线错误(DMA) > 队列配置非法(GEMM) > 队列配置非法(DMA)` 取一条；同拍新错误优先于清除；不带 pc 归因。队列 `cfgErr` 是电平，只在其**上升沿**报一次，否则软件无法清除 | 三端点同拍各一条 completion 时 event 按位或、timeline 按源数累加，三条都不丢；`enable=0` 或 `mask=0` 为空操作；旧 context 的 completion 不得更新资源 | 远端置位与软件清零同拍逐位置位优先，与硬件/软件置位同拍按位或；flush 仍清零；本地 `QRD` 读通路不变 |
| 异常关联 | 10.1 | 10.1、10.2 | 10.1、10.2 | 10.1 |

fault 寄存器访问必须独立于 SCHED 暂存的推进：SCHED 通路不参与任何条件等待，fault 逻辑也不得被任何端点的等待门控。

**V2 已删除完成通知机制**（QN-F024 标记已移除）：没有 notify 位、没有 notifyPulse、没有四来源 COUNT/ACK/PENDING/ENABLE。CPU 感知单引擎完成靠设备自己的中断块，跨引擎条件靠 event/timeline。`POLL_EQ/ATOMIC_RMW` 已裁定为**无 CPU 可见完成通知**：前者只阻塞本队列队头、后者发出即放行，效果只体现为后续指令顺序与内存副作用。

### 5.9 内存主接口、flush 与状态

| 契约项 | QN-F026 | QN-F027 | QN-F028 |
|---|---|---|---|
| 前置条件 | 存在 polling/atomic 命令 | 三个触发源之一：SCHED `0x01 RECOVER` 写 / `QCTRL FLUSH` / CPU `flushReq` | 复位释放 |
| 输入与触发 | GEMM/DMA 的 `QueenEndpointSync` 执行到命令 | `QueenFlushCtrl` 状态机 | 连续评估 |
| 处理语义 | `QueenMemMaster` 是 AXI4 主口前端，允许 `memInflightDepth`（默认 8）笔在途（每槽同时最多一笔总线事务）；全部单拍 32 位窄访问（`len=0`/`size=2`，`strb` 只置位目标 lane）；读与内部读-改-写固定 ID 0，`extAtomic=true` 时原子事务用唯一 ID=槽号+1；响应按 ID 归槽、**退休按请求序**，READ 结果送发起端点的 `POLL_EQ` 比较器、ATOMIC 只看 error；同地址后发者等前笔完成；一笔写只要 AW/W 有一通道已握手就先把另一通道发完；地址必须 4-byte 对齐。**GEMM 与 DMA 两个执行点经 `RRArbiter` 共用这一个 `QueenMemMaster`**，每笔请求发出时在 `pollOwner` 在途 FIFO 记下发起端点，`rdData`/`err` 按它路由回去。**它与两条内存队列共用顶层一个 `memAxi`**：`QueenMemArbiter` 做两级仲裁，poll/atomic（`QueenMemMaster`）严格优先，两条队列之间 AW/AR 各自轮询；队列写与取指共用固定 ID `queueAxiId = memInflightDepth + 1`，与原子 ID 段（`1..memInflightDepth`）和 ID 0 都不重叠，响应按 ID 分流后靠发出序 FIFO 路由回原队列 | 两侧四相 req/ack（req↑ → ack↑ → req↓ → ack↓）：先与两设备握手，再等内部与设备全排空，再静默 `flushQuietCycles`（默认 8）拍无扰动，然后清 event/timeline/fault/openGroup，最后回 CPU ack。**`flushReq` 是 sys 级广播，整个 req 有效期间 Queen 都停在 flush 态**；静默窗内任何新指令 fire、迟到 completion 或总线响应都重新计数。flush 期间前端接受并丢弃、在途 QRD 回 `0xdeadbeef`、DSA 队列全丢、内存队列指针清零且未发出的项丢弃（在途响应按计数吞掉；已握手过 AW 或 W 的那一笔必须把突发发完，否则从口会一直等 `WLAST`）、迟到 completion 丢弃、polling 中止；内存事务不可撤销：停发命令、未发出的条目直接退休并抑制 `rdData`/`err`，已发出的事务等响应回来后照常收下 | `QueenTop.idle` = decoder idle（两条内存队列 `idle` + SCHED 空 + 无 pending）&& 两端点同步执行点 idle && SCHED 控制器 idle && 两端点控制器 idle && 两 adapter idle（`!active && deviceIdle`）&& 在途读表空（含三响应 FIFO）&& 内存主接口空 && flush 控制器空闲 |
| 输出与完成 | AXI4 主口 `memAxi`（AR/R/AW/W/B），三个主口共用；`r.ready`/`b.ready` 恒 1 | CPU 侧 `flushAck`；设备侧 `gemmFlushReq/ACK`、`dmaFlushReq/ACK` | `idle` 输出 |
| 边界情形 | 未对齐不发请求，直接报 fault 并消费该命令；`POLL_EQ` 失配后等满本队列的 `POLL_INTERVAL` 才重读；`POLL_TIMEOUT` 到期中止本命令并放行本队列，但在途 READ 未回时须等它回来（`rdData` 按请求序在退休时给出，提前放行会被下一条 `POLL_EQ` 的比较器误用）；**每个执行点的 `POLL_EQ` 停等期间至多一笔 READ 在途，且它在途时本执行点不再发任何事务**；`extAtomic=false` 时读-改-写不是原子的，软件须保证目标地址期间不被其它主机并发写；**poll/atomic 严格优先于队列流量且无硬件保底**（D-21），`POLL_INTERVAL` 下限由软件保证，见 `queenISA.md` | 内部触发没有 sys req 可等，`flushAck` 只有一拍；`POLL_INTERVAL`/`POLL_TIMEOUT` 是软件配置旋钮，不随 flush 复位；排空条件在静默窗内失效则退回排空态；**软件义务**：flush 期间可继续发指令（接受并丢弃），但持续发射会让静默窗永不满足 | 任一条件不满足即 `idle=0`；SCHED 不提供可读的 idle 寄存器 |
| 异常关联 | 10.1（kind=3：code 0=总线错误、1=地址未对齐、2=POLL_EQ 超时，endpoint 为发起端点；kind=5：code 0=队列访存总线错误、1=队列配置非法） | 10.2 | 无 |

`inst.fire` 是不可撤销边界：已 fire 的指令只能由显式 flush/reset 终止，普通 CPU 流水线 flush 不得撤销。V2 不支持投机接收；若将来引入，必须在 issue payload 中增加 epoch/kill token，并重新定义所有副作用提交点。

## 6. 接口规范

方向以 Queen 为参照。6.1 为当前已实现的端口，6.2 为目标顶层端口清单（VPU 同步查询仍未实现，其余已落地）。

### 6.1 已实现端口（`QueenDsaDecoder` / `QueenDsaAdapter` / `QueenTop`）

| 接口/信号 | 方向 | 宽度或类型 | 时钟域 | 含义与有效条件 |
|---|---|---|---|---|
| `inst(i)` | 输入 | `Decoupled(QueenIssue{pc, inst})`，i=0..L-1 | 单时钟 | 第 i 条 lane 的 PC 与指令字；`fire` 时 Queen 锁存 `inst`，次拍要求 `rs`；`pc` 供 trap 关联 |
| `regRead(2i)` / `regRead(2i+1)` | 输入 | `Valid(UInt(xlen.W))` | 单时钟 | 第 i 条 lane 的 rs1/rs2，交织单向量；仅在对应 lane 上拍 fire 时被采样，无 ready，不可暂停 |
| `gemm` | 输出 | `Decoupled(Vec(L, Valid(QueenDsaCommand)))` | 单时钟 | GEMM 端点的整包；每 lane 为 `{inst, rs1, rs2}` |
| `dma` | 输出 | 同上 | 单时钟 | DMA 端点 |
| `scheduler` | 输出 | 同上 | 单时钟 | SCHED 端点；1 级暂存出口，交给 `QueenSchedCtrl` |
| `idle`（decoder） | 输出 | `Bool` | 单时钟 | 两条内存队列 `idle`、SCHED 暂存空、无 pending lane |
| `trap` | 输出 | `Valid(QueenTrap{pc, inst, cause})` | 单时钟 | 同步非法指令，与非法 `inst` 同周期组合产生；无 ready，CPU 必须无条件采样；每周期至多一条 |
| `qrdUsed` | 输入 | `UInt(log2Ceil(qrdDepth+1).W)` | 单时钟 | 在途读表当前占用（不含本拍分配），来自 `QueenQrdTracker` |
| `qrdAlloc(i)` | 输出 | `Valid(QueenQrdEntry{pc, rdIndex, source, dummy})` | 单时钟 | 第 i 条 lane 本拍 fire 且为 QRD 时有效；按 lane 序压入在途表 |
| `flushing` | 输入 | `Bool` | 单时钟 | 来自 `QueenFlushCtrl` 的 flush 电平；期间接受并丢弃、清队列指针 |
| `qBase(0..1)` / `qCap(0..1)` | 输入 | `Vec(2, UInt(xlen.W))` / `Vec(2, UInt(log2Ceil(cmdRingDepth+1).W))` | 单时钟 | 两条内存队列的基址与容量，来自 `QueenSchedCtrl` 的 `0x70..0x73` |
| `qWptr(0..1)` / `qRptr(0..1)` | 输出 | `Vec(2, UInt(log2Ceil(cmdRingDepth).W))` | 单时钟 | 已提交写指针与读指针（包序号），送 `QueenSchedCtrl` 的 `0x74..0x77` |
| `qState(0..1)` | 输出 | `Vec(2, UInt(cfg.qStateWidth.W))` | 单时钟 | `{rdOutstanding, wrOutstanding, empty}`，送 `QueenSchedCtrl` 的 `0x78` |
| `qPackTimeout` | 输入 | `UInt(8.W)` | 单时钟 | 打包超时（cycle，两条队列共用），来自 `QueenSchedCtrl` 的 `0x79`；0 = 不等待 |
| `qBusErr(0..1)` / `qCfgErr(0..1)` | 输出 | `Vec(2, Bool())` | 单时钟 | 队列访存总线错误 / 配置非法（电平，顶层取上升沿报 fault kind=5） |
| `gemmAxi` / `dmaAxi` | 输出 | `master(Axi4(cfg.memAxiConfig))` | 单时钟 | 两条内存队列各自的 AXI4 从口视角端口，接 `QueenMemArbiter` 的 master 1/2；固定 ID `queueAxiId` |

`QueenTop` 已实现端口：把 decoder 的 CPU 侧端口原样外露，两端点出口经端点控制器与 adapter 换成 native beat，SCHED 暂存出口由 `QueenSchedCtrl` 内部消费、不再外露。

| 接口/信号 | 方向 | 宽度或类型 | 时钟域 | 含义与有效条件 |
|---|---|---|---|---|
| `inst` / `rs1` / `rs2` / `trap` | 输入/输出 | 同 decoder | 单时钟 | 原样透传 |
| `asyncRd` | 输出 | `Decoupled(QueenAsyncRd{addr, data})` | 单时钟 | 表头 QRD 的 GPR 写回；`rd=x0` 时不产生，读错误时产生且 `data=0xdeadbeef`；`valid && !ready` 期间保持 |
| `gemm` / `dma` | 输出 | `Decoupled(Vec(nativeWidth, Valid(QueenNativeCmd)))` | 单时钟 | 两端点的并行 native beat |
| `gemmResp` / `dmaResp` | 输入 | `Flipped(Decoupled(QueenDsaRegResp{data, err}))` | 单时钟 | 设备读响应；Queen 侧 `ready` 恒 1（准入已预留槽），设备必须按请求序返回 |
| `gemmCompletion` / `dmaCompletion` | 输入 | `Flipped(Valid(QueenDsaCompletion{swTag, hwTag, error, code, hwSignal}))` | 单时钟 | 设备完成回传，Queen 无条件接收；每端点每拍至多一条，GEMM/DMA/VPU 可同拍各一条 |
| `gemmWrErr` / `dmaWrErr` | 输入 | `Vec(nativeWidth, Bool())` | 单时钟 | 设备写错误 per-lane pulse，按端点 OR 归约后锁存为 fault(kind=1) |
| `gemmDeviceIdle` / `dmaDeviceIdle` | 输入 | `Bool` | 单时钟 | 设备强 idle，定义见 5.6 |
| `memAxi` | 输出 | `master(Axi4(cfg.memAxiConfig))` | 单时钟 | 顶层唯一的系统内存 AXI4 主口：`QueenMemMaster`（poll/atomic）+ 两条内存队列三主口经 `QueenMemArbiter` 仲裁；`memDataBits` 默认 256；读与内部读-改-写 ID 0、原子事务唯一 ID=槽号+1、队列流量固定 ID `queueAxiId`；`extAtomic=true` 时带 `aw.atop`；`r.ready`/`b.ready` 恒 1 |
| `eventApb` | 输入 | `slave(Apb4(Apb4Config(addressWidth=32, dataWidth=32, useSlaveError=true)))` | 单时钟 | 事件区 APB4 从口（QN-F036）：只解码 `0x40..0x5F` 写 1 置位，`PREADY` 恒 1；读访问与窗口外写访问无副作用并回 `PSLVERR` |
| `flushReq` / `flushAck` | 输入/输出 | `Bool` / `Bool` | 单时钟 | CPU 侧四相恢复握手：req↑ → ack↑ → req↓ → ack↓ |
| `gemmFlushReq` / `dmaFlushReq` | 输出 | `Bool` | 单时钟 | Queen 向设备发起的四相 flush 请求 |
| `gemmFlushAck` / `dmaFlushAck` | 输入 | `Bool` | 单时钟 | 设备四相 flush 应答；两路都走完才进入排空 |
| `idle` | 输出 | `Bool` | 单时钟 | 多层强 idle 之与：decoder（含两条内存队列）&& 两端点同步执行点 && SCHED 控制器 && 两端点控制器 && 两 adapter（含 deviceIdle）&& 在途读表（含响应 FIFO）&& 内存主接口 && flush 控制器 |
| `events` / `timelines` | 输出 | `Vec(32, UInt(32.W))` / `Vec(8, UInt(32.W))` | 单时钟 | 同步资源只读视图，时钟沿提交后次拍可见 |
| `faultValid` / `faultKind` / `faultEndpoint` / `faultCode` | 输出 | `Bool` / `UInt(faultKindWidth.W)` / `UInt(2.W)` / `UInt(faultCodeWidth.W)` | 单时钟 | 最新一条故障记录；kind 0=设备执行错误/1=写非法地址/2=timeline 回退/3=内存错误/4=QRD 读错误/5=指令队列（code 0=队列访存总线错误、1=队列配置非法）/6=循环控制器（code 见 8.3.2）；endpoint GEMM=0、DMA=1、VPU=2、SCHED=3 |
| `faultIrq` / `irq` | 输出 | `Bool` | 单时钟 | level，均等于 `faultValid`（V2 无通知中断） |

顶层**没有 `faultClear` 端口**：清除故障的唯一通路是软件写 SCHED `0x00`（见 8.3），由 `QueenSchedCtrl.faultClear` 内部 pulse 驱动。

`QueenDsaAdapter`（每端点一个）已实现端口：

| 接口/信号 | 方向 | 宽度或类型 | 时钟域 | 含义与有效条件 |
|---|---|---|---|---|
| `in` | 输入 | `Flipped(Decoupled(Vec(L, Valid(QueenDsaCommand))))` | 单时钟 | 端点出口整包；整包全部 beat 发完后才 ready |
| `out` | 输出 | `Decoupled(Vec(nativeWidth, Valid(QueenNativeCmd)))` | 单时钟 | 一个 beat：纯写至多 `nativeWidth` 条，或单条 `QCTRL`/`QRD`；`valid` 不依赖 `ready`，`valid && !ready` 期间 payload 与各 lane `Valid` 保持 |
| `deviceIdle` | 输入 | `Bool` | 单时钟 | 设备强 idle，原样参与本级 idle 合成 |
| `idle` | 输出 | `Bool` | 单时钟 | `!active && deviceIdle`，即整包已发完且设备空闲 |

`QueenEndpointCtrl`（每端点一个）已实现端口：`in/out`（整包 `Decoupled`）、`events/timelines` 只读输入、`backendIdle`（接 `adapter.idle`）、`idle`。转发切片按原序压缩到 lane 0 起，切片含 `QWR/QRD/RUN`；beat 切分由 adapter 负责。

`QueenSchedCtrl` 已实现端口：`in`（SCHED 暂存整包）、`sw`（`Output(QueenSyncWrite)`，每拍至多一条）、`resp`（`Decoupled(QueenDsaRegResp)`，QRD 读响应）、`wrErr`（`Vec(L, Bool())`，非法写地址 per-lane pulse）、`faultClear`（`Bool`，写 `0x00` 当拍 pulse）、`flushTrig`（`Bool`，写 `0x01` 或执行 `FLUSH` 当拍 pulse）、`trace`（`Valid(QueenTraceRecord)`）、`qBase`/`qCap`（`Vec(2, ...)`，队列配置寄存器输出）、`qWptr`/`qRptr`/`qState`（`Vec(2, ...)`，队列观测寄存器输入）、`events/timelines/faultValid/faultKind/faultEndpoint/faultCode` 只读输入、`flushing`、`idle`（本模块空闲，取 `!active`）。`memReq`/`rdData`/`memUsed`/`addrErr`/`timeout` 已随 `POLL_EQ`/`ATOMIC_RMW` 的执行点搬迁而删除。

`QueenEndpointSync`（GEMM/DMA 各一个）已实现端口：`in`/`out`（整包 `Decoupled`）、`sw`（`Output(QueenSyncWrite)`）、`devPending`（`Bool`，本队列已转发给设备但尚未应答的 QRD 笔数是否为 0；循环控制器靠它划定响应归属的时间分界）、`pollInterval`/`pollTimeout`（`UInt(32.W)`，来自 SCHED `0x02+2q`/`0x03+2q`，本级只读不存）、`devResp`（`Flipped(Decoupled(QueenDsaRegResp))`，设备读响应，直通转发）、`resp`（`Decoupled(QueenDsaRegResp)`，接 `QueenQrdTracker` 对应端点的响应 FIFO）、`memReq`（`Decoupled(QueenMemReq)`，经 `RRArbiter` 进 `QueenMemMaster`）、`rdData`（`Flipped(Valid(UInt(32.W)))`，按 `pollOwner` 路由回来）、`memUsed`、`addrErr`、`timeout`、`flushing`、`idle`。

`QueenLoopReplay`（GEMM/DMA 各一个）已实现端口：`in`/`out`（整包 `Decoupled`）、`syncResp`（`Flipped(Decoupled(QueenDsaRegResp))`，执行态期间归循环的设备读应答）、`resp`（`Decoupled(QueenDsaRegResp)`，循环块本地读应答，接 `QueenQrdTracker` 对应端点的响应通路）、`devPending`（`Bool`，来自本队列 `QueenEndpointSync`）、`abort`（`Bool`，来自 SCHED `0x7D`）、`wrErr`（`Bool`，越块或保留段写的 pulse）、`loopErr`/`loopErrCode`（`Bool`/`UInt(3.W)`，fault kind=6 源）、`active`/`state`/`iterLeft`（给 SCHED `0x7A..0x7C` 的观测输出）、`flushing`、`idle`。

`QueenCmdQueueMem`（GEMM/DMA 各一个）已实现端口：`in`（整包 `Flipped(Decoupled)`，写侧收下即应答）、`admit`（`Bool`，给 decoder 的准入判定）、`out`（整包 `Decoupled`，读侧 `presenting` 态给出）、`axi`（`master(Axi4(cfg.memAxiConfig))`）、`base`/`cap`（配置输入）、`flushing`、`wptr`/`rptr`/`wrOutstanding`/`empty`/`busErr`/`cfgErr`、`idle`。

`QueenMemArbiter` 已实现端口：`masters`（`Vec(3, Flipped(Axi4(cfg.memAxiConfig)))`，0=`QueenMemMaster`、1=GEMM 队列、2=DMA 队列）、`out`（`master(Axi4(cfg.memAxiConfig))`，接顶层 `memAxi`）。AW 与 AR 各有一组轮询偏好寄存器；`bOrder`/`rOrder` 两条发出序 FIFO 记录队列命令的归属，B/R 响应按 ID 分流后据此路由回原主口；`rOrder` 只在最后一拍 R 上出队。

`QueenQrdTracker` 已实现端口：`alloc`（`Flipped(Vec(L, Valid(QueenQrdEntry{pc, rdIndex, source, dummy})))`）、`used`、`resp`（`Vec(3, Flipped(Decoupled(QueenDsaRegResp)))`，ready 恒 1）、`asyncRd`、`rdError`（`Valid(UInt(2.W))`，来源编码）、`markDummy`（flush 入口拍把全部 entry 标为 dummy）、`flushing`（丢弃旧响应并排空 FIFO）、`idle`。

`QueenMemMaster` 已实现端口：`req`（来自两个 `QueenEndpointSync` 的 `RRArbiter`）、`axi`（`master(Axi4(cfg.memAxiConfig))`，系统内存）、`rdData`（只送 READ 结果，按 `pollOwner` 路由回发起端点）、`err`、`drop`（flush 期间停发命令、把未发出的条目直接退休并抑制 stale 结果/错误）、`used`、`idle`。

`QueenFlushCtrl` 已实现端口：`trig`（内部 pulse）、`cpuReq`/`cpuAck`、`devReq`（`Vec(2, Bool())`）/`devAck`、`drained`、`disturb`（静默窗扰动：任何指令 fire、迟到 completion、总线响应）、`flushing`（电平，整个 req 有效期间为 1）、`start`（入口拍 pulse）、`clearState`（静默窗满足拍 pulse）、`idle`。构造参数 `quietCycles` 取自 `cfg.flushQuietCycles`。

`QueenSyncState` 已实现端口：`completion`（`Input(Vec(3, Valid(QueenDsaCompletion)))`，GEMM/DMA/VPU 各一路）、`sw`（`Input(Vec(3, QueenSyncWrite))`，0=GEMM、1=DMA、2=SCHED 的软件 SIGNAL 源，同拍最多三路）、`remote`（`Input(Valid(QueenSyncRemote{group, mask}))`，事件区总线从口的置位源，每拍至多一条）、`events/timelines` 只读输出、`timelineErr`/`timelineErrId`（显式回退或同拍多路赋值冲突，`timelineErrId` 无错误时恒为 0）、`clear`（flush 清状态拍清零）。只消费 `hwSignal`、三路软件写与远端写，trace 字段与 `error/code` 不进本模块。

`QueenEventSlave` 已实现端口：`apb`（`slave(Apb4(Apb4Config(addressWidth=32, dataWidth=32, useSlaveError=true)))`）、`set`（`Output(Valid(QueenSyncRemote))`，access 相位写事件区时有效）。

### 6.2 目标顶层端口清单

`QueenTop` 已实现下表除 VPU 同步查询外的全部端口。SCHED 暂存出口已内部消费，不再外露；`faultClear` 与 `qrdRetire` 端口已删除。

| 接口/信号 | 方向 | 宽度或类型 | 时钟域 | 含义与有效条件 |
|---|---|---|---|---|
| `inst` | 输入 | `Vec(L, Flipped(Decoupled(QueenIssue)))`，`QueenIssue{pc, inst}` | 单时钟 | 已实现：指令字之外携带 `pc`，供 trap 与 fault 关联 |
| `regRead` | 输入 | `Vec(2L, Flipped(Valid(xlen)))` | 单时钟 | 交织单向量，与 `RvvCore` 的 `reg_read_*[2N]` 同形：lane i 的 `rs1` 接 `regRead(2i)`，`rs2` 接 `regRead(2i+1)` |
| `asyncRd` | 输出 | `Decoupled(QueenAsyncRd{addr, data})` | 单时钟 | 已实现：表头 QRD 结果（读错误时 `data=0xdeadbeef`）；`valid && !ready` 期间保持 |
| `trap` | 输出 | `Valid(QueenTrap{pc, inst, cause})` | 单时钟 | 已实现：同步非法指令；无 ready，CPU 必须无条件采样 |
| `irq` | 输出 | `Bool` | 单时钟 | 已实现：等于 `faultIrq`，level-sensitive |
| `idle` | 输出 | `Bool` | 单时钟 | 已实现（多层合成，含在途读表、内存主接口与 flush 控制器），完整定义见 5.9 |
| `gemm` / `dma` | 输出 | `Decoupled(Vec(nativeWidth, Valid(QueenNativeCmd)))` | 单时钟 | 已实现：adapter 生成的并行 beat，`valid && !ready` 期间保持 |
| `gemm.ready` / `dma.ready` | 输入 | `Bool` | 单时钟 | 已实现：设备单一 ready，纯写恒 1，`RUN` beat 按 credit，`QRD` beat 按设备读处理能力 |
| `gemmResp` / `dmaResp` | 输入 | `Flipped(Decoupled(QueenDsaRegResp{data, err}))` | 单时钟 | 已实现：设备读响应，Queen `ready` 恒 1；同端点必须按请求序返回 |
| `gemmCompletion` / `dmaCompletion` | 输入 | `Flipped(Valid(QueenDsaCompletion{swTag, hwTag, error, code, hwSignal}))` | 单时钟 | 已实现：完成与错误回传，Queen 无条件接收；`hwSignal` 与 `swTag` 为设备在 `start` 当拍采样的值 |
| `gemmDeviceIdle` / `dmaDeviceIdle` | 输入 | `Bool` | 单时钟 | 已实现：设备强 idle |
| `events` / `timelines` | 输出 | `Vec(32, UInt(32.W))` / `Vec(8, UInt(32.W))` | 单时钟 | 已实现：同步资源只读视图 |
| `faultValid` / `faultKind` / `faultEndpoint` / `faultCode` / `faultIrq` / `irq` | 输出 | `Bool` / `UInt(faultKindWidth.W)` / `UInt(2.W)` / `UInt(faultCodeWidth.W)` / `Bool` / `Bool` | 单时钟 | 已实现：最新一条故障（含 kind）与 level 中断；清除走软件写 SCHED `0x00` |
| `gemmWrErr` / `dmaWrErr` | 输入 | `Vec(nativeWidth, Bool())` | 单时钟 | 已实现：设备写错误 pulse，锁存为 fault(kind=1) |
| `flushReq` / `flushAck` | 输入/输出 | `Bool` / `Bool` | 单时钟 | 已实现：CPU 侧四相恢复握手，见 5.9 |
| `gemmFlushReq` / `gemmFlushAck` / `dmaFlushReq` / `dmaFlushAck` | 输出/输入 | `Bool` | 单时钟 | 已实现：设备侧四相 flush 握手，见 5.9 |
| `vpuSyncQuery` / `vpuSyncValue` | 输入/输出 | `Flipped(Valid(QueenSyncQuery))` / `QueenSyncValue` | 单时钟 | 未实现：组合只读查询，值必须与 query 对齐 |
| `vpuCompletion` | 输入 | `Flipped(Valid(QueenDsaCompletion))` | 单时钟 | 已实现：VPU 唯一的 Queen 通路，与 GEMM/DMA 同权进 sync 与 fault（endpoint=2）；flush 期间丢弃 |
| `gemmTrace` / `dmaTrace` / `schedTrace` | 输出 | `Valid(QueenTraceRecord{swTag, hwTag})` | 单时钟 | 已实现：`TRACE_TAG` 在派发口消费当拍吐出，`hwTag` 恒 0；三端口独立无 ready |
| `memAxi` | 输出 | `master(Axi4(cfg.memAxiConfig))` | 单时钟 | 已实现：顶层唯一系统内存 AXI4 主口，poll/atomic 与两条指令队列共用；`memInflightDepth` 笔 poll/atomic 在途 + 两条队列各至多 2 笔在途写、1 笔在途读；响应按 ID 分流，队列流量靠发出序 FIFO 路由 |
| `eventApb` | 输入 | `slave(Apb4(Apb4Config(addressWidth=32, dataWidth=32, useSlaveError=true)))` | 单时钟 | 已实现：事件区 APB4 从口（QN-F036），只解码 `0x40..0x5F` 写 1 置位；读访问与窗口外写访问回 `PSLVERR` 且无副作用 |

### 6.3 协议与握手

- `Decoupled` 接口统一遵循“`valid && !ready` 期间 payload 不变，`fire` 表示接收方接受”。
- `inst` 与 `rs` 不构成同一条握手：`inst` 有 ready，`rs` 没有。Queen 侧必须把两者在时间上绑定，CPU 侧必须保证已 fire 指令的源操作数在次一周期返回。
- 整包出口一次 fire 传输全部 lane；消费方不得只取其中一部分再重新握手。
- `trap`、`irq`、`idle` 为电平/单周期无握手输出，CPU 必须无条件可采样。
- `completion` 只有 `valid`：Queen 无条件接收，设备不得等待 ready，也不得重复回传同一条完成。每端点每拍至多一条，GEMM/DMA/VPU 同拍各一条时 Queen 必须全部吸收。

### 6.4 接口依赖与互斥

- 三个出口都是 4-lane 包格式，各出口独立握手；GEMM/DMA 各持私有内存队列容量，SCHED 容量独立。
- 只有 `asyncRd` 一条结果通路：`rd≠x0` 时 fire 并出队（读错误写回 `0xdeadbeef`）；`rd=x0` 时不 fire，Queen 内部直接出队。`trap` 只报前端非法（cause 1..8）；读错误是异步错误，走 fault kind=4 + `faultIrq`。
- Queen 侧 `gemmResp.ready`/`dmaResp.ready` 恒 1：准入已为每条在途 QRD 预留响应槽，设备不得被读响应反压。
- VPU 同步查询必须组合返回，不能引入会与 `WAIT` 形成循环等待的握手回路。
- 指令队列与 polling/atomic **共用**顶层一个 `memAxi`：poll/atomic 严格优先、两条队列之间轮询，队列不得反过来饿死 poll/atomic；`POLL_INTERVAL` 下限由软件保证（见 `queenISA.md`）。GEMM 与 DMA 两个端点执行点之间对 `QueenMemMaster` 轮询，互不饿死。
- 设备侧**不得使用** 10 位寄存器地址的 `0x300..0x3FF` 段：该段由 Queen 的两条端点队列拦截并自行应答（8.3.2），GEMM/DMA 的 `QWR1`/`QRD` 指向该段时不会到达设备。

## 7. 数据表示规范

### 7.1 类型、位宽与单位

| 数据项 | 位宽/类型 | 符号与编码 | 单位或数值域 |
|---|---|---|---|
| `inst` | 32 bit 无符号 | `custom-0`，opcode `7'b0001011` | 指令字 |
| `endpoint` | 2 bit | 00 GEMM / 01 DMA / 10 VPU / 11 SCHED | 枚举 |
| `xlen` | 32 bit | 无符号标量 | 源操作数与寄存器数据 |
| `pc` | `pcWidth`（默认 32） | 无符号 | 字节地址 |
| lane index | `log2Ceil(L)`（默认 2） | 无符号 | 0..3；小者为程序序在前 |
| event group | 5 bit | 无符号 | 0..31 |
| timeline id | 3 bit | 无符号 | 0..7 |
| timeline 计数 | 32 bit | 无符号回绕 | 模 `2^32` 递增，比较用 signed 距离 |
| fault kind | 3 bit（`faultKindWidth`） | 0=设备执行错误 / 1=配置写非法地址 / 2=timeline 回退 / 3=内存错误 / 4=QRD 读错误 / 5=指令队列 / 6=循环控制器 | 枚举 |
| fault endpoint | 2 bit | 0=GEMM / 1=DMA / 2=VPU / 3=SCHED | 枚举 |

### 7.2 编码与打包

指令字段布局以 `queenISA.md` 为准，本文不重复。Queen 侧只使用 `inst[31:30]` 做路由，其余字段原样透传给下游执行层与命令解码。已实现的出口包按 lane 位置打包，无效 lane 的 `inst`、`rs1`、`rs2` 全部填 0，因此空 lane 的 `inst[31:30]=2'b00`，消费方必须先用 `Valid` 过滤，不能只看 payload。

`2'b10` 是 VPU，由 Scalar Core decoder 直发 VPU 前端；送到 Queen 一律在前端报 trap cause 4，因为 Queen 没有 VPU 队列，见 14.1。

### 7.3 存储布局与地址约定

polling/atomic 使用 32-bit、4-byte 对齐的物理地址（`QueenMemReq.address` 宽 `xlen`）；`ATOMIC_RMW` 只能用于平台保证原子性且由 Scheduler 独占的地址区间。物理地址空间归属与总线错误编码由平台定义；polling 超时阈值是 SCHED 侧每队列一份的运行期寄存器 `0x03+2q POLL_TIMEOUT`（复位 0=禁用，8.3.1），不是平台常量。

## 8. 配置与寄存器规范

### 8.1 编译期参数

| 参数 | 默认值 | 合法范围/依赖 | 影响 |
|---|---|---|---|
| `instructionLanes` | 4 | `>= 1`（elaboration `require`） | 每包 lane 数、出口向量宽度、次拍 `rs` 端口数 |
| `nativeLanes` | 0 | `>= 0` 且派生 `nativeWidth` 落在 `1..instructionLanes`（`require`） | 原生配置命令出口并行度；0 表示与 `instructionLanes` 对齐 |
| `cmdRingDepth` | 32 | `>= 2`（`require`） | GEMM/DMA **每端点**内存指令队列的**包数**上限（每包 32 字节，默认 1 KB）；软件配的 `Q_CAP_*` 不得超过它。队列本体在系统内存，片上只占槽缓冲、累加器、包缓冲与在途写/读缓冲 |
| `queueReadOutstanding` | 8 | `1..64`（`require`） | 单条队列同时可挂在总线上的读笔数；读侧包缓冲深度与 `QueenMemArbiter.rOrder` 深度随之放大 |
| `queueWriteInflight` | 2 | `1..16`（`require`） | 单条队列同时可挂在总线上的写笔数；只放大 B 响应配对 FIFO 与 `QueenMemArbiter` 的 `bOrder`/`awOrder`，不放大封口后的包缓冲（深度固定 2） |
| `qrdDepth` | 16 | `>= 1` 且 `>= loopParticipants`（`require`） | 系统内 QRD 总数上限（已 accept 未执行 + 执行中 + 已应答未退休），也是每个来源响应 FIFO 的深度；不必是 2 的幂。必须装得下一轮同时挂出的 `loopParticipants` 笔循环读回 |
| `loopParticipants` | 4 | `1..16` 且 `<= qrdDepth`（`require`） | 每条队列循环块里可参与步进的设备寄存器个数 `K`；同时决定 `LOOP_ADDR[k]`/`LOOP_STEP[k]` 的表项数与一轮读回的并发上限。原始槽固定 4 个，不受它影响 |
| `memInflightDepth` | 8 | `>= 1`（`require`） | `QueenMemMaster` 在途表的槽数：同一时刻可接受的 `POLL_EQ`/`ATOMIC_RMW` 请求数上限；每槽同时最多一笔总线事务。派生 `memIdWidth = log2Ceil(memInflightDepth + 2)` 与 `queueAxiId = memInflightDepth + 1` |
| `memDataBits` | 256 | 32/64/128/256/512/1024 之一（`require`） | AXI4 主口数据位宽；同时决定一个 32 字节队列包占几拍（`ceil(32 / (memDataBits/8))`） |
| `extAtomic` | `false` | 布尔 | `true` 时原子指令作为 AXI5 ATOP 事务直接下发（`memAxiConfig.useAtop`），`false` 时 Queen 内部读-改-写 |
| `flushQuietCycles` | 8 | `>= 1`（`require`） | flush 排空后到拉 `flushAck` 之间要求连续无扰动的拍数；任何新指令 fire/迟到 completion/总线响应都重新计数 |
| `trapCauseWidth` | 8 | `>= 4`（`require`） | `trap.cause` 位宽 |
| `faultCodeWidth` | 8 | `>= 1`（`require`） | `fault.code` 位宽；kind=0 时透传设备码，kind=2 时放 timeline ID |
| `faultKindWidth` | 3 | `>= 3`（`require`） | `fault.kind` 位宽；当前定义 kind 0..6，故至少 3 bit |
| `eventGroupCount` | 32 | `== 32`（`require`） | event 组数；`hwSignal.group` 为 5-bit，故固定 |
| `timelineCount` | 8 | `== 8`（`require`） | timeline 数；`hwSignal.timeline` 为 3-bit，故固定 |
| `xlen` | 32 | `== 32`（`require`） | `regRead` 与 `QueenDsaCommand` 字段宽度；数据通路固定 32 位 |
| `pcWidth` | 32 | 无 `require` | `QueenIssue`/`QueenTrap`/`QueenQrdEntry` 的 `pc` 宽度 |

注意容量口径：队列容量按“包”计数，不按“指令条数”计数，一包是 32 字节、最多 5 个槽（80 或 48 bit）。GEMM 与 DMA 各有自己的内存区与 `Q_CAP_*` 包；SCHED 暂存固定 1 个槽，不作为可配置项。最坏批次下 `Q_CAP_*` 至少要 `instructionLanes + 2` 才收得下第一批指令。

### 8.2 运行期配置

运行期配置分两处：SCHED 端点寄存器（8.3.1）与两条 GEMM/DMA 队列各自的 Queen 内部窗口（8.3.2）。

- polling 间隔 `POLL_INTERVAL`（SCHED `0x02+2q`，q=0 GEMM / 1 DMA）：正整数，复位默认 8 周期，写 0 非法（报 `wrErr` 且保持原值）；**不随 flush 复位**，两条队列各持一份。poll 是初始化期静态配置，不该占 DSA 侧地址段，因此放在 SCHED；软件必须在入队含 `POLL_EQ` 的队列命令之前写好，运行期不再调整。
- polling 超时 `POLL_TIMEOUT`（SCHED `0x03+2q`）：一条 `POLL_EQ` 的最大 cycle 数，复位 **0 = 禁用**；到期报 fault 并中止该命令，是否 flush 由软件决定；**不随 flush 复位**。
- 恢复触发 `RECOVER`（`0x01`）：任意值写入即触发一次 flush，与 `QCTRL FLUSH`、CPU `flushReq` 端口等价。该路径在 `QueenSchedCtrl` 就地执行，不经过可能被冻结的普通命令队列。
- 指令队列基址与容量 `Q_BASE_GEMM/DMA`（`0x70`/`0x71`）、`Q_CAP_GEMM/DMA`（`0x72`/`0x73`）：**只能由 `QWR1` 写**。基址必须 32 字节对齐，容量（包数）`1..cmdRingDepth`，且 `base + cap × 32` 不得越过 32 位地址空间，否则 `cfgErr` 置位并报 kind=5/code 1。`Q_CAP_* = 0`（复位值）表示该队列禁用：该端点 lane 的 `ready` 恒 0。配置写走 SCHED 通路，与 GEMM/DMA 队列之间**没有顺序保证**，软件必须在该队列发第一条指令之前完成配置；运行中改配置需自行保证该队列已空。
- 打包超时 `Q_PACK_TIMEOUT`（`0x79`）：**只能由 `QWR1` 写**，8 bit，**两条队列共用**，复位 8，**0 = 不等待**（累加器里有槽就封口）。只影响包密度（进而影响容量占用与取指延迟），不改变指令顺序；配置类寄存器，**不随 flush 复位**。
- 硬件信号目标 `HW_SIGNAL_TARGET[e]`：只对 GEMM/DMA 端点存在，属于该端点的设备配置寄存器。软件在 `RUN` 之前用 `QWR` 写入，设备在完成点应用；运行时改写只影响后续启动的 RUN。

这些配置的更新在时钟沿生效；同一周期内的 signal 与 query 关系见 5.8。

### 8.3 寄存器映射

#### 8.3.1 SCHED 端点寄存器（已实现，QN-F032）

由 `QueenSchedCtrl` 就地实现，软件用 `QWR1 endpoint=SCHED` 写、`QRD endpoint=SCHED` 读。地址沿用 DSA 设备的 10-bit 寄存器地址风格，但**不复用 `QueenDsaRegIf`**：SCHED 没有 `RUN`、没有配置 shadow/live 双组，读的是 Queen 自己的架构状态。

| 地址 | 名称 | 访问属性 | 复位值 | 功能 |
|---|---|---|---|---|
| `0x00` | `FAULT_CLEAR` | WO | 0 | 任意值写入即清 `faultValid`；同拍新错误优先。读回 0 且报 `err` |
| `0x01` | `RECOVER` | WO | 0 | 任意值写入即触发一次 flush（5.9）。读回 0 且报 `err` |
| `0x02` | `POLL_INTERVAL_GEMM` | RW | 8 | GEMM 队列 `POLL_EQ` 失配后的重读间隔（cycle）；**写 0 非法**，报 `wrErr` 且保持原值；不随 flush 复位 |
| `0x03` | `POLL_TIMEOUT_GEMM` | RW | 0 | GEMM 队列一条 `POLL_EQ` 的最大 cycle 数；**0 = 禁用**。到期报 kind=3/code=2（endpoint=GEMM）并中止该命令、放行本队列 |
| `0x04` | `POLL_INTERVAL_DMA` | RW | 8 | 同上，DMA 队列 |
| `0x05` | `POLL_TIMEOUT_DMA` | RW | 0 | 同上，DMA 队列 |
| `0x06..0x3F` | 保留 | — | 0 | 写报 `wrErr`，读报 `err=1` 且 `data=0` |
| `0x40..0x5F` | `EVENT[0..31]` | RO | 0 | `events[addr-0x40]` 的 32-bit 当前值；同一地址窗口另由顶层 APB4 从口 `eventApb` 开放写 1 置位（QN-F036），`QWR` 侧仍只读 |
| `0x60..0x67` | `TIMELINE[0..7]` | RO | 0 | `timelines[addr-0x60]` 的 32-bit 当前值 |
| `0x68` | `FAULT_VALID` | RO | 0 | 最新一条 fault 的有效标志 |
| `0x69` | `FAULT_KIND` | RO | 0 | 3 bit：0=设备执行错误 / 1=写非法地址 / 2=timeline 回退 / 3=内存错误（code 0=总线错误、1=未对齐、2=POLL_EQ 超时）/ 4=QRD 读错误（code 恒 0）/ 5=指令队列（code 0=队列访存总线错误、1=队列配置非法）/ 6=循环控制器（code 见 8.3.2） |
| `0x6A` | `FAULT_ENDPOINT` | RO | 0 | GEMM=0、DMA=1、VPU=2、SCHED=3；kind=5 时 0/1 指 GEMM/DMA 队列、3 指配置类；kind=6 时恒为发起该循环的队列号 |
| `0x6B` | `FAULT_CODE` | RO | 0 | `faultCodeWidth` 位错误码 |
| `0x70` | `Q_BASE_GEMM` | RW | 0 | GEMM 队列基址（字节，32 位；低 5 位必须为 0，即 32 字节对齐） |
| `0x71` | `Q_BASE_DMA` | RW | 0 | 同上 |
| `0x72` | `Q_CAP_GEMM` | RW | 0 | GEMM 队列容量（**包数**，`0..cmdRingDepth`，每包 32 字节）；**0 = 禁用该队列**；最坏批次下至少要 `instructionLanes + 2` |
| `0x73` | `Q_CAP_DMA` | RW | 0 | 同上 |
| `0x74` | `Q_WPTR_GEMM` | RO | 0 | 已提交写指针（包序号，调试用） |
| `0x75` | `Q_WPTR_DMA` | RO | 0 | 同上 |
| `0x76` | `Q_RPTR_GEMM` | RO | 0 | 读指针（包序号，调试用） |
| `0x77` | `Q_RPTR_DMA` | RO | 0 | 同上 |
| `0x78` | `Q_OSTATE` | RO | 0 | GEMM 队列的 `{rdOutstanding, wrOutstanding, empty}`（位宽 `cfg.qStateWidth`，默认 7；bit0 选队列故 `0x78` 恒给 GEMM，DMA 队列的状态被 `0x79` 占住读不到；调试用，正常运行不轮询） |
| `0x79` | `Q_PACK_TIMEOUT` | RW | 8 | 打包超时（cycle，8 bit，两条队列共用）；0 = 不等待；不随 flush 复位 |
| `0x6C..0x6F` | 保留 | — | 0 | 写报 `wrErr`，读报 `err=1` 且 `data=0`（`0x6C` 原为 `IDLE`，已删除） |
| `0x7A` | `LOOP_STATE` | RO | 0 | bit0 GEMM 执行中、bit1 DMA 执行中、bit2 GEMM 已 abort、bit3 DMA 已 abort、bit4 GEMM 读回在途、bit5 DMA 读回在途；写报 `wrErr` |
| `0x7B` | `LOOP_LEFT_GEMM` | RO | 0 | GEMM 队列循环剩余轮数；写报 `wrErr` |
| `0x7C` | `LOOP_LEFT_DMA` | RO | 0 | DMA 队列循环剩余轮数；写报 `wrErr` |
| `0x7D` | `LOOP_ABORT` | WO | 0 | 写 bit0 终止 GEMM 循环、写 bit1 终止 DMA 循环；读回 0 且报 `err` |
| `0x7E..0x3FF` | 保留 | — | 0 | 写报 `wrErr`，读报 `err=1` 且 `data=0` |

四个 fault 字段是**四个独立寄存器**，不打包成一个字：软件按需单读，避免读改写竞争。

`0x70..0x73` 与 `0x79`（队列基址/容量/打包超时）**只接受 `QWR1` 写**：`QWR2` 的 `regBase` 只有 6 位（覆盖 `0x00..0x3F`），够不到该区，用 `QWR2` 指向它会按非法写地址报 `wrErr`；`0x74..0x78` 是只读观测寄存器，写一律报 `wrErr`。`0x02..0x05`（poll 配置）落在 `QWR2` 的 6 位范围内，`0x02/0x03` 与 `0x04/0x05` 各可由一条 `QWR2` 同拍写。

执行纪律：队头连续的 `QWR1/QWR2` 切片**一拍并行执行**（`wrErr` 为 per-lane pulse，`FAULT_CLEAR`/`RECOVER` 按 lane OR 归约）；`QRD`/`SIGNAL_EVENT`/`SIGNAL_TIMELINE`/`TRACE_TAG`/`FLUSH` 各独占一拍。因此 `QWR → SIGNAL → QRD` 天然保序，不需要额外握手。指向 `0x00` 的 `QWR2` 仍会同时触发清除与 `wrErr`，软件应只用 `QWR1` 写 `FAULT_CLEAR`/`RECOVER`。

`POLL_EQ`/`ATOMIC_RMW` 不再由 SCHED 执行，改由各端点队列自己的 `QueenEndpointSync` 执行（5.7、5.9）：前者只阻塞本队列队头，后者发出即放行，两者都不产生 CPU 可见完成通知。因此 SCHED 通路**不再被任何队列里未完成的 `POLL_EQ` 挡住**，写 `0x00` 清 fault 随时可达。

#### 8.3.2 GEMM/DMA 队列侧循环块 `0x300..0x3FF`（已实现，QN-F038）

每条 GEMM/DMA 队列在队列读侧与 `QueenEndpointSync` 之间由 `QueenLoopReplay` 拦截设备 10 位寄存器地址高段 `0x300..0x3FF` 的 `QWR1`/`QRD`：**这些访问不转发给设备**，循环块内的由 Queen 就地生效或本地应答。设备侧不需要改寄存器排布，但**不得占用该地址段**——`0x300..0x3FF` 整体是 DSA 侧寄存器空间、只是由 Queen 实现（现状 WorkerBee 最大 `0x4C`、ForagerBee `numCfg = 0x23`，均无冲突）。poll 配置已搬回 SCHED `0x02..0x05`，不再占这一段。

| 地址 | 名称 | 访问属性 | 复位值 | 功能 |
|---|---|---|---|---|
| `0x300..0x33F` | GEMM 循环块 | — | 0 | 块基址 `0x300`，64 地址，解码 `addr(9,6) === 0xC`；块内偏移见下表 |
| `0x340..0x37F` | DMA 循环块 | — | 0 | 同上，块基址 `0x340`，解码 `addr(9,6) === 0xD` |
| `0x380..0x3FF` | 保留 | — | 0 | 写报该队列 `wrErr`（fault kind=1），读报 `err=1` 且 `data=0` |

块内偏移（`k < loopParticipants`、`j < 4`）：

| 偏移 | 名称 | 访问属性 | 复位值 | 功能 |
|---|---|---|---|---|
| `0x00` | `LOOP_ITER` | RW | 0 | 轮数；写 0 报 kind=6/code 0 且不生效；`LOOP_START` 时该项未配置同样报 code 0 |
| `0x01` | `LOOP_START` | WO | — | 写 1 启动循环；读报 `err=1` |
| `0x02` | `LOOP_NSTEP` | RW | 0 | 参与步进的设备寄存器个数，`0..loopParticipants` |
| `0x03` | `LOOP_NRAW` | RW | 0 | 原始槽个数，`0..4` |
| `0x04` | `LOOP_LEFT` | RO | 0 | 剩余轮数，循环不执行时为 0；写报 `wrErr` |
| `0x05..0x07` | 保留 | — | 0 | 写报 kind=6/code 2，读报 `err=1` 且 `data=0` |
| `0x08+2k` | `LOOP_ADDR[k]` | RW | 0 | 第 k 个步进寄存器的设备地址（10 bit）；写 `>= 0x300` 报 kind=6/code 1 且不置该项有效 |
| `0x09+2k` | `LOOP_STEP[k]` | RW | 0 | 第 k 个步进寄存器每轮增量 |
| `0x28+3j` | `LOOP_RAW_INST[j]` | RW | 0 | 第 j 个原始槽的指令字；非法指令字报 kind=6/code 4 且不置该项有效 |
| `0x29+3j` | `LOOP_RAW_RS1[j]` | RW | 0 | 第 j 个原始槽的 `rs1` |
| `0x2A+3j` | `LOOP_RAW_RS2[j]` | RW | 0 | 第 j 个原始槽的 `rs2` |
| `0x34..0x3F` | 保留 | — | 0 | 写报 kind=6/code 2，读报 `err=1` 且 `data=0` |

访问规则：

- **只接受 `QWR1`**：`QWR2` 的 `regBase` 只有 6 位（覆盖 `0x00..0x3F`），够不到该段。
- **只能访问本队列的块**：GEMM 队列写 DMA 的循环块（或反之）按非法地址报 `wrErr`（fault kind=1），不改变任何寄存器。
- **`QRD` 由 Queen 本地应答**，应答接进 `QueenQrdTracker` 对应端点的响应通路（tracker 结构不变）；为保持同端点响应按程序序写回，本地读必须等**已转发给设备且尚未应答的 QRD 全部应答之后**才应答（设备响应始终直通，不被本地读阻塞）。
- 循环块内的配置寄存器**不随 flush 复位**；flush 只清执行态，与 SCHED 侧 poll 寄存器的口径一致。
- **循环故障（fault kind=6）** 的 endpoint 恒为发起该循环的队列号：

| code | 含义 |
|---|---|
| 0 | `LOOP_ITER` 写 0，或 `LOOP_START` 时 `LOOP_ITER` 尚未配置 |
| 1 | `LOOP_ADDR[k] >= 0x300` |
| 2 | 写/读循环块内保留偏移 |
| 3 | `LOOP_START` 校验失败：`LOOP_NSTEP > loopParticipants`、`LOOP_NRAW > 4`、用到的表项未配置，或 `LOOP_NSTEP == 0 && LOOP_NRAW == 0` |
| 4 | 原始槽指令字非法（funct3 / cmd / `inst[25]` / endpoint 任一不合规） |
| 6 | 循环读回时设备应答 `err=1`（同时 abort 循环） |

code 5、7 保留。

循环执行语义、响应归属时间分界、原始槽注入位置与软件流程见 `queenISA.md` 第 19 章与 `queenHarewareInterface.md` 15.1。

#### 8.3.3 设备侧硬件信号目标

硬件信号目标不放在 Scheduler 地址空间，而是 GEMM/DMA 设备公共契约区的固定地址寄存器（`0x080/0x081`，完整分区与字段见 `queenHarewareInterface.md` 第 13 章），由 `QWR1` 写入；设备在 `start`（`RUN` 被接受）当拍采样，完成时随 completion 回传：

| 字段 | 位置 | 访问 | 复位值 | 功能 |
|---|---|---|---|---|
| `HW_SIGNAL_TARGET[e]` | 端点 e 设备地址 `0x080` | RW，回读走 `QRD` | 0（禁用） | bit0 enable（即原 `HW_SIGNAL_VALID`）、bit1 kind（0=event/1=timeline）、bit[6:2] group、bit[9:7] timeline、bit[31:10] 保留必须为 0 |
| `HW_SIGNAL_MASK[e]` | 端点 e 设备地址 `0x081` | RW | 0 | event mask[31:0]，bit i 对应 `events[group]` 的 bit i；kind=timeline 时忽略 |

Queen 不保存这两个字段的副本；写入后到下一次 `RUN` 之间只影响新启动的工作。两者是单一持久副本，不参与设备双 bank 切换，因此目标不变时可跨多条 `RUN` 只写一次。`QRD` 读回当前可写副本，不是任何在途工作的采样值。设备只做采样与回传，不检查 group/timeline 范围；越界目标由 Queen 在应用时丢弃并上报 fault。

一条 `RUN` 的硬件信号只能指向**一个** group（5 bit）或一个 timeline（3 bit）；同组内可用 mask 一次置多位。跨多个 group 的置位需要多条 `RUN`，或由软件 `SIGNAL_EVENT` 完成。

## 9. 时序与复位规范

### 9.1 时钟与跨域

Queen、Scalar Core 与各 DSA 默认同一时钟域。本文所有时序均以该时钟为准，没有内部 CDC。跨时钟集成必须在边界增加异步 FIFO、事件计数器或等价结构：单周期 pulse 不得直接跨域。这一义务属于集成方，不属于 Queen。

### 9.2 复位与初始化

复位为 Chisel 隐式同步复位，在时钟沿生效。复位后每 lane 的 `pending` 为 0，两条内存队列的 `awptr`/`cwptr`/`rptr`/`reqPtr`/`count`/在途计数全为 0、**`Q_BASE_*`/`Q_CAP_*` 寄存器为 0（队列禁用）**（`Q_PACK_TIMEOUT` 复位为 8），两个 openGroup 位为 0，adapter 的 `active/base` 为 0，累加器与暂存内容不参与判定，出口 `valid` 与 `trap.valid` 为 0。复位期间 `inst.ready` 可能为高，上游应同时保持复位或在释放后重新发起指令，不得依赖复位期间被接受的指令。

目标契约要求复位后前端、QRD 顺序表、端点队列与 native adapter 全部为空，设备配置寄存器取寄存器表规定的复位值，Queen 侧 openGroup 清零、credit 与设备重新对齐，event/timeline 与 fault 状态按规范复位，`irq` 拉低，且不存在旧 context 的 completion。

### 9.3 事务时序与反压

已实现通路的时间关系（结构推导，见 12.2）：

```text
cycle N    : 组合判定合法性；非法则同周期 trap 且该 lane 不 fire
cycle N    : inst(i).fire，pending(i) 置 1，pendingInst(i) 锁存
cycle N+1  : rs1(i)/rs2(i) 采样并入包；包在本拍进内存队列的待发项缓冲或 SCHED 暂存
cycle N+2  : SCHED 暂存成为出口队头，下游可 fire
cycle N+2… : 槽攒进累加器；封口后经 AW/W 写进系统内存；边界包的 B 响应返回后已提交写指针推进
之后       : 读侧发 AR，取回一包后解析槽并重组成前缀有效的 4-lane 组交给端点控制器
```

GEMM/DMA 侧从 `inst.fire` 到端点出口不再有固定拍数：取决于总线往返、仲裁、封口时机与边界包位置。**只有带 `RUN`/`QRD` 边界槽的包才会被取指**，因此软件必须在每组配置写的末尾补一条 `RUN`（或 `QRD`），否则这批写会一直留在内存里不执行。

反压出现在入口 `inst.ready`、队列内部（槽缓冲满、`Q_CAP_*` 满、封口后的包缓冲满、在途写表满、配置非法或禁用）与出口 `out.ready`。出口不 ready 时读指针不动，`reqPtr =/= cwptr` 期间不再发新的 AR；上游在 `valid && !ready` 期间必须保持 `inst` 稳定，Queen 不会缓存未被 fire 的指令。

内存队列的 `in.ready = flushing || (enabled && entCnt + inCnt <= 8 && count + entCnt + inCnt + 2 <= Q_CAP)`，`admit` 比它多留一格（见 5.1）；设计假设 5.1 的入口准入判断已经保证写侧 `in.fire` 必定成立。SCHED 暂存的 `enq.ready` 同理由 5.1 的准入规则保证。**反压不改判据**：openGroup 的折叠按「这批命令本身」进行，同端点的 lane 要么整批收下要么整批延后，因此排在开组写后面的 `RUN` 不会因为反压被误报成空组 trap。

## 10. 异常处理规范

### 10.1 异常检测与上报

| 异常项 | 检测条件 | 上报途径/编码 | 执行影响 | 清除或恢复 |
|---|---|---|---|---|
| 已实现：保留 opcode/funct3/cmd、保留位非 0、endpoint 约束违规、`FENCE`/`WAIT_*` 指向 SCHED、空组 `RUN`、`regBase=63`、`inst[25]` 规则 | 前端组合判定 | `trap{pc,inst,cause}`，cause 编码见 5.3 | 不进入端点队列；只报程序序最早一条，其后 lane 不 fire | 随 CPU trap 处理 |
| 已实现：寄存器地址合法性 | 前端不检测 | 无 | 原样透传给设备或 SCHED 前端，在执行期判定 | 不适用 |
| 已实现：DSA 执行错误、`FbDone.err` | 设备 completion 的 `error/code` | 最新一条 `fault{valid,kind=0,endpoint,code}` + level `faultIrq` | 失败工作不发布 event/timeline；**硬件不自动冻结队列**，是否 flush 由软件决定 | 软件写 SCHED `0x00`、自行决定是否 flush、或 reset |
| 已实现：配置写非法地址（GEMM/DMA 设备） | 设备 `wrErr` per-lane pulse | `fault{kind=1,endpoint,code=0}` | 该写被设备丢弃，后续 `RUN` 会用旧配置 | 软件写 SCHED `0x00` 或 reset |
| 已实现：SCHED 寄存器写非法地址 | `QueenSchedCtrl` 地址判定 | per-lane `wrErr` pulse → `fault{kind=1,endpoint=SCHED,code=0}` | 该写被丢弃 | 软件写 SCHED `0x00` 或 reset |
| 已实现：QRD 读非法地址 | 设备或 SCHED 前端返回 `resp.err=1` | 以 `asyncRd` 写回 `data=0xdeadbeef`，同时记 fault `{kind=4, endpoint=读来源, code=0}`；不产生 trap | 该读写回哨兵值（`rd=x0` 除外）；不影响其它在途读的顺序 | 软件读 SCHED `FAULT_*` 处理 |
| 已实现：`SIGNAL_TIMELINE` 显式回退、或同拍多路显式赋值同一条 timeline | 端点执行点/SCHED 执行期 signed 距离为负，或同拍两路以上显式赋值命中同一条 | `fault{kind=2,endpoint=SCHED,code=timeline ID}` | 抑制该次赋值，同拍硬件自增仍生效 | 软件写 SCHED `0x00` 或 reset |
| 已实现：polling/atomic 地址未对齐 | 端点执行点执行期 `rs1[1:0] != 0` | `fault{kind=3,endpoint=发起端点(GEMM=0/DMA=1),code=1}` | 不发内存请求，直接消费该命令 | 软件写 SCHED `0x00`、flush 或 reset |
| 已实现：polling/atomic 总线错误 | AXI R/B 响应 `resp != OKAY`，按 `pollOwner` 归属路由 | `fault{kind=3,endpoint=发起端点,code=0}` | 不发布成功状态；在途事务按请求序退休 | 软件写 SCHED `0x00`、flush 或 reset |
| 已实现：`POLL_EQ` 超时 | 本队列 `POLL_TIMEOUT`（SCHED `0x03+2q`，0=禁用）计数到 0 | `fault{kind=3,endpoint=发起端点,code=2}` + level `faultIrq` | 中止该命令并放行本队列；在途 READ 未回时等它回来才放行；超时后不再发 READ | 软件写 SCHED `0x00`、自行决定是否 flush、或 reset |
| 已实现：VPU completion 报错 | 在途工作 | 异步 fault（kind=0、endpoint=2）+ `irq` | 不自动冻结队列；是否 flush 由软件决定 | 软件写 SCHED `0x00`、flush 或 reset |
| 已实现：指令队列访存总线错误 | 队列 `B`/`R` 响应 `resp != OKAY`（flush 期间吞掉的不报） | `fault{kind=5, endpoint=队列(GEMM=0/DMA=1), code=0}` | 该队列的已提交写指针不推进（写失败）或该项读回全 0（读失败）；其余在途事务照常收下 | 软件写 SCHED `0x00`、flush 或 reset |
| 已实现：指令队列配置非法 | `Q_BASE_*` 低 5 位非 0、`Q_BASE_* + Q_CAP_* × 32` 越出 32 位地址空间，或 `Q_CAP_* > cmdRingDepth` | `fault{kind=5, endpoint=SCHED(3), code=1}`，只在 `cfgErr` **上升沿**报一次 | 该队列 `enabled=0`，所有该端点 lane 的 `ready` 拉低（CPU 一直等），已入队的项不再发 AW | 软件改回合法配置；写 SCHED `0x00` 清 fault |
| 已实现：`inst` 需要 `rs` 但 `rs.valid=0` | 无检测 | 无 | 该源填 0，指令继续派发 | 不适用 |
| 已实现：`endpoint=2'b10`（VPU）误路由 | 前端 `trapCause` | 同步 trap cause 4（`endpoint`），该 lane 及其后 lane 不 fire | 指令不入队；Queen 无 VPU 队列，收下就永远没有消费者 | 随 CPU trap 处理 |

当前交付有同步 `trap`（cause 1..8，只由前端驱动）与六类异步 fault（设备 completion 含 VPU、`wrErr`（含 SCHED）、内存错误（含 `POLL_EQ` 超时）、QRD 读错误、timeline 回退、指令队列）及 `faultIrq`/`irq`；flush 恢复已实现。仿真断言（第 9.3 节的入队断言）只在验证环境生效，不属于硬件错误接口。

### 10.2 优先级与恢复

已实现语义：只保留**最新一条** fault 的 `{valid, kind, endpoint, code}`，后到错误覆盖先到错误；同拍多源按固定优先级取一条；`faultIrq` 为 level 且等于 valid，保持到软件写 SCHED `0x00`、flush 清状态或 reset，同拍新错误优先于清除。fault 不带 pc/sequence 归因——归因信息在 completion 的 trace 上下文里。fault 管理寄存器访问不受任何端点的 `WAIT`/`FENCE`/`POLL_EQ` 阻塞：`POLL_EQ` 只钉住自己那条队列，SCHED 通路随时可写 `0x00` 清 fault。`error=1` 的 completion 不得携带有效目标，故失败工作不会发布 event/timeline 成功状态。

写侧已 accept 的指令若在内存写阶段失败，CPU 侧 ROB 项早已退休，**只能靠 kind=5/code 0 中断恢复**：软件必须接受这条约定（见 `queenISA.md` 第 16 节），无法用同步 trap 精确归因到具体指令。队列 `cfgErr` 是电平，只在上升沿报一次，否则软件永远清不掉 fault。

已接受但未完成的指令不可由 CPU 普通流水线 flush 回滚，只有显式 Queen flush/reset 能终止。flush 已实现（5.9）：被丢弃的命令不会再开始执行、无法取消的总线事务等其自然返回、旧 context 的 completion 一律丢弃。

硬件信号源同样受这条约束：flush/reset 后，旧 context 的 completion 一律丢弃，不得更新新 context 的 event 或 timeline；设备已采样但尚未回传的目标在 flush 时一并作废。

## 11. 状态与观测规范

### 11.1 状态输出

已实现部分没有状态输出端口。队列占用、空满与在途包数均不对外暴露。

目标契约包含：

| 信号 | 含义 | 属性 |
|---|---|---|
| `idle` | Queen 与全部 DSA 均无在途工作 | level，条件见 5.9 |
| `irq` | fault 待处理（等于 `faultIrq`） | level-sensitive，直到软件写 SCHED `0x00` |
| `trap` | 同步非法指令 | 单周期，无 ready |

### 11.2 中断、性能事件与调试

| 观测项 | 触发/统计定义 | 保持与清除 | 可靠性边界 |
|---|---|---|---|
| `FAULT_*` | 最新一条异步错误 | 保持到软件写 SCHED `0x00`/reset | 后续错误覆盖旧记录；同拍双错取低序号端点 |

没有内建性能计数器、没有 trace 缓冲、没有断点或故障注入能力。`TRACE_TAG` 属于功能（QN-F020/F034），记录已在派发口产生但下游归档未定。

## 12. 性能与资源规格

### 12.1 结构与容量

| 项目 | 数值/表达式 | 配置依赖 |
|---|---|---|
| 指令 lane 数 | `instructionLanes`，默认 4 | 编译期 |
| 每包最大指令条数 | `instructionLanes` | 编译期 |
| 每包每 lane 位宽 | `32 + xlen + xlen`，默认 96 bit | 编译期 |
| 每包有效位 | `instructionLanes` bit，默认 4 bit | 编译期 |
| 内存队列包 | 定长 32 字节：16 bit 包头 + 240 bit 载荷，最多 5 个 80/48 bit 槽 | 编译期 |
| 内存队列容量 | 每端点 `Q_CAP_*` 包，`Q_CAP_* <= cmdRingDepth`（默认 32）；两端点内存区不共享 | 编译期上限 + 运行期配置 |
| 单端点理论最大指令数 | `cmdRingDepth × 5`，默认 160 | 编译期，仅在每包都装满 5 个 type2 槽时可达到 |
| 内存队列片上状态 | 每端点：槽缓冲（深度 8）、256 bit 累加器与封口计数、封口后的包缓冲（深度固定 2）、在途写表（深度 `queueWriteInflight`）、读包缓冲（深度 `queueReadOutstanding`）、包解析器与组游标 | 编译期 |
| 内存队列指针 | `awptr`/`cwptr`/`rptr`/`reqPtr` 各 `log2Ceil(cmdRingDepth)` bit，在 `Q_CAP_* - 1` 处回绕；`count` 为 `log2Ceil(cmdRingDepth + 1)` bit | 编译期 |
| 内存队列拍数 | `beats = ceil(32 / (memDataBits/8))`，默认 1 | 编译期 |
| 内存仲裁状态 | `QueenMemArbiter`：`awOrder`/`bOrder`/`rOrder` 三条发出序 FIFO + AW/AR 各一个轮询偏好寄存器 | 编译期 |
| SCHED 暂存容量 | 1 个包 | 固定 |
| adapter 整包寄存 | 每端点 1 个 `instructionLanes × (96 + 1)` bit，默认 388 bit | 编译期 |
| adapter beat 游标 | `log2Ceil(instructionLanes + 1)` bit（无相位位） | 编译期 |
| adapter 出口向量 | `nativeWidth × QueenNativeCmd`，默认 4 路 | 编译期 |
| QRD 在途表容量 | `qrdDepth` 个 entry，默认 16 | 编译期 |
| QRD entry 位宽 | `pcWidth + 5 + 2 + 1`（含 dummy 位），默认 40 bit | 编译期 |
| QRD 响应 FIFO | 3 个来源 × `qrdDepth` 深 × `(32 + 1)` bit | 编译期 |
| QRD 准入余量位宽 | `log2Ceil(qrdDepth + 1)` bit，默认 5 | 编译期 |
| 内存在途表容量 | `memInflightDepth` 笔，默认 8；每笔存 `{op, addr, operand, id, 已发通道标志, 待响应标志, data, err}` | 编译期 |
| 端点同步执行点状态 | 每端点 1 套 poll 状态机（`pollBusy/pollWait/pollTimer/pollAddr/pollExp/timeoutCnt`）、SCHED 侧 `POLL_INTERVAL`/`POLL_TIMEOUT` 每队列各 1 个 32-bit 寄存器、设备侧未应答 QRD 计数 | 编译期 |
| 循环控制器状态 | 每队列 1 套：`pkt`（`instructionLanes` 条命令）+ `busy/base`、`run/draining/phase/idx/rawIdx`、`rdOut/rdRespCnt`、`iterLeft/aborted`、`acc`（`loopParticipants` 个 32-bit 累加值）；配置寄存器 `iterReg/nStep/nRaw/addrReg/stepReg/rawInst/rawRs1/rawRs2`（各 `loopParticipants` 或 4 项）不随 flush 复位 | 编译期 |

上述位宽为结构推导，未做综合，也不代表实际触发器/存储宏映射。

### 12.2 延迟与吞吐

| 指标 | 数值/表达式 | 属性 | 成立条件与统计口径 |
|---|---|---|---|
| 指令接受率 | ≤ `instructionLanes` 条/周期（默认 4） | 接口峰值 | 各 lane 独立 fire；GEMM/DMA lane 各看自己队列的 `admit`（在途写槽 + `Q_CAP_*` 余量），SCHED lane 看暂存是否空闲，三类资源独立判定 |
| 内存队列写入率 | 每端点至多 `queueWriteInflight` 笔在途写 + 2 个已封口待发的包 | 结构上限 | 在途写表深度 `queueWriteInflight`（默认 2）；`W` 跟随 `AW`，每笔 `beats` 拍；写吞吐因此受 B 延迟约束 |
| 内存队列出队率 | 每端点至多 `queueReadOutstanding` 笔在途读 | 结构上限 | 按包序取已提交包，不乱序预取；`rdInflight + 读包缓冲占用 < queueReadOutstanding` 时才发下一笔 AR |
| SCHED 接受率 | 1 条 / 2 周期 | 结构上限 | 暂存深度固定 1，且下一拍 `rs` 不可暂停，故接受后需空一拍才能再接受 |
| 三出口并行 | 3 包/周期合计 | 结构上限 | 同一包分别命中不同端点时，各出口独立握手；两条队列在 `QueenMemArbiter` 上按 AW/AR 轮询 |
| `inst.fire` → 出口可 fire | SCHED ≥ 2 周期；GEMM/DMA 取决于总线往返 | 结构推导 | 1 拍 `pending` 锁存 + 1 拍入队；GEMM/DMA 另需 AW/W/B 往返、边界提交与 AR/R 往返 |
| 稳态吞吐 | 受下游 `ready`、总线时延与仲裁限制 | 待测 | 未做带宽测量；出口长期不 ready 时延迟无界 |
| 次拍 `rs` 窗口 | 固定 1 周期 | 设计保证 | 只覆盖 fire 次一拍，不可延长或暂停 |
| adapter 发射率 | ≤ `nativeWidth` 条 native 命令/周期（默认 4） | 结构上限 | 一条指令一条命令，`QWR2` 不再占 2 拍；`QCTRL`/`QRD` 独占 beat，故含 k 条 `RUN` 的包至少 k+1 个 beat（写与启动分离）；全无效切片每拍跳过一个切片 |
| adapter 包接受间隔 | 整包全部 beat 发完后 | 结构上限 | 末个 beat fire 的次拍才可接受下一包；`RUN` 收尾后若仍有无效 lane，再需一拍跳过该切片 |
| `RUN` 发射条件 | 该 beat 的 `cmd.ready = 1` | 设计保证 | 为 0 时只停该 beat；同组配置写已在更早 beat 发出，不受门控 |
| QRD 分配率 | ≤ `instructionLanes` 条/周期 | 结构上限 | 在前端 accept 当拍按 lane 序多推入口，写索引前进 popcount；受 `qrdDepth` 余量门控 |
| QRD 写回率 | 1 条/周期 | 结构上限 | 只有表头可出队；`rd≠x0` 时还需 `asyncRd.fire` |
| QRD 在途上限 | `qrdDepth`，默认 16 | 编译期 | 系统内 QRD 总数（已 accept 未执行 + 执行中 + 已应答未退休）；三个来源共享该上限；每个来源的响应 FIFO 深度也等于它，故准入预留后 `resp.ready` 恒 1 |
| SCHED 寄存器写率 | ≤ `instructionLanes` 条/周期 | 结构上限 | 队头连续 QWR 切片一拍并行执行；QRD/SIGNAL/TRACE 各独占一拍 |
| 端点同步执行点消费率 | 每端点 1 条控制命令/周期 | 结构上限 | `POLL_EQ` 在停等期间不前进；`ATOMIC_RMW` 与 `SIGNAL_*` 消费当拍即放行 |

没有实测的功耗、面积或频率数据。本文不把结构推导当作 PPA 结论。

## 13. 集成与使用规范

### 13.1 外部环境要求

- Scalar Core decoder 必须按 endpoint 分流：`2'b10` 指令不得送入 Queen。当前实现没有兜底，误送会导致该 lane 永久不 ready。
- 已 fire 指令的 `rs1/rs2` 必须在次一周期提供且 `valid=1`；Queen 不检查是否“按需返回”，缺省填 0。
- 上游在 `valid && !ready` 期间必须保持 `inst` 稳定。
- 下游必须能整包接收 `Vec(L, Valid(QueenDsaCommand))`，不能按 lane 拆分后重新握手。
- Queen、Scalar Core 与 DSA 必须同处一个时钟域，或由集成方在边界提供 CDC。
- 系统内存从口必须满足：同 ID 响应按序返回、异 ID 可乱序；`W` 跟随 `AW` 顺序；`memDataBits` 位宽与 Queen 配置一致。队列流量用固定 ID `queueAxiId`，从口不得对同一 ID 做额外重排。
- 软件必须在发某端点第一条指令之前用 `QWR1` 写好该端点的 `Q_BASE_*`/`Q_CAP_*`；未配置（`Q_CAP_* = 0`）时该端点 lane 的 `ready` 恒 0，CPU 一直等。
- 设备必须提供 `completion`（只有 valid，每端点每拍至多一条）与 `deviceIdle`；Queen 无条件接收 completion，设备不得等待 ready，也不得重复回传。
- 设备必须在 `start` 当拍采样 `swTag` 与 `0x080/0x081` 信号目标，并随该次工作的 completion 原样回传；`error=1` 时不得携带有效目标。
- 目标契约中，VPU 需自行实现其指令顺序、WAIT 阻塞、标量写回与完成中断；Queen 只提供同步资源查询与 fault 汇总。

### 13.2 使用流程

已实现部分的使用流程：

1. 复位释放后，软件先用 `QWR1 endpoint=SCHED` 写 `0x70..0x73` 配好两条队列的基址与容量（`Q_CAP_* != 0` 队列才启用）。
2. Scalar Core 在任意 lane 上给出 `inst.valid` 与指令字。
3. Queen 在容量允许时拉高该 lane 的 `ready`，`fire` 即接受。
4. 次一周期提供同一 lane 的 `rs1/rs2`。
5. 包在次拍入队：GEMM/DMA lane 按端点掩码后各自拆成定宽槽攒进累加器，封口后写进系统内存；SCHED lane 进 1 级片上暂存。
6. 带 `RUN`/`QRD` 边界槽的包的写响应返回后，已提交写指针推进；读侧按序取回已提交包，解析槽并重组成前缀有效的 4-lane 组交给本端点的同步执行点。
7. 同步执行点按 lane 序消费 `POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*`（`POLL_EQ` 只钉本队列）并拦截 `0x300..0x3FF` 窗口访问，其余命令转交端点控制器与 adapter。
8. 每端点 adapter 把整包展开为 native beat：纯写合并、`RUN` 独占；设备在 `RUN` beat 被接受时 dump 配置并采样上下文。
9. 设备执行完毕后回传 completion，Queen 当拍应用 `hwSignal`（置位 event 或自增 timeline）、记录最新 fault，并在前端、队列、执行点、adapter 与设备都空闲时拉高 `idle`。

SCHED 侧 QWR/QRD 寄存器访问、两条队列各自的 polling/atomic 与 CPU 经 `QRD` 读同步状态/fault 均已落地；此后仍待定的只有 trace 记录流的下游归档。

### 13.3 使用示例

已实现通路的最小时序（GEMM 侧，假设队列已配置且无在途流量）：

```text
cycle 0: inst(0).valid=1, inst(0).bits=QWR2(endpoint=GEMM), inst(0).ready=1
cycle 1: rs1(0).valid=1, rs2(0).valid=1 → 该 lane 拆成 80 bit 槽进 GEMM 队列的累加器
之后  : 封口 → AW/W 写内存 → B 响应 → 若该包含 RUN/QRD 边界槽则已提交写指针推进
之后  : AR 取指 → R 返回一包 → 解析槽 → gemm.valid=1，gemm.bits(0).valid=1
```

**每组配置写必须以一条 `RUN`（或 `QRD`）收尾**：没有边界槽的队列包永远不提交、不取指。

混合包示例：同一拍 lane 0 为 GEMM、lane 1 为 DMA，两条指令分入各自队列的累加器；GEMM 出口只看到 `[valid, -, -, -]`，DMA 出口只看到 `[-, valid, -, -]`，两条队列独立出队，不等待对方。若同拍还有 lane 2 为 SCHED，该指令进暂存，不占内存队列。若 `instructionLanes=4` 且四路都命中同一端点，该端点这一批最多产生 4 个槽（`QWR2` 走 80 bit 档时 3 个槽就填满 240 bit 载荷，第 4 个要等下一个包）。

## 14. 约束与实现限制

### 14.1 支持边界与已知限制

| 项目 | 限制及影响 | 集成/使用义务 | 契约引用 |
|---|---|---|---|
| 合法性检查只覆盖编码 | 已检测 opcode/funct3/cmd/保留位/endpoint/`regBase=63`/空组 `RUN`/`inst[25]` 规则；寄存器地址合法性由设备或 SCHED 前端在执行期判定，走 `wrErr`/`resp.err`，不回溯撤销已退休指令 | 上游仍需保证寄存器地址合法；执行期错误经异步 fault 或读错误响应上报 | 5.3、10.1 |
| `endpoint=2'b10` 误路由报 trap | Queen 没有 VPU 队列，前端直接报 cause 4，不再让指令滞留 | Scalar Core decoder 仍必须把 VPU 指令直发 VPU；报错只是让误路由立刻可见，不是正常通路 | 5.2、10.1 |
| QRD 依赖设备保序 | Queen 不为读响应打 tag、不做同端点重排；设备若乱序返回同端点读响应，数据会被配到错误的 `rd` 且无法检测 | 设备必须保证同端点读响应按请求序返回（接口文档第 13 章硬义务）；跨端点乱序由 Queen 三个 FIFO 吸收 | 5.4、接口 13 |
| 容量按包计 | 一个 32 字节包最多装 5 个槽；容量 `Q_CAP_*` 的单位是包而不是指令条数，最坏批次下至少要 `instructionLanes + 2` 才收得下第一批 | 上层评估吞吐与容量时按包而非按指令计 | 8.1、12.1 |
| 内存队列容量不共享 | GEMM/DMA 各有自己的内存区与 `Q_CAP_*` 项，单侧长期不消费只耗尽自己的队列并反压该端点的入口 lane，不阻塞另一侧；代价是单端点突发无法借用对侧容量 | 上层需保证两侧消费者都持续前进，并按端点分别评估容量 | 5.2、A.1.1 |
| 队列包必须以边界收尾 | 读指针只在含 `RUN`（`funct3=3 && cmd=9`）或 `QRD`（`funct3=2`）槽的包收到写响应后才推进，且一次跨过该包之前的全部包；末尾那个没有边界槽的包（靠打包超时或放不下封口）写入内存后永远不会被取指 | 软件每组配置写必须以 `RUN` 或 `QRD` 结尾；否则这批写会停在内存里。循环块配置与 `LOOP_START` 尤其要注意这一点 | 5.2、9.3 |
| 下游 lane 位置不再等于发出时的 lane 编号 | 读侧解析器把槽按序重组成从 lane 0 起的前缀有效组，组不跨包 | 消费方只能依赖组内与组间的相对顺序，不能依赖 lane 编号与 CPU 发出时一致 | 5.2 |
| `2×type1 + 2×type2` 放不进一包 | 240 bit 载荷装不下 256 bit，这四槽必须拆成两个包 | 密度损失已知并接受；上层按包评估容量时留出余量 | 5.2、12.1 |
| 队列必须先配置后使用 | 复位后 `Q_CAP_* = 0`，队列禁用，该端点 lane `ready` 恒 0；配置写走 SCHED 通路，与队列指令之间无顺序保证 | 软件必须在发该端点第一条指令之前写好 `Q_BASE_*`/`Q_CAP_*`；运行中改配置需自行保证队列已空 | 8.2、8.3.1 |
| `Q_CAP_* = 0` 不报越权 | 多 Score 越权检测是**远期规划**（2026-12-11 裁定：推迟到 Queen 需要支持多 core 接入时再做），本轮不实现：`SRC_ALLOW` 寄存器与 fault kind=5/code 2 均未落地，`QueenConfig` 无 `numSources`、`QueenIssue` 无 `source` 字段 | 当前只有「不准入」语义（该端点 lane 的 `ready` 恒 0），没有「丢弃并报 fault」；软件不得依赖越权 fault | 8.3.1、计划文档 §5.4 阶段 F |
| 队列 ID 固定 | 队列写与取指共用 ID `queueAxiId`，段内不逐项唯一；响应靠发出序 FIFO 配对 | 从口不得对同一 ID 重排；`memInflightDepth` 变化时 ID 段随之变化 | 5.9、8.1 |
| poll/atomic 严格优先 | `QueenMemArbiter` 里 `QueenMemMaster` 优先于两条队列，**无硬件保底**（D-21）；一条长 `POLL_EQ` 可以压住队列取指 | 软件保证 `POLL_INTERVAL` 下限，见 `queenISA.md` | 5.9、接口 8 |
| SCHED 暂存深度固定 1 | 连续 SCHED 指令最快 1 条/2 周期；暂存不缓存、不重排，下游不 ready 时 SCHED lane 整体停住 | 需要更高 SCHED 吞吐时合并指令或改用硬件信号源，不要加深暂存 | 5.1、12.2 |
| 无效 lane payload 清零 | 空 lane 的 `inst=0`、`rs=0`；`inst[31:30]=2'b00` 看起来像 GEMM | 消费方必须先看 `Valid` 再解释 payload | 7.2 |
| 次拍 `rs` 不可暂停 | `rs` 只有一拍窗口，缺失即填 0；上游不能反压 | CPU 必须保证时序 | 5.1 |
| 入口不缓存未 fire 指令 | Queen 只锁存已 fire 的指令，`valid && !ready` 的指令由上游保持 | 上游需自带发射缓冲或 stall | 9.3 |
| adapter 只支持 QWR/QRD/RUN | `FENCE/WAIT/TRACE` 由端点控制器在 adapter 之前消费，`POLL_EQ/ATOMIC_RMW/SIGNAL_*` 由端点同步执行点消费、`FLUSH` 由 SCHED 控制器消费；其它编码到达 adapter 会停等并触发仿真断言 | 上游不得把 `FLUSH` 送到 GEMM/DMA 端点（前端已按 endpoint 规则报非法） | 5.5、5.6 |
| 每个 RUN 多占一个 beat | `QCTRL`/`QRD` 独占 beat，`[W,W,W,RUN]` 需 2 拍而非 1 拍 | 换来单一 ready 与设备侧免处理同 beat 快照；写与启动分离是有意取舍 | 5.5、接口 5.2 |
| 无 trace 管理 | `TRACE_TAG` 已在派发口吐出记录、completion 的 `swTag/hwTag` 已原样回到 Queen，但两者都不消费：记录流下游协议、格式与存储都未定；Queen 不做任务回收，也不维护 tag→sequence 映射 | 需要命令级归因时只能看波形或设备侧 trace；trace 管理落地前不得假设 Queen 会归档 | 5.6、接口 5.4、6.2 |
| DMA 设备侧契约已对齐，顶层未例化 | `ForagerBee` 顶层已直接例化 `QueenDsaRegIf`（`numCfg = 0x23`）与 `QueenDsaCompletion`：单一 ready、写不占 resp、`wrErr` pulse、公共契约区 hwSignal/traceTag 齐全；多引擎 done 可乱序，按 `FbCmd.tag` 取槽随 completion 回传。剩下的缺口是 `QueenTop` 没有例化真实设备 | 接真实 ForagerBee 只需顶层接线；其双 bank 不继承旧值，软件对 DMA 仍须全量配置 | 接口 13、14 |
| 取指不按下游需求门控 | 读侧只要 `reqPtr =/= cwptr` 且在途读余量够就发 `AR`，不等下游 ready；已提交的包会被持续取回，直到取完或包缓冲满。换来取指与执行重叠、低延迟，代价是下游停顿时仍占用内存带宽 | 下游需具备整包接收能力；对内存带宽敏感的场景需评估这段取指流量 | 5.2、A.1.1、A.1.2 |
| GEMM 设备侧契约已对齐，顶层未例化 | `WorkerBee` 顶层已直接例化 `QueenDsaRegIf`（`numCfg = 12`、`numStatus = 2`、`intrWidth = 8`），公共契约区 hwSignal(`0x80/0x81`)/traceTag(`0xA0`) 与 `startSwTag`/`hwSignal` 组合输出齐全，`start` 当拍采样上下文并随 completion 原样带回，`deviceIdle`/`flushReq`/`flushAck` 齐全。`QueenTop` 的设备口仍是抽象 native 命令口，没有例化真实 WorkerBee | 接真实 WorkerBee 只需顶层接线；`QueenTop` 的闭环验证仍用假 DSA | 5.6、接口 13、14 |
| 设备侧 ready 已符合 13.6 | 两个设备都改用 `QueenDsaRegIf`，其 `cmd.ready = Mux(hasRun, startReady, Mux(hasRd, resp.ready, true.B))`：纯写 beat 恒可收、写不占 resp，读响应阻塞不再连带停住配置写 | 无需设备侧再拆通道；旧 `WorkerBeeRegIf`/`FbRegIf` 的 `acceptBatch` 反压问题已随之消失 | 接口 13.6、14 |
| 顶层到恢复闭环为止 | `QueenTop` 已含端点同步执行点、端点控制器、SCHED 同步执行与寄存器前端、completion 接收（含 VPU）、循环控制器、五源同步资源、六类 fault、多层 idle、QRD 在途表/顺序写回、polling/atomic 内存主接口与 flush 恢复；仍不含 trace 管理，也未例化真实设备（设备侧契约已对齐，见上两行） | 端到端可观测到 `RUN→completion→event→WAIT 解阻塞`、`QRD→asyncRd` 与 `flush→dummy 写回→状态清零`；软件可读写同步状态与 fault 记录 | 4.1、6.2 |
| `0x300..0x3FF` 由 Queen 循环块占用 | 该地址段的 `QWR1`/`QRD` 在队列读侧被 `QueenLoopReplay` 拦截、不转发给设备；设备若自己占用该段，循环块访问与设备访问会指向不同语义 | 设备侧寄存器排布不得使用 `0x300..0x3FF`；软件写该段时按 8.3.2 的循环块语义理解 | 8.3.2、6.4 |
| 循环块地址必须落在设备寄存器区 | `LOOP_ADDR[k]` 只接受 `< 0x300`；写 `>= 0x300` 报 kind=6/code 1 且该项不生效 | 软件配置的步进寄存器必须是设备真正实现的寄存器 | 8.3.2 |
| 循环写回依赖设备写读可见性 | 第 i 轮写回值 = 第 i 轮轮首设备值 + `LOOP_STEP[k]`；若设备对同一端点上后发的 `READ` 看不到先发的 `WRITE`，写回会用上一轮的值 | 设备必须保证同一端点上先接受的写 beat 对后接受的 `READ` beat 可见 | 8.3.2、接口 15.1 |
| 内存响应顺序 | `QueenMemMaster` 按 ID 把响应归回在途槽位，再按请求序退休 | 集成方只需满足 AXI 的「同 ID 按序返回、异 ID 可乱序」；违反会把结果配错比较器 | 5.9、接口 8 |
| flush 期间 CPU 仍可发指令 | flush 对 CPU 是异步的（可能由中断触发），接受并丢弃保证 QRD 立刻回 dummy 不挂死；但静默窗要求连续 `flushQuietCycles` 拍无新指令 | 持续不间断发射会让 flush 永不完成；软件最终必须安静下来。`flushReq` 是 sys 级广播，Queen 在整个 req 有效期间都停在 flush 态 | 5.9、ISA 6.5 |
| `POLL_EQ` 停等而非流水 | 每个端点执行点在 `POLL_EQ` 停等期间至多一笔 READ 在途，且它在途时本执行点不再发任何事务（atomic 也发不出） | 因此不存在「多笔 polling 读在途、其中一笔命中、其余要 drop」的场景；`memInflightDepth` 个在途槽只由 `ATOMIC_RMW` 使用。要流水化 polling 需另加丢弃语义 | 5.7、5.9 |
| `IDLE` 寄存器已删除 | SCHED 不再提供可读的 idle 寄存器（`0x6C` 读回 `err=1`/`data=0`）；顶层 `idle` 端口口径含在途读表、内存主接口与 flush 控制器，只对硬件可见 | 软件判断异步工作是否排空改用设备中断或 flush 的 `flushAck` | 8.3.1、5.9 |
| 单时钟域假设 | 没有内部 CDC；completion 与 fault 的跨域责任在集成方 | 跨域集成必须提供 CDC | 9.1 |

### 14.2 不支持能力与待确认事项

不支持或未实现：

- 顶层例化真实设备。`WorkerBee`/`ForagerBee` 的设备侧契约已对齐（各自顶层直接例化 `QueenDsaRegIf` + `QueenDsaCompletion`），但 `QueenTop` 尚未把它们接进来，闭环验证仍用假 DSA。
- VPU 同步查询（QN-F023 的 VPU 部分）、trace 记录流下游（QN-F020 的存储与格式部分）——两者均裁定为 **TBD，只保留契约与接口位置，不实现**。VPU completion 与派发口 trace 记录出口已实现（QN-F034/F035）。
- 投机接收。V2 不支持；引入需要 epoch/kill token。

待确认：

- 多 Score 越权检测（`SRC_ALLOW` / fault kind=5 code 2）：**远期规划**，待 Queen 需要支持多 core 接入时与 Score 侧一并设计；当前 `Q_CAP_* = 0` 只有「不准入」语义，`numSources`/`QueenIssue.source` 均不存在。
- 硬件信号在 completion 与强 idle 之间的可见性口径：当前按 completion 定义，若 DSA 的 completion 不保证写可见，需要改成 idle 触发。
- trace 记录流的协议、格式与 Queen 侧存储组织。
- polling/atomic 的物理地址空间归属：**由 SoC 集成定义，不属于 Queen 交付范围**（2026-12-11 裁定）。地址译码与窗口划分、哪些区间满足「平台保证原子性且由 Scheduler 独占」都由集成方给出；Queen 只负责 32-bit、4-byte 对齐与错误编码（kind=3/code=0 总线错误、1 未对齐、2 超时），不区分「地址不存在」与「从机报错」。
- 各设备私有配置寄存器排布、credit 初值与归还点（公共契约区地址已由 Queen 规定，见接口文档第 13 章）。设备侧按本规格自行对齐，不属于 Queen 的交付范围。

## 附录：补充资料

### A.1 公式与推导

#### A.1.1 内存队列容量、准入与提交

一个 32 字节包最多装 5 个槽；GEMM 与 DMA 各有自己的内存区与 `Q_CAP_*` 包，SCHED lane 不进内存队列。

队列有四个指针与一个计数：

```text
awptr  // 已 accept、已分配的包序号（写侧每 accept 一包 +1）
cwptr  // 已提交写指针：只在该包的 B 响应返回且该包含边界槽时推进到 idx+1
reqPtr // 已发 AR 的下一个包序号
rptr   // 读指针：整包用完后 +1
count  // awptr 侧占用 = 已封口未消费
```

四者都在 `Q_CAP_* - 1` 处回绕（`nextPtr`），故 `Q_CAP_*` 不必是 2 的幂。

写侧准入（`QueenCmdQueueMem.admit`，给 decoder 用）：

```text
enabled  = !cfgErr && Q_CAP =/= 0
entUsed  = entCnt + inCnt           // 槽缓冲占用 + 本批有效 lane 数
needPkts = count + entUsed + 2      // 已占用 + 打包中 + 最坏两个待封口包
admit = flushing || (enabled &&
                     entUsed + lanes <= 8 &&
                     needPkts + lanes <= Q_CAP)
```

槽缓冲深度 8、封口后的包缓冲深度固定 2（在途写表深度是 `queueWriteInflight`，与包缓冲解耦）。上游 accept 到入队有一拍延迟，所以准入要为「本拍入队 + 下拍入队」两格都留位；本拍出队释放的槽在同拍即可被预约。

提交规则：

```text
boundary = 该包中存在槽满足 funct3==2 (QRD) 或 (funct3==3 && cmd==9) (RUN)
B 响应返回 && boundary  →  cwptr := nextPtr(idx)
读侧取指条件           →  enabled && reqPtr =/= cwptr && rdInflight + rdPktQ.count < queueReadOutstanding
```

无边界项的 B 响应只回收在途写表，不推进 `cwptr`；因此**没有 `RUN`/`QRD` 收尾的项永远不会被取指**，其后到达的边界项会连带提交它们。

#### A.1.2 出口延迟

设 `inst.fire` 在周期 N 发生，则包在 N+1 进入待发项缓冲或 SCHED 暂存。SCHED 侧出口最早在 N+2 可 fire。GEMM/DMA 侧要经过 AW/W/B 往返、边界提交与 AR/R 往返，拍数取决于总线时延、仲裁与边界位置，无固定下界；若下游不 ready，延迟为不定值，最坏无界。

#### A.1.3 fault 记录与中断

```text
irq = faultIrq = faultValid
源优先级 = completion(GEMM) > completion(DMA) > completion(VPU) > wrErr(GEMM) > wrErr(DMA) > wrErr(SCHED) > 内存错误 > QRD 读错误 > timeline 回退 > 队列总线错误(GEMM) > 队列总线错误(DMA) > 队列配置非法(GEMM) > 队列配置非法(DMA)
同拍多源取优先级最高的一条；新错误优先于软件写 SCHED 0x00 的清除
```

V2 已删除四来源通知计数：设备工作完成由设备自己的中断块上报。

#### A.1.4 timeline 等待条件

```text
wait 满足  <=>  (int32_t)(completed[id] - targetSequence) >= 0
```

`completed[id]` 由两条路径推进：软件 `SIGNAL_TIMELINE`（自增或赋值，endpoint 可为 GEMM/DMA/SCHED）与硬件完成源（每个携带该 timeline 目标的 RUN 完成时 +1）。同一时钟沿上，三路软件自增与 k 个硬件源自增可以叠加，结果为 `+1×n+k`；软件显式赋值同拍优先于硬件自增，但软件协议禁止对同一 timeline 混用两者。显式赋值若相对当前值 signed 距离为负、或同拍两路以上显式赋值命中同一条 timeline，则该次赋值被抑制并报 fault(kind=2, endpoint=SCHED, code=timeline ID)，同拍硬件自增仍生效。

#### A.1.5 event 置位

```text
setMask  = softwareSetMask | hardwareMask
event[g] = (event[g] | setMask)            // 软件清除按同一提交点的规则另行清除
```

软件 `SIGNAL_EVENT` 按 `inst[25]` 置位或清除（endpoint 可为 GEMM/DMA/SCHED，三路同拍按位或）；硬件完成源只能置位；事件区总线从口（`QueenEventSlave`）也只能置位。同一周期多个置位来源作用于同一 bit 时取或，不清除其它 bit。**同一 bit 上软件清除与任一置位同拍时置位优先**（逐位）：`events(g) := (events(g) & ~swClr) | hwSet | swSet | remoteSet`。

### A.2 发布前检查

- 一级章节、F/P/D 三类 Feature ID 与所有引用一致；首页版本日期与修订记录一致。
- 功能、性能与 debug 清单独立编号；debug 清单为空并已说明原因，不混入规划项。
- 性能清单描述通路带宽与并行发射，不重复列举功能机制；接受、派发、执行与完成并行度分别说明。
- 功能支持、合法域、接口、配置、时序、异常及限制相互一致，无重复冲突定义。
- 已实现事实有可核对依据（`QueenDsaDecoder.scala`、`QueenConfig.scala`、`QueenDsaDecoderSpec.scala`）；未知与不适用区分。
- 接口峰值、局部结构上限、设计目标与实测值区分；本文无实测 PPA 数据。
- 模板占位项与填写提示已处理，表格与代码块完整。

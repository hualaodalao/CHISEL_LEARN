# Queen Scheduler 硬件接口约束

## 1. 范围

本文定义 Queen Scheduler 的硬件接口及握手语义，指令编码和软件可见行为以 `queenISA.md` 为准。

接口分为三类：

1. Scalar Core 与 Queen 的指令、源寄存器、异步写回、trap 和中断接口（无退休通告端口，见 3.8）。
2. Queen 与 GEMM/DMA/VPU 的统一 DSA 端点协议：命令、状态、完成和错误接口。VPU 只适用 completion。
3. Queen 执行 polling/atomic 所需的系统内存主接口。

Queen、Scalar Core 和各 DSA 默认工作在同一时钟域。跨时钟实现必须在集成边界增加异步 FIFO、事件计数器或等价 CDC 结构，不能直接跨域传递单周期 pulse。

本文中的接口方向均以 Queen 为观察视角。

---

## 2. 总体结构

```text
Scalar Core Decoder
    ├── Queen instruction lanes / rs
    │       ▼
    │   Queen CPU Frontend
    │       ├──────── QRD ordered response queue ── Scalar async writeback/retire
    │       ▼
    │   Command Builder
    │       ├── GEMM endpoint queue ── GEMM adapter ── GEMM
    │       ├── DMA  endpoint queue ── DMA adapter  ── DMA
    │       └── SCHED staging ── sync/poll/atomic/register logic
    │                                           │
    │                                           └── system memory master
    │
    └── VPU instruction lanes / rs ── VPU frontend/backend ── VPU
                                              │
                                              └── completion / sync query ── Queen
```

Scalar Core decoder 根据 endpoint 在 Queen 与 VPU 之间完成指令路由。目标为 VPU 的配置、RUN、WAIT 和 TRACE 指令直接送入 VPU 前端，不进入 Queen，Queen 也不向 VPU 输出命令。Queen 只接收 GEMM、DMA 和 SCHED 指令，SCHED 不经执行队列；GEMM/DMA adapter 把配置写与 `RUN` 按序转发到设备，配置寄存器由设备自己维护。VPU 与 Queen 之间只有 completion 输入与同步资源查询，没有命令通路。完成通知不经 Queen：各引擎用自己的中断通知 CPU。

---

## 3. Scalar Core 侧接口

### 3.1 设计原则

Queen CPU 接口沿用 Scalar Core 到 VPU 接口的基本形状，但两者是由 Scalar Core decoder 分别驱动的独立接口：

- Scalar Core decoder 必须将目标为 VPU 的指令直接送到 VPU，不得送入 Queen instruction lanes。
- Queen 不提供向 VPU 转发命令的输出接口。
- 每个 instruction lane 使用独立 `Decoupled`。
- 每个 lane 固定对应两个次拍返回的 scalar source operand，交织在单个 `regRead[2L]` 向量里。
- Queen 不使用固定执行级 `rd` 写回。
- `QRD` 使用可背压的异步 scalar GPR 写回。
- `QRD` 的结果只由 `asyncRd` 表达，不另设退休完成端口；读错误走异步 fault（3.8）。
- `QWR1/QWR2/QCTRL` 在 Queen 前端成功接收后即可退休，不产生 scalar GPR 写回。
- 已被 Queen 接收的指令不可由后续分支恢复或普通 CPU pipeline flush 撤销。

### 3.2 指令 lane

建议定义未压缩的 Queen issue payload：

```scala
class QueenIssue(cfg: QueenConfig) extends Bundle {
  val pc   = UInt(cfg.pcWidth.W)
  val inst = UInt(32.W)
}
```

顶层接口：

```scala
val inst = Vec(cfg.instructionLanes,
  Flipped(Decoupled(new QueenIssue(cfg))))
```

固定 `custom-0` opcode 仍保留在 `inst` 中，由 Queen 完成全部合法性检查。若后续为了布线压缩 payload，压缩格式必须能够无损恢复原始 32-bit 指令，不能改变 ISA 字段语义。

### 3.3 多 lane 接受与 ready 生成

同一周期中，lane 编号从小到大表示程序顺序。Queen 不要求连续前缀：

```text
inst(i).fire 不依赖 inst(j).fire，j != i
```

任一 lane 可以在其它 lane 阻塞时单独 fire；已 fire 的 lane 之间按 lane 编号保持程序序，未 fire 的 lane 由 CPU 稍后重新提交。

接收单位是整包。同一周期所有 fire 的 lane 合并为一个包，在次拍写入资源；包内未 fire 的 lane 在该包中标记无效。一个包最多含 `instructionLanes` 条指令，与包内有效条数无关。

GEMM 与 DMA 各接一条内存指令队列（`QueenCmdQueueMem`），SCHED 单独走 1 级片上暂存。队列本体在系统内存，片上只有槽缓冲（深度 8）、256 bit 打包累加器与封口包缓冲，所以 `inst.ready(i)` 不再看片上 FIFO 的 count，而是由队列按 endpoint 给出一个整批准入位：

```text
// 队列侧，每端点一份
//   inCnt  = 上一拍 fire、命中本端点、正在写入槽缓冲的 lane 数
//   entCnt = 槽缓冲里已收下、尚未打包的槽数
//   count  = 已封口、尚未向下游吐完的包数
enabled     = !cfgErr && cap =/= 0
entUsed     = entCnt + inCnt
entRoomNext = entUsed + lanes <= 8     // 还要接得下一整批
needPkts    = count + entUsed + 2       // 槽最坏各自成包，累加器再留一个包，外加一次双封口
admit       = flushing || (enabled && entRoomNext && needPkts + lanes <= cap)

schedUsed   = schedValid + schedEnq - scheduler.fire
schedReady  = schedUsed < 1

resourceReady(i) =
  flushing         ? 1 :
  endpoint = GEMM  ? gemmAdmit :
  endpoint = DMA   ? dmaAdmit  :
  endpoint = SCHED ? schedReady : 0

ready(i) = resourceReady(i) && !blocked(i) && (!isQrd(i) || qrdRoom(i))
```

`admit` 是**端点级**的整批预约：accept 到入队有一拍延迟，队列必须保证上一批已经落槽、并且再接一整批（最多 `instructionLanes` 条）之后内存环仍放得下，因此一条队列的容量按批预约，不按指令条数计。`cap` 是内存环的**包数**（`Q_CAP_GEMM`/`Q_CAP_DMA`），`0` 表示禁用该队列，该端点 lane `ready` 恒 0；最坏批次下至少要 `instructionLanes + 2` 才收得下第一批。

容量在 fire 时预约，因为下一拍的操作数不可暂停：被接受的 lane 必须保证次拍一定能落进槽缓冲。两条队列的容量各看自己的 `cap`，不共享：一侧停住只钉住自己的队列，不会阻塞另一侧。SCHED 深度固定为 1，接受一条后需要空一拍才能再接受，即连续 SCHED 指令最快 1 条/2 周期。

`blocked(i)` 是「本批 lane 0..i 里已出现非法编码」：非法 lane 自身不 fire，其后所有 lane 一并被挡住以保持程序序。空组 `RUN` 的判定只看这批命令本身（`openGroup` 按 lane 序在这批命令上折叠），与本拍是否 fire 无关，所以反压把整批延后不会把排在开组写后面的 `RUN` 误报成空组 trap。

`qrdRoom(i)` 是 QRD 在途表余量：`qrdUsed + 本批已 fire 的 QRD 数 + 本条是 QRD <= qrdDepth`；QRD 槽在 accept 时分配而不是派发时（见 3.6）。

`frontendCanAccept` 必须同时考虑：

- CPU frontend reservation entry 是否充足；
- 指令所需 endpoint 的入口容量：GEMM/DMA 各看自己队列的 `admit`，SCHED 看暂存是否空闲；
- QRD 顺序表和读响应缓存是否有空位；
- 同一端点的一批 lane 合占同一份预约，容量按批计，不按指令条数计。

若实现第一版只支持每周期接受一条 Queen 指令，可以只允许一条 lane ready；外部接口形状仍保持多 lane。

可选提供：

```scala
val queueCapacity = Output(UInt(log2Ceil(cfg.frontendDepth + 1).W))
```

`queueCapacity` 表示当前周期最多还能接收的 Queen 指令数量，仅用于 Scalar Core 提前限制发射；各 lane 的 `ready` 才是最终握手条件。

### 3.4 Scalar source operand

接口形状与 Scalar Core/VPU 的 `reg_read` 总线逐位对齐（参考 `RvvCore` 的 `reg_read_valid[2N]`/`reg_read_data[2N]`）：**单个交织向量**，不是两个独立的 rs1/rs2 向量。

```scala
val regRead = Vec(2 * cfg.instructionLanes, Flipped(Valid(UInt(cfg.xlen.W))))
```

固定映射为：

```text
lane i 的 rs1 -> regRead(2*i)
lane i 的 rs2 -> regRead(2*i+1)
```

只有 valid、没有 ready：Queen 在 `inst.fire` 时已预留 entry，源数据必须无条件接收。

时序约束：

```text
cycle N:   inst(i).fire，Queen 锁存 inst/pc 并预留 request entry
cycle N+1: 所需 rs 端口 valid=1，Queen 将 data 写入已预留 entry
```

Queen 不得把 cycle N+1 的 rs 数据与新的 lane 指令错误配对。CPU 必须保证已 fire 指令的源数据在约定周期返回；Queen 应对所需 `rs.valid` 添加断言。

每类指令需要的源操作数如下：

| 指令 | rs1 | rs2 |
| :--- | :---: | :---: |
| `QWR2` | 必需 | 必需 |
| `QWR1` | 必需 | 不使用 |
| `QRD` | 不使用 | 不使用 |
| 本地 `FENCE` | 不使用 | 不使用 |
| SCHED `FENCE` | 必需，设备 mask | 不使用 |
| `WAIT_EVENT/WAIT_TIMELINE` | 必需 | 不使用 |
| `SIGNAL_TIMELINE` | 编码非 x0 时必需 | 不使用 |
| `SIGNAL_EVENT/TRACE_TAG` | 必需 | 不使用 |
| `POLL_EQ/ATOMIC_RMW` | 必需 | 必需 |

`SIGNAL_TIMELINE` 必须根据指令中的 rs1 index 是否为 `x0` 决定自增或显式赋值，不能根据返回 data 是否为 0 判断。

### 3.5 前端接收与退休

Queen frontend entry 至少保存：

```text
inst
pc
laneOrder
rs1Data
rs2Data
requiredRsMask
```

`inst.fire` 表示 Queen 已为该指令及其操作数预留不可撤销的存储空间。所需 rs 在下一周期返回后，该 entry 才能进入 decode/route 阶段。

- `QWR1/QWR2/QCTRL`：`inst.fire` 即退休；后端执行可以更晚发生。Queen 侧不为它们设 entry 或退休端口。
- `QRD`：`inst.fire` 只表示请求已进入 Queen。结果由 `asyncRd` 表达，**没有独立的退休通告**（3.8）。
- 同步非法编码不得进入 endpoint queue，由前端 `trap` 端口报告（3.9）。
- 后端异步错误不得回溯撤销已经退休的指令，通过 Queen fault 状态和中断上报——包括 QRD 读错误。

### 3.6 QRD 顺序表

已实现为 `QueenQrdTracker`。每个已接收 QRD 在顺序表中保存：

```text
pc
rdIndex
source      // 0=GEMM 1=DMA 2=SCHED（endpoint 3 映射为 2）
```

**不保存 `regAddr`**：同端点读响应必须按请求序返回（13.8 的设备硬义务），队头只需认来源即可配对，无需地址匹配或 tag。

**分配点在前端 `inst.fire`，不是派发点。** 否则一条排在 `WAIT` 后面的 GEMM QRD 会被后发的 SCHED QRD 超车，写回序就错了。一拍最多 `instructionLanes` 条 QRD 同拍 fire，按 lane 序压缩后多推入口，写索引前进 popcount。

Queen 可以同时向 GEMM、DMA 和 SCHED 发起多个读请求，但必须按 Queen 所接收的 QRD 请求顺序向 CPU 返回结果。三个来源各有一个深度 `qrdDepth` 的响应 FIFO 缓存早到响应，直到其成为顺序表头。目标为 VPU 的 QRD 由 Scalar Core decoder 直接送入 VPU，不进入 Queen QRD 顺序表。

准入为每条在途 QRD 预留一个响应槽，故 **Queen 侧 `resp.ready` 恒 1**，设备读响应不会被 Queen 反压。外部接口不需要 transaction ID，Queen 内部也不使用私有 sequence/tag。

### 3.7 异步 scalar GPR 写回

Queen 不提供每 lane 固定延迟 `rd`。QRD 成功结果使用：

```scala
class QueenAsyncRd(cfg: QueenConfig) extends Bundle {
  val addr = UInt(5.W)
  val data = UInt(cfg.xlen.W)
}

val asyncRd = Decoupled(new QueenAsyncRd(cfg))
```

握手约束：

- `asyncRd.valid=1 && asyncRd.ready=0` 时，addr/data 必须保持不变。
- 只有顺序表头 QRD 可以驱动 asyncRd。
- `rd=x0` 的 QRD 仍须执行寄存器读取及其副作用，但不产生 GPR 写入。
- 正常 QRD 在 `asyncRd.fire` 后从顺序表移除。
- `rd=x0` 不产生 asyncRd，Queen 内部直接出队，不向 CPU 发任何通告。
- QRD 读错误照常产生 asyncRd，但 `data` 是哨兵值 `0xdeadbeef`；同时记入 fault（kind=4，见第 9 章），不产生 trap。

### 3.8 没有标量退休端口

Queen **不提供** `qrdRetire` 之类的退休完成端口。CPU 侧只有 `inst`/`regRead`/`trap`/`asyncRd` 四条通路，与接入同一 Scalar Core 的 VPU（`RvvCore`）同形——后者的标量侧也只有 `async_rd_*`，没有退休通告。

理由：

- `QWR1/QWR2/QCTRL` 的退休点就是 `inst.fire`，Queen 侧没有它们的 entry，补一个退休端口不产生任何可观测差异。
- `QRD` 是唯一异步返回的指令，但它的结果**已经由 `asyncRd` 完整表达**：`addr` 就是 rd 索引，`data` 就是读值。再加一条退休端口只是同一个事件的第二个握手，`rdValid`/`rdIndex` 与 `asyncRd` 逐字段重复。
- `rd=x0` 这种「没有写回」的情形，需要的是 Queen 内部出队，不是 CPU 通告；读错误则照常写回哨兵值，让 CPU 侧那条 rd 的依赖能被清掉。
- 读错误是**异步**错误：指令早已退休、CPU 已经走过去，报一个带旧 pc 的同步 trap 无法精确恢复。因此它走 fault 汇总（kind=4）+ `faultIrq`，与设备执行错误同路。这也与 `RvvCore` 一致——它的后端异步错误走自己的 ROB `trap_flag` 与 CSR，不向 Scalar Core 报异步 trap。

代价（软件义务）：

- 软件失去「哪条读错了」的同步异常，必须读 SCHED `FAULT_*` 才知道；fault 只保留最新一条，不带 pc 归因。
- `rd=x0` 的纯副作用读完成后 CPU 收不到任何通告；SCHED 不提供可读的 idle 寄存器（`0x6C` 已删除，读回 `err=1`/`data=0`），确认全部完成要靠设备中断或 flush 的 `flushAck`。

顺序与容量保证不变：`asyncRd` 严格按 QRD 请求序、每周期至多一条；反压时表头与 `asyncRd` 都保持。基础版本不要求 transaction ID、hart ID 或 ROB token。

### 3.9 前端非法指令 trap

建议沿用单路 trap：

```scala
class QueenTrap(cfg: QueenConfig) extends Bundle {
  val pc    = UInt(cfg.pcWidth.W)
  val inst  = UInt(32.W)
  val cause = UInt(cfg.trapCauseWidth.W)
}

val trap = Output(Valid(new QueenTrap(cfg)))
```

同周期出现非法指令时，只接受并报告程序序最早的非法 lane；该 lane 之后的 lane 不得 fire。trap 为无 ready 的单周期接口，Scalar Core 必须能够无条件采样。

**trap 只由前端驱动**，cause 取值 1..8。异步错误一律走 fault + `faultIrq`，不占本端口——与 `RvvCore` 的 `trap_valid_o` 只接 frontend 同构。原 cause 9（`rdError`）已废止，读错误改走 fault kind=4。

`endpoint=2'b10`（VPU）送到 Queen 一律报 cause 4（`endpoint`）：Queen 没有 VPU 队列，收下就永远没有消费者。Scalar Core decoder 仍必须把 VPU 指令直发 VPU，报错只是让误路由立刻可见，不是正常通路。

### 3.10 CPU 中断与状态

Queen 对 CPU 输出一个 level-sensitive 中断：

```scala
val irq = Output(Bool())
```

```text
irq = faultIrq
```

fault 信息通过 SCHED endpoint 寄存器读取（当前 RTL 已外露为端口）。Queen 不再有通知计数：设备工作完成由设备自己的中断块上报。

建议另输出：

```scala
val idle = Output(Bool())
```

Queen idle 必须同时满足：

- CPU frontend 和 rs 等待 entry 为空；
- 所有 endpoint execution queue 为空；
- 没有 QRD、polling、atomic 或 DSA native response 在途；
- GEMM/DMA adapter 和设备均满足强 idle；
- 没有 flush/reset 流程在执行。

---

## 4. Queen 内部端点队列

### 4.1 两级结构

Queen 内部只接收 GEMM、DMA 和 SCHED 的指令，不包含 VPU command queue。已实现的三级结构：

1. **指令接收级**（`QueenDsaDecoder`）：接收 QWR/QCTRL，按 endpoint 分流并保持程序序；GEMM/DMA 各走一条**内存指令队列**（`QueenCmdQueueMem`），SCHED 走 1 级片上暂存。
2. **端点控制器**（`QueenEndpointCtrl`，GEMM/DMA 各一个）：整包寄存 + lane 游标，按 lane 序消费 `FENCE/WAIT_*/TRACE_TAG`，把队头连续的 QWR/RUN 切片转发给 adapter。条件未满足时只停本端点队头，其后 lane 不越过。转发切片按原序压缩到 lane 0 起，不改变相对顺序。
3. **派发 adapter**（`QueenDsaAdapter`）：把切片展开为设备 native beat，只处理 QWR/RUN。

GEMM/DMA 内存队列的外部可见契约：

```text
队列包      : 定长 32 字节；16 bit 包头 + 240 bit 载荷，最多 5 个槽
              槽宽只有 80（双操作数）与 48（单操作数 / 仅 rd）两种
              包头 bit 2k = 槽 k 有效、bit 2k+1 = 槽 k 类型（0 = 48、1 = 80），k = 0..4；bit[15:10] 恒 0
              槽 k 起始位 = 16 + Σ_{j<k} 槽宽(j)；有效位必须构成前缀，解析器在第一个无效槽处停止
基址/容量   : SCHED 0x70..0x73（QWR1 only）；Q_CAP_* = 0 → 队列禁用，该端点 lane ready 恒 0
              容量单位是包；基址 32 字节对齐
打包/封口   : 凑满、下一槽放不下、cnt == 5、剩余 < 48 bit、槽是 RUN 或 QRD → 当拍封口
              否则等满 SCHED 0x79 Q_PACK_TIMEOUT（两条队列共用，复位 8，0 = 不等待）后封口
提交边界    : 队列包含 RUN（funct3==3 && cmd==9）或 QRD（funct3==2）才算边界
              只有边界包的 B 响应返回后已提交写指针才推进；无边界包永不取指
读侧        : 在途读深度 cfg.queueReadOutstanding（默认 8，1..64），按包序取已提交包
              读回的包按槽序重新组装成前缀有效的 4-lane 组，组不跨包
写侧在途    : 封口后的 256 bit 包缓冲深度固定 2，与 cfg.queueWriteInflight（默认 2，1..16）解耦
写侧应答    : in.fire 即应答，CPU 侧退休点仍是 inst.fire；不等待总线响应
总线        : 与 poll/atomic 共用顶层一个 memAxi，经 QueenMemArbiter 两级仲裁
              队列流量固定 ID = queueAxiId = memInflightDepth + 1
flush       : 清全部指针与未发出的包；迟到响应按在途计数吞掉
              已握手过 AW 或 W 的那一笔必须把突发发完（否则从口会一直等 WLAST）
错误        : B/R resp != OKAY → fault kind=5/code 0（endpoint = 队列）
              基址未 32 字节对齐 / 容量越界 / cap > cmdRingDepth → kind=5/code 1（endpoint=SCHED）
```

SCHED 侧由 `QueenSchedCtrl` 按 lane 序执行：队头连续的 `QWR1/QWR2` 切片一拍并行执行，`QRD/SIGNAL_EVENT/SIGNAL_TIMELINE/TRACE_TAG` 各独占一拍（`TRACE_TAG` 消费时就地吐出一条 trace 记录），不建立执行队列。SCHED 寄存器映射已实现（第 15 章）；`POLL_EQ/ATOMIC_RMW` 由 `QueenMemMaster` 经系统内存主接口执行（第 8 章）。

配置寄存器位于 DSA 内部，Queen 不维护配置影子，也不生成配置快照。GEMM/DMA 的处理规则为：

```text
QWR1/QWR2:
    按 lane 序并行转发为目标设备的寄存器写，不受 credit 门控
    QWR2 是一条双地址写（reg0Addr/reg1Addr、data0/data1），不拆成两拍
    该端点 openGroup 置位

QCTRL RUN:
    独占一个 beat；设备在该 beat 上以 cmd.ready 告知能否接受，否则停等
    关闭当前配置组并启动设备
    该端点 openGroup 清零
    swTag 随启动命令透传（RUN 的 rs2）
```

已启动配置不被后续配置写修改，这一保证由设备的配置缓冲承担（见 5.6）。目标为 VPU 的 QWR 与启动命令由 Scalar Core decoder 直接送入 VPU，并不经过上述结构。

### 4.2 端点 entry

概念接口：

```scala
object QueenEndpointOp extends ChiselEnum {
  val QWR, RUN, FENCE, WAIT_EVENT, WAIT_TIMELINE, TRACE_TAG = Value
}

class QueenEndpointEntry(cfg: QueenConfig) extends Bundle {
  val op       = QueenEndpointOp()
  val pc       = UInt(cfg.pcWidth.W)
  val aux      = UInt(5.W)
  val operand0 = UInt(cfg.xlen.W)
  val operand1 = UInt(cfg.xlen.W)
}
```

该 entry 只用于 Queen 内部的 GEMM/DMA 派发队列，不携带配置快照：`QWR` 的 operand 是寄存器地址与数据，`RUN` 的 operand 是 `swTag`。物理上 GEMM/DMA 的队列项是内存里的 32 字节包（见 4.1），不按 entry 逐条存储；`pc` 不进队列项（`QueenDsaCommand` 无 `pc` 字段），仅 `QueenIssue`/`QueenTrap`/`QueenQrdEntry` 保留 `pc`。无论物理编码如何，必须保持以下顺序：

- 同一 GEMM/DMA endpoint 的 QWR/RUN/FENCE/WAIT/TRACE 严格按入队顺序执行。
- FENCE/WAIT 未完成时，后续 entry 不得越过。
- GEMM、DMA 与 SCHED 相互独立推进；SCHED 不做条件等待，因此不存在全局阻塞范围。

### 4.3 SCHED 暂存

SCHED 侧只承载就地执行的操作，不做条件等待：

```text
SIGNAL_EVENT
SIGNAL_TIMELINE
POLL_EQ
ATOMIC_RMW
TRACE_TAG(SCHED)
```

`FENCE`/`WAIT_EVENT`/`WAIT_TIMELINE` 的 `endpoint=SCHED` 为非法编码（见 `queenISA.md` 7.2、8、9）。暂存只有 1 个槽，进入后尽快执行并在完成时释放；因此连续 SCHED 命令最快 1 条/2 周期。需要完成顺序的场景应把 wait 放进消费者（GEMM/DMA）队列。

SCHED 的 fault 寄存器与恢复寄存器属于实时管理路径，任何时刻都可访问：既不被 GEMM/DMA 的 wait/fence 阻塞，也不依赖 SCHED 暂存是否空闲。

---

## 5. DSA 侧通用约束

### 5.1 Adapter 边界

Queen 的 GEMM/DMA endpoint adapter 属于 Queen Scheduler 集成边界，负责：

- 将 QWR 转发为设备寄存器写，将 RUN 转发为设备启动命令。
- 保持原生命令直到 ready 握手。
- 合成端点强 idle：本级无在途命令，且设备 `deviceIdle=1`。
- 实现 GEMM/DMA endpoint queue 处的 FENCE/WAIT/TRACE。

completion 与 fault **不经过 adapter**：设备直接回 `QueenTop`（5.4），由 Queen 统一应用硬件信号并记录故障。Queen 不做任务回收，也不维护 tag→sequence 映射。

GEMM 和 DMA 不需要理解 Queen 的 32-bit ISA 编码，只接收自身原生命令。VPU 不使用 Queen endpoint adapter。

### 5.2 命令接口

Queen 侧的派发 adapter（`QueenDsaAdapter`，每端点一个）把端点出口的整包**并行**展开为统一的 native 命令，一条指令对应一条 native 命令，`QWR2` 不再拆成两拍：

```scala
object QueenNativeOp extends ChiselEnum {
  val WRITE1, WRITE2, READ, RUN = Value
}

class QueenNativeCmd(cfg: QueenConfig) extends Bundle {
  val op       = QueenNativeOp()
  val reg0Addr = UInt(10.W)      // QWR1: inst[29:20]；QWR2: {inst[11],inst[29:25]}；RUN: 0
  val reg1Addr = UInt(10.W)      // WRITE2 时 = reg0Addr+1，由 Queen 保证；其它 op 为 0
  val data0    = UInt(cfg.xlen.W) // rs1；RUN 为 0
  val data1    = UInt(cfg.xlen.W) // rs2，仅 WRITE2 有效；其它 op 为 0
  val swTag    = UInt(cfg.xlen.W) // RUN 的 rs2；其它 op 为 0
}

val out = Decoupled(Vec(cfg.nativeWidth, Valid(new QueenNativeCmd(cfg))))
```

并行度 `nativeWidth` 由 `QueenConfig.nativeLanes` 决定，`0` 表示与上游 `instructionLanes` 对齐（默认 4），取值范围 `1..instructionLanes`。每个出口 lane 带独立 `Valid`，保留包内原始 lane 位置。

**beat 切分规则**（一个 beat = 一次 `out.fire`）：

1. 一个 beat 是包内 lane 的**连续切片**，按 lane 序，长度不超过 `nativeWidth`。
2. **只有 `QWR1/QWR2` 可以合并进同一个 beat**。切片内第一条有效 lane 是写时，beat 向后延伸穿过写与无效 lane，**停在第一条 `QCTRL`/`QRD` 之前**（不含它）。
3. **任何 `QCTRL`（含 `RUN`）或 `QRD` 独占一个 beat**：切片内第一条有效 lane 是它们时，beat 只含这一条命令。
4. 全无效的切片不占 `fire`，直接跳过。
5. 整包全部 beat 发完后才接受下一包；入口 ready 取当拍游标，故末个 beat fire 的次拍才拉高。

因此同端点一包内的多条 `RUN`（如 `[QWR,RUN,QWR,RUN]`，前端 openGroup 按 lane 序折叠后合法）会被切成多个 beat，设备不必仲裁同拍多启动。`RUN` 永远独占 beat ⟹ 该次启动的全部配置写都在更早的 beat 落进 shadow，设备在 `RUN` 当拍直接 dump shadow 即可，**不需要处理“同 beat 写进快照”**。

**流控只有一个 ready**。`out.valid` 不依赖任何设备信号，设备按 beat 内容给出 `out.ready`：

```text
纯写 beat        : ready 恒 1（硬义务，不得被忙闲或未完成回执反压）
RUN beat         : ready = 设备能否接受新 RUN（credit 与命令队列共同决定）
QRD beat         : ready = 设备自己的读处理能力（Queen 侧 resp.ready 恒 1，见 13.6）
```

Queen 侧不再有 `ready_start`/`ready_rd` 端口：前者的信息并入设备 `ready`，后者本来就是 Queen 自己读响应表的余量，由 Queen 在 QRD 准入侧管理，与设备端口无关。设备的 `ready` 可以依赖 beat 内容，但 Queen 的 `valid` 不依赖 `ready`，无组合环。

`READ` 已在 op 枚举中定义（设备须实现），但 QRD 顺序表落地前 adapter 不支持该编码，遇到即停等并触发仿真断言。`FENCE/WAIT/TRACE` 由 `QueenEndpointCtrl` 在本级之前消费（已实现，见 4.1）。

设备相关映射（`QueenNativeCmd` → `WorkerBeeCmd` 或 DMA 配置前端）属各端点 adapter 的剩余工作。

集成现状：`QueenTop`（`queen/scala/main/QueenTop.scala`）已例化 `QueenDsaDecoder`、两个 `QueenEndpointCtrl`、两个 `QueenDsaAdapter`、`QueenSchedCtrl`、`QueenSyncState` 与 `QueenQrdTracker`，外露 CPU 侧 `inst/regRead/trap/asyncRd`、两端点 native beat 与读响应、两端点 completion/wrErr/deviceIdle 输入、VPU completion 输入、三个端点的 trace 记录输出，以及 `idle/events/timelines/fault*/irq` 输出，是当前的 verilog 发射目标。SCHED 暂存出口已由 `QueenSchedCtrl` 内部消费，不再外露；顶层没有 `faultClear` 端口，清除走软件写 SCHED `0x00`。配置、同步与读回通路已用第 14 章的 `QueenDsaRegIf` 加一个假 DSA 整条闭环验证（指令 → beat → 寄存器 → start → 采样 → completion → event 置位 → `WAIT_EVENT` 解阻塞 → 后续配置下发；以及 QRD → 在途表 → 按序 `asyncRd`）。`POLL_EQ/ATOMIC_RMW` 与 flush 四相已接入该顶层；trace 记录只在派发口产生，下游记录流仍未定。

当 `valid=1 && ready=0` 时，整个 beat 的 payload 与各 lane `Valid` 必须保持不变。只有 `fire` 表示 DSA 已接受该 beat。

Queen 不得因为 DSA ready 暂时拉低而丢弃 RUN，也不得重复发送已经 fire 的命令。

### 5.3 强 idle

每个 GEMM/DMA 设备必须向 Queen 提供：

```scala
val deviceIdle = Input(Bool())   // QueenTop 视角：设备 → Queen
```

`deviceIdle=1` 必须同时表示：

- DSA 内部命令队列为空；
- 没有命令正在执行；
- 没有未完成的内存读写请求或响应；
- 没有尚未回传的 completion/fault。

仅 `cmd.ready=1`、设备输入 FIFO 为空或计算阵列停止均不能单独作为 idle。

Queen 侧的强 idle 分三层合成，`QueenTop.idle` 是三层之与：

1. 前端 `QueenDsaDecoder.idle`：两条内存指令队列的 `idle` 均为 1（队列空、无在途写/读、读侧无待解析包）、SCHED 暂存空、无待配操作数的 pending lane。
2. 每端点 `QueenDsaAdapter.idle = !active && deviceIdle`：本级整包已发完且设备强 idle。
3. 顶层 `idle = decoder.idle && gemmAdapter.idle && dmaAdapter.idle`。

completion 只有 valid、Queen 无条件接收，故不存在“Queen 侧未接收的 completion”这一项；设备仍须把未回传的完成计入自己的 `deviceIdle`。

### 5.4 Completion 与 fault

完成信息是**只有 valid 的单向通路**，Queen 无条件接收，不反压：

```scala
class QueenDsaCompletion(cfg: QueenConfig) extends Bundle {
  val swTag    = UInt(cfg.xlen.W)         // 设备在 start 当拍采样后原样带回
  val hwTag    = UInt(cfg.xlen.W)         // 设备自行填写
  val error    = Bool()
  val code     = UInt(cfg.faultCodeWidth.W)
  val hwSignal = new QueenHwSignal        // 见 7.1，设备在 start 当拍采样
}

val completion = Flipped(Valid(new QueenDsaCompletion(cfg)))
```

- 每端点每拍至多一条 completion；GEMM/DMA/VPU 可以同拍各回一条，Queen 必须同拍全部吸收（事件按位或、timeline 计数相加），不得丢任何一条。
- 设备决定自己能接受多少个 `RUN`，因此 `swTag/hwSignal` **必须由设备在 `start` 当拍采样走**，执行完毕后随 completion 回传。`QueenDsaRegIf` 不锁存这些字段，只在 `start` 当拍组合给出。
- trace 上下文只有两个 xlen 字段：`swTag` 是软件标记，来自设备公共区 `TRACE_TAG` 寄存器（`0x0A0`），也可由 `RUN` 的 `rs2` 非 0 值覆盖；`hwTag` 由设备自行填写，Queen 不规定其含义。两者未来由 Queen 侧统一做 trace 管理，当前 Queen 原样接收但不消费，协议与格式未定。**不设 pc 与 8-bit cmdTag**。
- Queen 不做任务回收，不维护 sequence/tag 映射，也不按 completion 顺序重排：`hwSignal` 的效果（置位/自增）与到达序无关。
- `error=1` 时 Queen 只保留**最新一条**故障 `{valid, kind, endpoint, code}`，并拉高电平 `faultIrq`，直到软件写 SCHED `0x00`。同拍多端点报错取低序号端点（GEMM=0，DMA=1，VPU=2）；同拍新错误优先于清除。故障不带 pc 归因——归因信息在 trace 上下文里。
- `error=1` 的 completion 不得携带有效目标（`hwSignal.enable=0`）。

### 5.5 Flush/reset（已实现）

flush 由 `QueenFlushCtrl` 执行，**三个触发源**汇聚成同一条恢复流程：

- 软件写 SCHED `0x01 RECOVER`（任意值）；
- `QCTRL FLUSH`（cmd=10，endpoint=SCHED）；
- CPU 侧 `flushReq` 端口。

两侧都是**四相 req/ack 握手**，时序同构：`req` 拉起后必须等 `ack` 拉起才能落下，`ack` 再随 `req` 落下。

```scala
// CPU 侧（Queen 为被请求方）
val flushReq = Input(Bool())
val flushAck = Output(Bool())
// 设备侧（Queen 为请求方），GEMM/DMA 各一套
val gemmFlushReq = Output(Bool())
val gemmFlushAck = Input(Bool())
val dmaFlushReq  = Output(Bool())
val dmaFlushAck  = Input(Bool())
```

执行顺序：

1. **入口拍**：在途 QRD 表全部 entry 标记为 dummy；此后前端进入「接受并丢弃」。
2. **设备握手**：同时拉起两路 `flushReq`，等两路 `flushAck` 都为 1 后落下 `flushReq`，再等两路 `flushAck` 都为 0。
3. **排空**：等 Queen 内部与设备全部回到 idle（见下）。
4. **静默窗**：再等 `cfg.flushQuietCycles`（默认 8）拍**无扰动**。任何扰动都重新计数：CPU 又 fire 了任何指令（含 QRD）、迟到 completion 到达、总线响应到达。若排空条件重新失效则退回第 3 步。
5. **清状态**：event/timeline 清零、fault 清除、openGroup 清零。
6. **回 CPU ack**：拉起 `flushAck`，等 `flushReq` 落下后再落下 `flushAck`。内部触发（RECOVER/FLUSH）没有 sys req 可等，`flushAck` 只有一拍。

**`flushReq` 是 sys 级广播**：sys 把它发给很多模块，收齐所有 `flushAck` 后才落下。因此 `flushReq` 可能远高于 Queen 自己的排空时间，**整个 req 有效期间 Queen 都必须停在 flush 态**（第 1–6 步的行为持续生效，`flushing` 电平不落），不能排空后就恢复派发。顶层 `idle` 在此期间恒 0。

**为什么需要静默窗**：flush 对 CPU 是异步过程（可能由中断触发），CPU 在 flush 期间仍可能向 Queen 发 QRD。接受并丢弃保证这些读不会挂死（立刻回 dummy），但 Queen 不能把「刚好排空」当作「CPU 已经安静」——必须观察到一段连续无新指令的窗口才回 ack。

flush 期间（`flushing` 电平有效）的行为：

- **前端接受并丢弃**：合法指令照常 `fire`（CPU 不 stall），但不入内存指令队列、不入 SCHED 暂存、不派发。非法指令仍报 trap。
- **QRD 回 dummy**：在途表里的读以及 flush 期间新接收的读，一律以 `asyncRd` 回 `data=0xdeadbeef`（`rd=x0` 则不回写），不记 fault，不等设备响应。旧响应被排空丢弃。
- **DSA 侧队列全丢**：两条内存指令队列的 `awptr/cwptr/rptr/reqPtr` 归零、未发出的包丢弃（已开头的那一笔写突发必须发完），端点控制器/adapter/SCHED 控制器/循环控制器的整包寄存清零，polling 状态机与循环执行态中止。
- **迟到 completion 丢弃**：不置同步状态、不记 fault。
- **内存事务不可撤销**：只停发新请求，等已发出的响应回来。
- `idle` 端口在 flush 期间为 0。

`flushAck` 拉起只能在以下条件全部满足后产生：

- 前端两条内存指令队列全空（含在途写/读与读侧待解析包）、SCHED 暂存空、无 pending lane；
- 两个端点控制器与两个 adapter 无在途整包；
- SCHED 控制器空闲且 polling 状态机已中止；
- 在途 QRD 表空且三个响应 FIFO 空；
- polling/atomic 在途表空；
- 两设备 `deviceIdle` 为 1；
- 以上条件连续成立且**无任何扰动**满 `flushQuietCycles` 拍。

设备侧义务（实现不在本文范围内）：收到 `flushReq` 后必须丢弃已收未执行的命令、终止或等完运行中工作、不再产生属于旧 context 的 completion，然后才能回 `flushAck`；不支持安全 abort 的 DSA 必须等当前工作自然结束。`flushAck` 落下前不得开始新工作。flush 后 credit 必须与 Queen 重新对齐；**寄存器不由 flush 复位**，只有 reset 才复位（13.8）。

**软件义务**：flush 期间 CPU 可以继续发指令（接受并丢弃，QRD 立刻回 `0xdeadbeef`，不会挂死），但**持续不间断地发射会让静默窗永远重新计数、flush 永不完成**。软件最终必须安静下来；判别恢复是否结束看 QRD 是否还回 `0xdeadbeef`，sys 侧则看 `flushAck`。

### 5.6 配置流控与配置组

配置寄存器归设备所有。`RUN` 独占 beat（5.2），设备在该 beat 上用 `out.ready` 告知能否接受新启动；纯写 beat 恒可收，`QRD` 只被读响应通路反压（见 13.6）。Queen 侧**没有独立的 `ready_start` 端口**，`out.valid` 也不依赖设备信号。

- `RUN` beat 的 ready 由设备的 credit 与命令队列共同决定：credit 大于 0 且队列可收时为 1。Queen 只看这一位，不读 credit 计数、不另设计数器。
- credit 计数是设备内部量，不外露为寄存器；归还点由设备自定（见 13.7）。
- `RUN` 被设备接受即占用一个 credit；ready 为 0 时该 beat 在派发级停等，该端点后续指令按程序序等待，另一端点不受影响。
- 同一端点的 beat 是按序流且每个 `RUN` beat 只含一条 `RUN`，credit 只会被 Queen 自己发出的 `RUN` 占用，因此电平检查无竞争。
- openGroup 为 0 时的 `RUN` 是非法指令，在前端报 trap。
- 第一版不把设备 ready 纳入前端准入判定：派发级停等即可，每端点自己的内存指令队列已容得下单侧停顿。

设备侧义务（实现不在本文范围内）：`RUN` 被接受后，后续 `QWR` 不得改变该 `RUN` 已提交的配置；要重叠配置准备与执行，设备需自行保证这一点（通常需要双缓冲）；flush/reset 后 credit 必须与 Queen 重新对齐。

---

## 6. DSA 端点接口

Queen 只定义**一套**端点协议。GEMM、DMA、VPU 都必须遵守它，Queen 不为任何具体设备的原生接口做适配。设备原有的命令流或描述符接口如何映射到本协议，属设备侧实现，照做清单见 13.10。

### 6.1 端点适用性

| 端口 | GEMM | DMA | VPU | 说明 |
|---|---|---|---|---|
| `cmd`（配置 beat） | 必须 | 必须 | **无** | VPU 的配置与启动由 Scalar Core decoder 直接派发，不经 Queen |
| `resp`（QRD 读响应） | 必须 | 必须 | **无** | 同上 |
| `wrErr` | 必须 | 必须 | **无** | 同上 |
| `deviceIdle` | 必须 | 必须 | **无** | Queen 不为 VPU 合成 idle |
| `flushReq`/`flushAck` | 必须 | 必须 | **无** | VPU 的恢复由 sys 广播自行处理 |
| `completion` | 必须 | 必须 | **必须** | VPU 唯一已实现的入 Queen 通路（同步查询见 6.5，仍 TBD） |

VPU 的指令顺序、WAIT 阻塞与自身写回/退休协议由 VPU 保证。`endpoint=2` 的指令若到达 Queen 前端即报非法指令（cause 4）——Queen 没有 VPU 队列可入。

**VPU 排空是设备侧义务，不是硬件保证**：Queen 没有 `vpuDeviceIdle`，也没有 VPU flush 握手，因此 flush 完成不代表 VPU 已空。VPU 必须自行保证 flush 期间不再产生属于旧 context 的 completion；Queen 只保证 flush 期间到达的 VPU completion 被丢弃（不置同步状态、不记 fault）。VPU completion 的 `error/code` 与 GEMM/DMA 同权进入 fault 汇总（endpoint=2），是否使用由 VPU 自行决定。

### 6.2 通用协议义务

以下对 GEMM/DMA 全量适用；VPU 只适用 completion 相关条目。

1. `QWR1/QWR2` 逐条落进设备配置前端，地址与数据原样透传。Queen 不维护任何设备命令的影子副本。
2. `RUN` 是启动命令。设备在 `RUN` 被接受（`start`）当拍采样 `swTag` 与 `hwSignal`，完成时随 completion 回传。
3. 同一配置组的寄存器写与启动不得与其它配置组交错。`RUN` 独占 beat，故设备在 `RUN` 当拍直接 `live := shadow` 即正确。
4. `QRD` 读设备配置与状态寄存器，读请求不得越过同端点此前的配置写，响应必须按同端点请求序返回（13.8 硬义务）。Queen 不缓存配置值。
5. 执行错误由设备汇总进 completion 的 `error/code` 直接回 Queen，不经 adapter。
6. 设备在 `RUN` beat 上以 `cmd.ready` 告知能否接受，Queen 按 5.6 只对该 beat 停等。
7. `FENCE`/`WAIT_*`/`TRACE_TAG` 在 Queen 的端点派发点消费，**永不下发给设备**。设备不需要理解这些编码。条件满足前不得向设备发送后续 `QWR` 或 `RUN`。

`TRACE_TAG` 被消费的那一拍，Queen 在对应端点的 trace 端口吐出一条记录：

```scala
class QueenTraceRecord(cfg: QueenConfig) extends Bundle {
  val swTag = UInt(cfg.xlen.W)   // 取自该条指令的 rs1
  val hwTag = UInt(cfg.xlen.W)   // 当前恒 0，预留给未来 trace 管理
}

val gemmTrace  = Valid(new QueenTraceRecord(cfg))
val dmaTrace   = Valid(new QueenTraceRecord(cfg))
val schedTrace = Valid(new QueenTraceRecord(cfg))
```

三个端口独立、无 ready，三个端点可同拍各吐一条。记录流本身的协议与格式仍未定（TBD）；当前 Queen 只保证在正确的派发点产生正确的 `swTag`，不保证下游有人消费。

### 6.3 强 idle

`deviceIdle` 必须是强 idle（5.3），不能只等于设备的 `busy=0` 或输入 FIFO 空。至少覆盖：

```text
设备命令队列空、没有正在执行的工作
没有未消费的设备内部响应
没有尚未结束的内存请求/响应
没有尚未回传 completion 的已完成工作
```

adapter 侧「没有待发送的配置写/启动/读命令」由 Queen 自己的 `QueenDsaAdapter.idle` 覆盖，不占设备义务。

### 6.4 CPU 感知完成的两条通路

Queen **不提供完成通知机制**：没有 notify pulse，没有四来源 COUNT/ACK/PENDING/ENABLE，ISA 也没有 notify 位。

- **单引擎完成**：设备在产生 completion 的同一时刻置自己的 `INT_RAW`（13.1 的 `0x60` 块）并拉 `irq`，CPU 读 `INT_STATUS` 判来源、写 1 清除。需要计数时用设备私有的完成计数寄存器。
- **跨引擎条件**：硬件完成源置位 event / 自增 timeline，`WAIT_*` 在硬件里阻塞派发；需要 CPU 可见时读同步状态。

设备本来就知道自己何时完成，Queen 再复制一套四来源计数是重复机制；`FENCE/WAIT` 是派发屏障，其完成对 CPU 本应透明。`POLL_EQ`/`ATOMIC_RMW` 同样不产生 CPU 可见通知，代价与软件义务见第 8 章。

### 6.5 VPU 同步资源查询

VPU 后端队列中的 WAIT 只读 Scheduler event/timeline，不修改资源。建议使用可持续查询的只读接口：

```scala
class QueenSyncQuery extends Bundle {
  val isTimeline = Bool()
  val id         = UInt(5.W)
}

class QueenSyncValue extends Bundle {
  val eventBits     = UInt(32.W)
  val timelineValue = UInt(32.W)
}

val vpuSyncQuery = Flipped(Valid(new QueenSyncQuery))
val vpuSyncValue = Output(new QueenSyncValue)
```

接口方向以 Queen 为视角：query 由 VPU 输入 Queen，value 由 Queen 返回 VPU。基础版本可以定义为同周期组合查询。VPU 队头 WAIT 在未满足时每周期保持相同 query。若物理实现需要寄存器化查询，必须保证 response 与 query 对齐，并由 VPU 保持 WAIT，不得将查询延迟误认为条件满足。

同周期 signal 与 query 的可见性必须固定。建议定义为：本周期 signal 更新在时钟沿提交，所有 endpoint 从下一周期开始观察新值。

**该查询接口当前未在 RTL 实现**，只作为契约位置保留；VPU 侧集成时按本节形状实现。

---

## 7. Scheduler 同步资源接口

Scheduler 内部维护 event/timeline（RTL 为 `QueenSyncState`），有三个更新源：硬件完成源（completion 的 `hwSignal`）、软件源（`SIGNAL_EVENT/SIGNAL_TIMELINE`，由 `QueenSchedCtrl` 每拍发一条 `QueenSyncWrite`），以及事件区总线从口的远端置位源（`QueenEventSlave`，每拍至多一条）。GEMM/DMA 的 `QueenEndpointCtrl` 直接读取内部资源做 `WAIT_*` 判定；VPU 通过第 6.5 节接口查询。

软件源语义：

- `SIGNAL_EVENT`：`inst[25]` 为 set/clr，`aux[4:0]` 为组号，`rs1` 为 mask。**同一 bit 上软件清除与置位同拍冲突时置位优先**（逐位）：`events(g) := (events(g) & ~swClr) | hwSet | swSet | remoteSet`。
- `SIGNAL_TIMELINE`：`rs1` 索引为 `x0` 时自增，否则赋值。软件自增与三端点硬件自增同拍按次数累加；显式赋值同拍优先于硬件自增（软件协议禁止对同一 timeline 混用赋值与硬件自增）。
- **显式赋值不得回退**：`(int32_t)(新值 - 当前值) < 0` 时该拍抑制赋值，并报 fault（kind=2、code=timeline ID）；同拍硬件自增仍生效。

远端置位源语义（顶层 APB4 从口 `eventApb`，RTL 为 `QueenEventSlave`）：

- 只解码 `0x40..0x5F`（事件组 0..31），`PWDATA` 按位作为**写 1 置位**掩码，`PSTRB` 未覆盖的字节按 0 处理；`PREADY` 恒 1，访问在 access 相位当拍生效。
- 远端源**只能置位**：写 0 的位不改变任何状态，不能清除事件。清除仍只有 `SIGNAL_EVENT`（clr）与 flush 两条通路。
- 与本地清零同拍时逐位「置位优先」，与硬件/软件置位同拍按位或；与软件清零互不覆盖。
- 读访问与 `0x40..0x5F` 以外的写访问不产生任何副作用，并在 access 相位回 `PSLVERR`。
- 事件窗口的本地读通路不变：`QRD endpoint=SCHED` 读 `0x40..0x5F` 仍由 `QueenSchedCtrl` 就地应答。

建议内部只读视图（RTL 中由 `QueenSyncState` 模块的 `events/timelines` 输出承载）：

```scala
class QueenSyncView(cfg: QueenConfig) extends Bundle {
  val events    = Vec(cfg.eventGroupCount, UInt(32.W))
  val timelines = Vec(cfg.timelineCount, UInt(32.W))
}
```

如果资源数量导致广播成本过高，可以改为每 endpoint 独立 query port，但必须满足：

- 查询不会消费或修改资源；
- 多 endpoint 查询不能相互阻塞到形成队头死锁；
- signal 更新和 wait 查询具备确定的同周期顺序；
- fault/flush 后旧 context 的 wait 不得观察到重分配资源的新值。

软件读通路已落地：`QRD endpoint=SCHED` 读 `0x40..0x5F EVENT[0..31]` 与 `0x60..0x67 TIMELINE[0..7]`，由 `QueenSchedCtrl` 就地把只读视图 mux 成读响应，完整映射见第 15 章。该通路与 GEMM/DMA 队列独立，不被它们的 WAIT/FENCE 阻塞。

### 7.1 硬件完成信号源

除 `SIGNAL_EVENT/SIGNAL_TIMELINE` 外，GEMM 和 DMA 的完成也可以更新 event/timeline。建议接口：

```scala
class QueenHwSignal extends Bundle {
  val enable    = Bool()
  val isTimeline = Bool()
  val group     = UInt(5.W)   // event 组
  val mask      = UInt(32.W)  // event mask
  val timeline  = UInt(3.W)   // timeline ID
}

// 作为 QueenDsaCompletion.hwSignal 字段随 completion 回传（见 5.4），
// 不单独开一条通道，避免目标与完成事件之间出现顺序歧义。
```

约束：

- 目标由设备在 `start`（`RUN` 被接受）当拍从公共契约区 `0x080/0x081` **采样**进该次工作，并随该次工作的 completion 回传；Queen 不保存配置副本，也不在完成时重新读取设备寄存器，避免与后续配置写竞争。
- 设备侧义务：`start` 当拍采样 `HW_SIGNAL_TARGET/HW_SIGNAL_MASK`（位排布见 13.2）与 `swTag`，完成时原样回传。设备能接受多少个 `RUN` 由设备自己决定，故采样责任在设备侧；`QueenDsaRegIf` 只组合给出当前值，不锁存。DSA 不需要理解 event/timeline 语义。
- 采样发生在 `RUN` 被接受时；credit 归还点由设备自定，两者不必是同一事件。
- 硬件信号在 completion 到达 Queen 的当拍应用（Queen 无条件接收）。置位与自增与到达序无关，故 Queen **不做**乱序重排或前序缓存。
- 硬件源只能置位 event 和自增 timeline；清除与赋值仅由软件指令完成。
- GEMM/DMA/VPU 同拍各回一条 completion 时，event 按位或合并、timeline 计数相加，三条都不得丢失。
- 更新路径独立于 GEMM/DMA 命令队列的阻塞状态，任何端点等待期间仍要能应用。
- flush/reset 后，尚未应用的硬件信号一律作废，不得更新新 context 的资源。
- 硬件信号供 `WAIT_*` 使用，不产生 CPU 可见事件；CPU 感知完成靠设备自己的中断。

---

## 8. 系统内存主接口（已实现）

Queen 需要一个系统内存主接口，同时承担三件事：执行 `POLL_EQ` 与 `ATOMIC_RMW`（`QueenMemMaster`），以及两条 GEMM/DMA 内存指令队列的写入与取指（`QueenCmdQueueMem` ×2）。三者经 `QueenMemArbiter` 汇聚到顶层**一个** AXI4 主口 `memAxi`。该接口不属于 GEMM/DMA 命令接口，也不属于 VPU 旁带接口。

```scala
object QueenMemOp extends ChiselEnum {
  val READ, ATOMIC_ADD, ATOMIC_CLR, ATOMIC_SET, ATOMIC_SWAP = Value
}

class QueenMemReq(cfg: QueenConfig) extends Bundle {
  val op      = QueenMemOp()
  val address = UInt(cfg.xlen.W)
  val operand = UInt(32.W)
}

// QueenTop 端口
val memAxi = master(Axi4(cfg.memAxiConfig))
```

`QueenConfig.memAxiConfig`：`addressWidth = 32`、`dataWidth = memDataBits`（默认 **256**，可选 32/64/128/256/512/1024）、`idWidth = memIdWidth = log2Ceil(memInflightDepth + 2)`、`useAtop = extAtomic`；region/lock/cache/qos/prot 一律不带。ID 分配：读与内部读-改-写用 **0**，原子事务用「槽号+1」（`1..memInflightDepth`），指令队列的写与取指共用固定 ID `queueAxiId = memInflightDepth + 1`。

### 8.1 两级仲裁（`QueenMemArbiter`）

| 主口 | 优先级 | 事务形态 |
|---|---|---|
| 0 = `QueenMemMaster`（poll/atomic） | **严格最高**（D-3/D-21） | 单拍 32 位窄访问，`len=0`/`size=2` |
| 1 = GEMM 队列 | 与 DMA 队列轮询 | 写：32 字节包；读：一次一包 |
| 2 = DMA 队列 | 同上 | 同上 |

- AW 与 AR 各有独立的轮询偏好寄存器：队列流量之间每发一笔就换边；`QueenMemMaster` 有请求时永远先给。
- **不加硬件保底**（D-21）：一条长 `POLL_EQ` 会压住两条队列的写与取指，`POLL_INTERVAL` 下限由软件保证（见 `queenISA.md`）。
- `W` 必须跟随 `AW` 的发出顺序：用一条发出序 FIFO（`awOrder`）决定当前 W 归属。
- 响应路由：`b.id`/`r.id == queueAxiId` 的响应按发出序 FIFO（`bOrder`/`rOrder`）回原队列；其余 ID 整段交给 `QueenMemMaster` 自己按 ID 路由。队列命令登记不下（响应路由 FIFO 满）时不出 `AW`/`AR`。
- 一笔读有多拍 R，只有最后一拍才把 `rOrder` 的路由记录用完。

### 8.2 访问形态与 ID

poll/atomic 侧：

- 全部是单拍 32 位窄访问：`len = 0`、`size = 2`（4 字节）、`burst = INCR`；W 的 `strb` 只置位目标 32 位 lane 对应的 4 个字节，读回数据也只取该 lane，不误伤相邻 32 位。
- R/B 响应 `resp != OKAY` 即记为该笔事务的错误。

队列侧：

- 一包 32 字节，`beats = ceil(32 / (memDataBits/8))`（`memDataBits = 256` 时 1 拍）；`size = log2Ceil(min(beatBytes, 32))`、`burst = INCR`、W 的 `strb` 只覆盖该包实际字节。
- 地址 = `Q_BASE_* + (包序号 << 5)`；包序号在 `Q_CAP_* - 1` 处回绕。
- 写命令的 `W` 等 `AW` 握手后的下一拍才发（AXI 禁止 `WVALID` 依赖 `AWREADY`），因此 AW/W 配对恒一一对应。
- 在途写上限 `cfg.queueWriteInflight`（默认 2，`1..16`），在途读深度 `cfg.queueReadOutstanding`（默认 8，`1..64`，按包序取已提交包，不乱序预取）。

ID 与退休：

- 读（`POLL_EQ`）与内部读-改-写的读/写固定用 **ID 0**，靠 AXI「同 ID 按序返回」用发出序 FIFO 配对。
- `extAtomic = true` 时每笔原子事务用**唯一 ID = 在途表槽号 + 1**。槽在整笔退休前不复用，因此多笔在途原子不会共用 ID，也不会与在途非原子事务撞 ID（AXI5 对原子事务 ID 的两条硬约束）。
- 响应按 ID 归槽，**退休严格按请求序**：`rdData`/`err` 只在队头条目完成的那一拍给出。因此排在 `POLL_EQ` 之前的 `ATOMIC_RMW` 必然先于它生效，顺序无需额外握手。
- 同地址保护：在途表里更早的同地址条目未完成前，后发的同地址命令不发。
- AW/W 配对：一笔写只要有一个通道已握手，就先把另一个通道发完，期间不再发别的写命令（AXI4 要求 W 数据跟随 AW 地址顺序）。
- 允许 `cfg.memInflightDepth`（默认 **8**）笔 poll/atomic 在途；每槽同时最多一笔总线事务，故 outstanding 不超过 `memInflightDepth`；表满或 flush 期间 `req.ready` 拉低。响应侧 `r.ready`/`b.ready` 恒 1（准入已为每笔在途事务预留响应槽）。

原子路径（`QueenConfig.extAtomic`，例化时决定）：

- `true`：`ATOMIC_RMW` 编码成 AXI5 ATOP 事务交外部执行。`ADD = 0x10`、`CLR = 0x11`、`SET = 0x13`（AtomicStore，只需 B 响应）、`SWAP = 0x30`（AtomicSwap，除 B 外 R 通道带回原值；原值只用于判定该笔完成，不回 CPU）。
- `false`：Queen 自行「先读后写」——先发 READ，回数据后按 op 计算再发 WRITE；`SWAP` 不需要旧值，直接发 WRITE。**这条路径不是原子的**，软件须保证目标地址在 RMW 期间不被其它主机并发写。

两条指令的执行语义不同：

- `POLL_EQ` **只阻塞本队列队头**：发出 READ 后等响应，相等则消费该命令并放行后续，失配则等 `POLL_INTERVAL` 拍再重读。期间本队列不执行任何其它命令（与 `WAIT_EVENT` 同构），另一条队列与 SCHED 端点照常推进。
- `ATOMIC_RMW` **发出即放行**：只占用一个在途槽，不等待响应，因此 8 个槽才真正被用到。响应只用于检错。

约束：

- 地址必须 4-byte 对齐；未对齐不发请求，直接产生 kind=3/code=1 的 fault（endpoint 为实际发出该命令的端点）并消费该命令。
- `POLL_EQ` 比较失败后必须等满本队列的 `POLL_INTERVAL`（SCHED `0x02+2*q`，复位 8）拍才能再次发 READ。
- `POLL_TIMEOUT`（SCHED `0x03+2*q`，复位 **0 = 禁用**）给出一条 `POLL_EQ` 的最大 cycle 数：启动时装载、持有本队列队头期间逐拍递减。到 0 报 kind=3/code=2 的 fault 并**中止该命令、放行本队列队头**。若超时瞬间还有 READ 在途，必须等它回来才放行——`rdData` 按请求序在退休时给出，提前放行会让这笔迟到的读结果先于下一条 `POLL_EQ` 的读到达并被比较器误用。超时后不再发新 READ。**是否 flush 由软件决定**，硬件不自动恢复。
- ATOMIC 操作必须映射为平台真正支持的原子事务；普通 read-modify-write 序列不能冒充与 CPU/cache 一致的 atomic。
- 总线 error（R/B `resp != OKAY`）在 poll/atomic 侧产生 kind=3/code=0 的异步 fault（endpoint 为实际端点），在队列侧产生 **kind=5/code 0**（endpoint = 队列）。
- **在途事务不可撤销**：flush 只能停止发新命令；未发出的条目直接退休，`rdData`/`err` 在 flush 期间全部抑制，已发出的事务等响应回来后照常收下。队列侧 flush 额外清全部指针、未发出的项丢弃、迟到响应按在途计数吞掉；**已握手过 AW 或 W 的那一笔必须把突发发完**，否则从口会一直等 `WLAST`。

**两条队列共用一个 `QueenMemMaster`**：请求经 `RRArbiter(QueenMemReq, 2)` 轮询进入，`rdData`/`err` 按请求序在退休时给出，一条归属 FIFO（`pollOwner`）记录每笔请求的发出端点并把结果交回该端点的同步执行点。

**软件义务**：`POLL_EQ` 只挡住本队列，清 fault 的 `QWR1 endpoint=SCHED 0x00` 不受未完成的 `POLL_EQ` 影响。需要保证本队列可继续推进时配置本队列的 `POLL_TIMEOUT`，超时中止后队头即放行。

---

## 9. Fault 接口与恢复

所有异步错误汇总为持久 fault 状态，**只保留最新一条**：

```scala
class QueenFault(cfg: QueenConfig) extends Bundle {
  val kind     = UInt(cfg.faultKindWidth.W)  // 默认 3 bit
                             // 0=设备执行错误 1=配置写非法地址 2=timeline 显式回退
                             // 3=polling/atomic 内存错误 4=QRD 读错误 5=指令队列
  val endpoint = UInt(2.W)   // GEMM=0, DMA=1, VPU=2, SCHED=3
  val code     = UInt(cfg.faultCodeWidth.W)
}
```

fault 汇总必须满足：

- fault 状态保持到软件写 SCHED `0x00`、flush 清状态或 reset；
- faultIrq 为 level-sensitive，等于 fault valid；
- 新到达的错误覆盖旧记录；同拍新错误优先于软件清除；
- 同拍多源按固定优先级取一条：`completion(GEMM) > completion(DMA) > completion(VPU) > wrErr(GEMM) > wrErr(DMA) > wrErr(SCHED) > 内存错误 > QRD 读错误 > timeline 回退 > 队列总线错误(GEMM) > 队列总线错误(DMA) > 队列配置非法(GEMM) > 队列配置非法(DMA)`；
- `code` 的含义由 `kind` 决定：kind=0 时原样透传设备私有码，kind=1 时为 0，kind=2 时为 timeline ID，kind=3 时 0=总线错误、1=地址未对齐、2=`POLL_EQ` 超时；kind=4 时恒 0（设备只回一个 err 位，没有更多码），endpoint 为读来源；**kind=5 时 0=队列访存总线错误、1=队列基址/容量配置非法**，endpoint 0/1 指 GEMM/DMA 队列、3 指配置类。Queen 不瓜分设备码空间；
- 队列 `cfgErr` 是电平，**只在其上升沿报一次**，否则软件永远清不掉这条 fault；
- 不带 pc/sequence 归因：命令级归因信息在 completion 的 trace 上下文（`swTag/hwTag`）里，由未来的 Queen trace 管理消费；
- fault 管理寄存器访问不受 endpoint WAIT/FENCE 阻塞；
- `error=1` 的 completion 不得携带有效硬件信号目标，故失败工作不会发布 event/timeline 成功状态。

恢复控制应通过 SCHED 实时管理寄存器触发，再转换为内部 endpoint flush/reset。恢复寄存器路径不得进入可能被冻结的普通 endpoint command queue。

---

## 10. Reset 与不可撤销边界

复位后：

- 所有 frontend、QRD、endpoint 和 native adapter 队列为空；
- 设备配置寄存器使用寄存器表规定的复位值，Queen 侧 openGroup 清零、credit 与设备重新对齐；
- event/timeline 与 fault 状态按 ISA/寄存器规范复位；
- irq 拉低；
- 不存在旧 context completion。

不可撤销边界为 `inst.fire`：Queen 已经为请求和所需操作数预留空间，Scalar Core 不得通过普通 pipeline flush 撤销该请求。只有显式 Queen flush/reset 协议可以终止未完成工作。

如果未来 Scalar Core 允许投机发射 Queen 指令，则必须在 issue payload 中增加 epoch/kill token，并重新定义所有副作用提交点；V2 基础接口不支持投机接收。

---

## 11. 建议 QueenConfig 参数

```scala
case class QueenConfig(
  instructionLanes: Int,
  nativeLanes: Int = 0,
  frontendDepth: Int,
  qrdDepth: Int,
  cmdRingDepth: Int = 32,
  queueReadOutstanding: Int = 8,
  queueWriteInflight: Int = 2,
  memInflightDepth: Int = 8,
  memDataBits: Int = 256,
  extAtomic: Boolean = false,
  xlen: Int = 32,
  pcWidth: Int = 32,
  addressWidth: Int = 32,
  timelineCount: Int = 8,
  eventGroupCount: Int = 32,
  faultCodeWidth: Int = 8,
  faultKindWidth: Int = 3,
  trapCauseWidth: Int = 8
)
```

elaboration 阶段至少检查：

- `instructionLanes >= 1`（一包最多 5 个槽，槽宽只有 80/48 bit，与 lane 数无关）；
- `nativeLanes >= 0` 且派生的 `nativeWidth`（0 表示等于 `instructionLanes`）落在 `1..instructionLanes`；
- 所有 depth >= 1，`cmdRingDepth >= 2`，`queueReadOutstanding` 落在 `1..64`，`queueWriteInflight` 落在 `1..16`；
- `xlen == 32`（数据通路固定 32 位）；
- `timelineCount == 8`（`hwSignal.timeline` 为 3-bit）；
- `eventGroupCount == 32`（`hwSignal.group` 为 5-bit）；
- `memDataBits` 取 32/64/128/256/512/1024 之一；
- `addressWidth <= xlen`；
- `faultKindWidth >= 3`（当前定义 kind 0..5）；fault/trap 字段足以覆盖寄存器规范。

当前 RTL 的 `QueenConfig` 已实现：

- `qrdDepth = 16`（`require(qrdDepth >= 1)`）：**系统内 QRD 总数上限**（已 accept 未执行 + 执行中 + 已应答未退休），也是每个来源响应 FIFO 的深度；深度不必是 2 的幂（物理索引用 `% qrdDepth` 取槽，与计数寄存器分离）。
- `cmdRingDepth = 32`（`require(cmdRingDepth >= 2)`）：**每端点内存队列的包数上限**（每包 32 字节，默认 1 KB）；软件配的 `Q_CAP_*` 不得超过它。队列本体在系统内存，片上只有槽缓冲、256 bit 打包累加器、封口后的包缓冲（深度固定 2）、在途写表与读包缓冲。
- `queueReadOutstanding = 8`（`require(1..64)`）：单条队列同时可挂在总线上的读笔数；读侧包缓冲深度与仲裁器 `rOrder` 深度随之放大。
- `queueWriteInflight = 2`（`require(1..16)`）：单条队列同时可挂在总线上的写笔数；只放大 B 响应配对 FIFO 与仲裁器 `bOrder`/`awOrder`，不放大封口后的包缓冲。
- `memInflightDepth = 8`（`require(memInflightDepth >= 1)`）：`QueenMemMaster` 在途表槽数，即同时可接受的 `POLL_EQ`/`ATOMIC_RMW` 请求数上限；派生 `memIdWidth = log2Ceil(memInflightDepth + 2)`、`queueAxiId = memInflightDepth + 1`。
- `memDataBits = 256`：AXI4 数据位宽，同时决定一个 32 字节队列包占几拍。
- `extAtomic = false`：`true` 时原子指令作为 AXI5 ATOP 事务直接下发。
- `flushQuietCycles = 8`（`require(flushQuietCycles >= 1)`）：flush 排空后到拉 `flushAck` 之间要求连续无扰动的拍数。

`frontendDepth`/`addressWidth` 仍是目标契约字段，当前 RTL 无对应参数（内存地址宽度直接用 `xlen`）。

---

## 12. 最小接口验证要求


1. 验证多 lane 不要求连续前缀：某 lane 阻塞时其它 lane 仍可 fire；同周期 fire 的多条 lane 按 lane 编号合并为一个包并保持程序序。
2. 验证每个 lane 的 rs1/rs2 次拍返回与已 fire 指令准确配对，且交织映射为 `regRead(2i)`/`regRead(2i+1)`。
3. 验证 frontend 为指令和次拍 rs 预留空间后才拉高 ready。
4. 验证 QWR/QCTRL 接收后可退休，后端阻塞不撤销已接收请求。
5. 验证 QRD 成功只产生 `asyncRd`，没有任何退休通告端口；`rd=x0` 不产生 `asyncRd` 也不通知 CPU，读错误照常写回 `data=0xdeadbeef` 并记 fault kind=4。
6. 验证 asyncRd backpressure 下 addr/data 和 QRD 表头保持稳定。
7. 验证 rd=x0 的 QRD 执行副作用但不写 GPR。
8. 验证跨 endpoint QRD 响应乱序到达时仍按请求顺序写回。
9. 验证同步非法指令不进入 endpoint queue，并只报告最早非法 lane。
10. 验证 `RUN` 之前的配置写全部到达设备，`RUN` 之后的配置写不修改已启动配置。
11. 验证同一 GEMM/DMA endpoint 的 QWR/RUN/FENCE/WAIT/TRACE 不越过。
12. 验证同一配置组的寄存器写与启动不与其他配置组交错。
13. 验证设备在 `start` 当拍采样 `swTag/hwSignal` 并随 completion 原样回传，包括任务飞行中改写配置的情形。
14. 验证强 idle 三层合成：前端两条内存队列（`idle` 含在途写、已开头突发与在途读）/SCHED/pending 空、adapter 整包发完、设备 `deviceIdle`（含命令、执行、内存响应与未回传 completion 全部退出）。
15. 验证目标为 VPU 的指令由 Scalar Core decoder 直发 VPU，Queen 不存在 VPU command queue 或命令输出；`endpoint=2` 若到达 Queen 前端报 cause 4。
16. 验证 VPU WAIT 查询不修改同步资源。
17. 验证 Queen 不产生任何完成通知 pulse，设备中断是唯一的单引擎完成通路（trace 记录端口不是完成通知）。
18. 验证 GEMM/DMA wait/fence 阻塞期间仍可处理 fault 和实时管理寄存器，且 SCHED 暂存不参与条件等待。
19. 验证每条队列的 polling interval（SCHED `0x02+2*q`，复位 8、写 0 非法）、总线 backpressure 与 error；验证 `POLL_TIMEOUT`（SCHED `0x03+2*q`，复位 0=禁用）到期报 kind=3/code=2、中止命令并放行本队列队头，在途 READ 未回时不得提前放行、超时后不得再发 READ；两条队列的间隔与超时互不影响。
20. 验证 atomic 请求映射为平台原子事务，且 `memInflightDepth` 笔在途时响应仍按请求序消费。
21. 验证两条指令队列的写与取指经 `QueenMemArbiter` 汇聚到顶层一个 `memAxi`：poll/atomic 严格优先、两条队列轮询；队列 ID 恒为 `queueAxiId`，响应靠发出序 FIFO 路由回原队列；`W` 跟随 `AW` 顺序。
22. 验证队列提交边界：只有含 `RUN`/`QRD` 的项在 B 响应返回后推进已提交写指针；无边界项永不取指；边界项之后的项随它一并提交。
23. 验证队列配置：`Q_CAP_* = 0` 时该端点 lane `ready` 恒 0；基址未 32 字节对齐、容量越界或超过 `cmdRingDepth` 时报 kind=5/code 1 且该队列不准入；`Q_WR2` 指向 `0x70..0x79` 报 `wrErr`。
24. 验证队列 flush：指针清零、未发出的项丢弃、迟到响应按在途计数吞掉、已开头突发仍发完。
25. 验证 QRD 在途表槽在队列未执行期间已占用：槽满时后续 QRD 被挡住，而不是入队。
26. 验证 fault 后失败工作不发布 event/timeline 成功状态，`flushAck` 拉起前不残留旧 context 事件。
27. 验证普通 CPU pipeline flush 不撤销已经 fire 的 Queen 指令。
28. 验证硬件完成信号只置位 event 或自增 timeline、在 GEMM/DMA 等待阻塞期间仍能应用，且 flush 后不更新新 context 的资源。
29. 验证单 ready 分类正确：纯写 beat 恒可收（含读响应被反压时），RUN beat 按 credit 停等而非报错，READ beat 按设备读处理能力停等而非丢命令；Queen 侧 `resp.ready` 恒 1。
30. 验证空配置组 RUN 在前端报 trap，不进入派发队列、不启动设备。
31. 验证 RUN 的 swTag 透传到设备命令并随 completion 原样回传；rs2 为 0 时取设备 `TRACE_TAG` 寄存器值。
32. 验证 `QWR2` 在原生接口上是一条双地址写，`reg1Addr=reg0Addr+1`，两个寄存器同时生效。
33. 验证 beat 切分：一个 beat 至多一条 `RUN` 且为末条有效 lane；`[QWR,RUN,QWR,RUN]` 切成两个 beat；全无效切片不占 fire。
34. 验证 `nativeWidth` 小于 `instructionLanes` 时按连续切片分片，lane 位置与程序序不变。
35. 验证 flush 三触发源（SCHED `0x01` 写 / `QCTRL FLUSH` / CPU `flushReq`）走同一条流程，两侧四相 req/ack 时序正确（req 必须等 ack 才落下）。
36. 验证 flush 期间前端接受并丢弃、在途与新收 QRD 以 `asyncRd` 回 `data=0xdeadbeef`（`rd=x0` 不回写）且不记 fault、迟到 completion 不置同步状态也不记 fault。
37. 验证 `flushAck` 只在内部全排空（含内存主接口与响应 FIFO）、两设备 `deviceIdle` 且连续 `flushQuietCycles` 拍无扰动后拉起；静默窗内任何指令 fire/迟到 completion/总线响应都重新计数，排空条件失效则退回排空态；`flushReq` 有效期间 `flushing` 不落、顶层 `idle=0`；完成后 event/timeline/fault/openGroup 清零而 `POLL_INTERVAL` 保持。
38. 验证 `POLL_EQ` 阻塞 SCHED 派发点期间不执行其它命令、失配后等满 `POLL_INTERVAL` 才重读；`ATOMIC_RMW` 发出即放行且按序响应保证它先于其后的 `POLL_EQ` 落地。
39. 验证 `RUN` beat 的 ready 为 0 时只停该 beat，纯写 beat 照常 fire；被停 beat 的 payload 与各 lane Valid 保持不变。
40. 验证写不占 resp 通道：写错误走 per-lane wrErr pulse，读响应反压不影响配置写。
41. 验证 completion 只有 valid、Queen 无条件接收；三端点同拍各一条时 event 按位或、timeline 计数相加，两条都不丢。
42. 验证 fault 只保留最新一条、`faultIrq` 电平保持到软件写 SCHED `0x00`、同拍多错取低序号端点、同拍新错误优先于清除。
43. 验证 `enable=0` 与 `mask=0` 的 completion 不更新资源，`error=1` 的 completion 不携带有效目标。
44. 验证 QRD 在**前端 accept** 当拍按 lane 序分配在途表 entry：一拍多条 QRD 同拍 fire 时写索引前进 popcount、无效 lane 被压缩跳过；排在 WAIT 后面的读不被后发的读超车。
45. 验证在途表满时只挡住 QRD lane，同包的写/控制 lane 仍可 fire；`qrdDepth` 不是 2 的幂时物理索引回绕仍正确。
46. 验证同端点读响应按请求序返回是设备义务：Queen 表项不存 regAddr、不打 tag，队头只按来源配对。
47. 验证读错误以 `asyncRd` 写回 `data=0xdeadbeef`、记 kind=4／code=0／endpoint=读来源的 fault，不占用前端 `trap` 端口。
48. 验证 `asyncRd` 反压时表头保持、不丢写回；唯一没有写回的情形（`rd=x0`）不受 `asyncRd.ready` 影响，直接出队。
49. 验证 SCHED 寄存器映射：连续 QWR 切片一拍并行执行、QRD/SIGNAL/TRACE 各独占一拍；`QWR → SIGNAL → QRD` 不越过；写 `0x00` 清 fault、写其它地址报 per-lane `wrErr`、读保留地址回 `err=1/data=0`。
50. 验证读已删除的 SCHED `0x6C` 回 `err=1`/`data=0`，而顶层 `idle` 端口口径不变（含在途读表）。
51. 验证 `TRACE_TAG` 在端点派发口消费当拍就在对应 trace 端口吐出一条记录：`swTag` 等于该条指令 rs1、`hwTag` 恒 0；GEMM/DMA/SCHED 同拍各一条时三个端口互不仲裁、都不丢；该指令不出现在任何设备 native beat 上。
52. 验证 VPU completion 与 GEMM/DMA 同权：同拍三条时 event 按位或、timeline 计数相加；`error=1` 记 kind=0/endpoint=2 的 fault；flush 期间到达的 VPU completion 被丢弃且计入静默窗扰动。
53. 验证设备 `TRACE_TAG` 寄存器（`0x0A0`）可被 `QWR` 写入并读回，`RUN` 的 rs2 非 0 时覆盖采样值但不改写寄存器本身。
54. 验证事件区 APB4 从口 `eventApb`：setup/access 两拍时序且 setup 相位不置位；写 `0x40..0x5F` 按 `PWDATA` 写 1 置位、`PSTRB` 未覆盖的字节按 0 处理；写 0 与写窗口外地址无副作用；读访问与窗口外写访问回 `PSLVERR`；远端置位与本地清零同拍逐位置位优先、与硬件置位按位或，flush 仍清零；一条 APB 写置位后本地 `WAIT_EVENT` 放行。
55. 验证循环块拦截：`QWR1` 写本队列循环块不出现在设备命令流上；写另一条队列的块或 `0x380..0x3FF` 报 kind=1 且不转发；`QRD` 读循环块由循环控制器就地应答，本队列设备侧还有在途读时不抢先应答。
56. 验证循环执行：`LOOP_ITER = N` 时下游恰好收到 N 轮，每轮顺序为「`NSTEP` 条读回 → `NSTEP` 条写 → `NRAW` 个原始槽」；第 i 轮写回值 = 第 i 轮轮首设备值 + `LOOP_STEP[k]`（32 位回绕）；`LOOP_START` 之后恢复直通，同组内排在它之后的 lane 在循环结束后按原序转发。
57. 验证原始槽：每个原始槽独占一组下发；`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 每轮各执行一次且不发到设备；`FENCE`/`WAIT_*`/`TRACE_TAG` 由端点控制器消费；`RUN` 每轮下发一次且 `swTag` 逐字相同；非法原始槽（funct3/cmd/bit25/endpoint）写入报 kind=6/code 4 且不置 `rawEn_j`。
58. 验证循环响应归属与终止：`LOOP_START` 在设备侧有在途读时原地等待；执行态期间设备读应答全部归循环控制器、在途表不收到循环读回的应答；设备读回 `err=1` 报 kind=6/code 6 并 abort；循环期间读 SCHED `0x7A..0x7C` 能拿到执行中/剩余轮数/已 abort，写 `0x7D` 立即终止对应队列且配置寄存器保留；`0x7A..0x7C` 写报 `wrErr`、`0x7D` 读报 `err=1`。
59. 验证循环与 flush：循环中途 flush 清执行态、保留循环块配置寄存器、`idle` 在循环期间为 0、flush 后不残留循环命令。

---


## 13. DSA 设备寄存器空间与握手契约

本章由 Queen 侧规定，GEMM/DMA 设备参考实施。设备内部私有寄存器排布不在本章范围内，但公共契约区的地址、字段与握手语义必须一致，否则软件无法跨设备复用配置代码。

### 13.1 地址空间分区

`QWR1/QRD` 地址 10 bit（0..1023），`QWR2.regBase` 6 bit（0..62）。

| 区间 | 归属 | 约束 |
|---|---|---|
| `0x000..0x03F` | 设备私有 RW 配置 | 64 槽窗口，恰好等于 `QWR2` 的 6-bit regBase 范围；实际数量可配（第 14 章） |
| `0x040..0x05F` | 设备私有 RO 状态 | 32 槽窗口，由 DSA 输入；实际数量可配 |
| `0x060..0x07F` | 设备私有中断 | `0x60/0x64/0x68/0x6C` 四槽，其余保留 |
| `0x080..0x0FF` | Queen 公共契约区 | 按功能分块，地址与字段固定；设备私有寄存器不得占用 |
| `0x100..0x3FF` | 保留 | 写回 err，读回 0 |

私有区的内部排布 Queen 不强制，但第 14 章的通用 `QueenDsaRegIf` 按上表实现，直接例化即得到一致布局。窗口内未实现的地址按保留处理（写回 err、读回 0）。

公共区按 32 槽对齐分 4 块，块号 = `addr[6:5]`、块内偏移 = `addr[4:0]`，便于地址解码与后续扩展：

| 块 | 区间 | 用途 | 当前已用 |
|---|---|---|---|
| 0 | `0x080..0x09F` | 信号契约（配置） | 2 槽 |
| 1 | `0x0A0..0x0BF` | trace 契约（配置） | 1 槽 |
| 2 | `0x0C0..0x0DF` | 保留 | 0 槽 |
| 3 | `0x0E0..0x0FF` | 保留 | 0 槽 |

扩展规则：新功能只在所属块内追加地址，**不得改动已定义地址与字段**；块内未列出地址为保留（写回 err，读回 0）。跨块功能必须新开块并更新本章。公共区超出 `QWR2` 窗口，用 `QWR1` 访问；信号目标通常跨多条 `RUN` 不变，两条 `QWR1` 的开销可忽略。

**寄存器与端口的分工原则**：公共契约区只放**软件写、设备消费**的配置，以及无命令归属、无端口可承载的兜底状态。凡是 Queen 需要的状态与事件——能否接受 `RUN`、强 idle、完成的 `error/code/hwSignal` 与 trace 上下文——一律走 13.5 的握手端口，**不得**在公共区另立状态寄存器。理由：Queen 是架构状态的归属地，端口是无损、按序的，而寄存器读回是 last-value 采样，多条同拍完成会丢中间事件；重复实现还会给软件一条绕过 Queen 的错误路径。块 2 因此整块保留。

强制范围：块 0 的 `HW_SIGNAL_TARGET/HW_SIGNAL_MASK` 必须实现（否则硬件完成信号源不可用）。块 1 为**标准化地址的可选项**——设备可以不实现，但一旦实现必须用规定地址与字段；未实现时读回 0、写回 err。块 2/块 3 整块保留。握手端口（13.5）全部必须实现。

### 13.2 块 0：信号契约（QN-F029）

两个寄存器合起来就是 7.1 的 `QueenHwSignal`，字段一一对应，设备只做搬运不做解释。

| 地址 | 名称 | 访问 | 复位值 | 必须 |
|---|---|---|---|---|
| `0x080` | `HW_SIGNAL_TARGET` | RW | 0 | 是 |
| `0x081` | `HW_SIGNAL_MASK` | RW | 0 | 是 |

`0x080 HW_SIGNAL_TARGET` 位排布：

| 位 | 字段 | 对应 `QueenHwSignal` | 含义 |
|---|---|---|---|
| 0 | `enable` | `enable` | 1=该次 `RUN` 完成时更新同步资源；0=不更新（即原 `HW_SIGNAL_VALID`，不单独占地址） |
| 1 | `kind` | `isTimeline` | 0=event；1=timeline |
| 6:2 | `group` | `group`（5 bit） | event 组号 0..31；`kind=1` 时忽略 |
| 9:7 | `timeline` | `timeline`（3 bit） | timeline ID 0..7；`kind=0` 时忽略 |
| 31:10 | 保留 | — | 必须写 0；写非 0 回 err，读回 0 |

`0x081 HW_SIGNAL_MASK` 位排布：`[31:0]` 全部为 event mask，bit i 对应 `events[group]` 的 bit i；`kind=1`（timeline）时整个寄存器被忽略。

编码示例：

```text
置位 event 组 3 的 bit3      : 0x080 = (3<<2)|0|1 = 0x0000000D, 0x081 = 0x00000008
同时置位组 3 的 bit0/3/31    : 0x080 = 0x0000000D,             0x081 = 0x80000009
自增 timeline 5             : 0x080 = (5<<7)|2|1 = 0x00000283, 0x081 = 任意（忽略）
不发信号                    : 0x080 = 0x00000000（复位值）
```

用法与时序：

1. 软件用 `QWR1` 写 `0x080/0x081`，必须落在同一配置组内、`RUN` 之前，可与设备私有配置任意交错。地址超出 `QWR2` 的 0..62 窗口，只能用 `QWR1`。
2. 这两个寄存器是**单一持久副本，不参与设备双 bank 切换**。因此即使设备私有配置是“每组必须全量重写”的非继承双 bank，信号目标仍可跨多条 `RUN` 只写一次。
3. 设备在 `RUN` 被接受**当拍**（该 beat `fire` 且其末条 lane 为 `RUN`）把两个寄存器采样进该次工作的上下文，与私有配置快照同一时刻。此后软件改写只影响后续 `RUN`。
4. `QRD 0x080/0x081` 读回的是**当前可写副本**，不是任何在途工作的采样值。在途工作用的目标只能从它的 completion 看到；Queen 不在完成时回读设备寄存器。
5. 该次工作完成时，设备把采样值原样放进 `QueenDsaCompletion.hwSignal`（5.4），由 Queen 应用：`kind=event` 用 `group`+`mask` 置位，`kind=timeline` 自增对应 timeline。硬件源只能置位与自增，清除/赋值只由软件指令做。
6. `enable=0` 时 completion 仍正常回传，`hwSignal.enable=0`，不更新任何资源。`enable=1 && kind=event && mask=0` 是合法的空操作，不是错误。
7. `error=1` 的 completion 不得携带有效目标（5.4）。
8. 设备不做 `group`/`timeline` 的范围检查（它不知道 Queen 的 `eventGroupCount`）。越界目标由 Queen 在应用时丢弃并上报 fault。
9. 一条 `RUN` 只能指向**一个** group 或一个 timeline；同组内可用 mask 一次置多位。跨多 group 置位需要多条 `RUN` 或软件 `SIGNAL_EVENT`。
10. **reset** 后两个寄存器取复位值 0。**flush 不复位寄存器**——它们保持软件写入的值；但已采样未应用的信号一律作废（在途工作被丢弃或终止，其 completion 不再被 Queen 接受）。

### 13.3 块 1：trace 契约（QN-F020）

| 地址 | 名称 | 访问 | 复位值 | 必须 | 字段与用法 |
|---|---|---|---|---|---|
| `0x0A0` | `TRACE_TAG` | RW | 0 | 否 | 32 位软件标记，随该次工作的 completion 原样回传 |

用法：

- `TRACE_TAG` 是**软件写给设备的标记**，与同名指令 `TRACE_TAG` 是两件事：指令由 Queen 在派发口消费并吐出记录（6.2），永不下发给设备；寄存器只影响 completion 带回的 `swTag`。
- 取值规则：`RUN` 的 `rs2` 非 0 时该次工作用 `rs2`，为 0 时沿用本寄存器当前值。`QueenDsaRegIf` 在 `start` 当拍组合给出结果（`startSwTag`），设备负责采样。
- 本寄存器与块 0 一样是单一持久副本，不参与 bank 切换，也不随 `RUN` 锁存——`rs2` 覆盖只作用于该次启动的采样值，不改写寄存器本身。
- 本块**不设** `TRACE_CTRL`：`TRACE_TAG` 指令不经设备，设备侧 enable/record_pc 门控不了 Queen 的记录，没有已定义效果。也**不设** `TRACE_LAST_VALUE/LAST_PC/COUNT/DROP_COUNT` 之类观测寄存器：按 13.1 的分工原则，记录与丢弃计数属于 Queen 要的事件流，必须走端口，last-value 寄存器会丢中间事件。
- completion 的另一个 trace 字段 `hwTag` 由设备自行填写，Queen 不规定含义、不分配寄存器。

### 13.4 块 2/块 3：整块保留

两块都不分配寄存器。错误按归属分三条既有通路，不再另立 `ERR_*`：

| 错误种类 | 通路 |
|---|---|
| 能归属到某条命令的执行错误 | completion 的 `error/code`；`swTag` 由设备在 `start` 当拍采样后随同一条 completion 回传 |
| 寄存器写错误（非法地址等） | `wrErr` per-lane pulse，Queen 锁存为 fault（kind=1，code=0） |
| 无命令归属的设备本地错误（SRAM ECC、与命令无关的总线错误等） | 设备私有中断 `INT_RAW` 逐位置位 + 私有 `statusRegs` 放错误码 |

第三条是删除 `ERR_STATUS/ERR_CODE/ERR_CLEAR` 的理由：中断 `RAW` 本身就是 sticky + W1C 的逐位事件通知，`statusRegs` 已能承载错误码，两者合起来覆盖 `ERR_*` 的全部信息。给错误码一个“标准地址”也没有实际收益——码的编码本来就是设备私有的，通用软件无法跨设备解读。

因此**不设** `ERR_STATUS/ERR_CODE/ERR_CLEAR/ERR_PC/ERR_TAG`，也不设 `DONE_TAG/DONE_ERR/DONE_COUNT/DONE_SW_TAG`。`swTag` 是软件自带的标记，由设备随 completion 原样回传，不需要另设回读寄存器。Queen 的 fault 汇总仍以 completion 为准。

### 13.5 必须外露的握手端口

| 端口 | 方向（设备视角） | 含义 |
|---|---|---|
| `cmd` | Input `Decoupled(Vec(nativeWidth, Valid(QueenNativeCmd)))` | 并行配置 beat；其 `ready` 是唯一的流控出口（13.6） |
| `completion` | Output `Valid` | 完成流，含 `swTag/hwTag/error/code/hwSignal`；Queen 无条件接收，每端点每拍至多一条 |
| `deviceIdle` | Output | 设备强 idle，供 Queen 合成顶层 idle 与 fence |
| `resp` | Output `Decoupled` | **只承载 QRD 读数据与 err**；写不占此通道 |
| `wrErr` | Output `Vec(nativeWidth, Bool())` | 写错误 per-lane pulse，无 ready，Queen 无条件采样并锁存为 fault（kind=1）。`QueenTop` 已提供对应输入端口 |
| `flushReq` | Input `Bool` | Queen 发起的四相恢复请求（5.5）。设备必须丢弃已收未执行命令、终止或等完运行中工作 |
| `flushAck` | Output `Bool` | 四相应答：`flushReq` 拉起后才能拉起，`flushReq` 落下后才能落下。拉起前不得残留旧 context 的 completion |

这些端口是 Queen 获取设备状态的**唯一**通路：

- `deviceIdle` 必须是**强 idle**：命令队列空、无执行、无未完成内存请求/响应、无未回传 completion（见 5.3）。`busy=0` 或输入 FIFO 空都不足以作为 idle。
- credit 可收性只由 `RUN` beat 的 `cmd.ready` 表达，Queen 与软件都不需要 credit 计数——发不进去就停等，因此不设 `CFG_CREDIT`。
- 设备内部 occupancy 是设备自己的量，Queen 的准入只看自己的内存指令队列与 `cmd.ready`，因此不设 `DEV_STATUS`。

### 13.6 单一 ready 与写/读通道分离

5.2 的切分规则保证一个 beat 要么是纯写、要么是单条 `QCTRL`/`QRD`，因此**一个 `cmd.ready` 就足以表达全部流控**，不再需要 `ready_start`/`ready_rd` 两条独立电平：

```text
纯写 beat   : cmd.ready 恒 1
RUN beat    : cmd.ready = 设备能否接受新 RUN（credit > 0 且命令队列可收）
QRD beat    : cmd.ready = 设备自己的读处理能力（能收下这条读并保证按序回响应）
```

- Queen 的 `out.valid` **不依赖** `cmd.ready`，设备的 `ready` 可以依赖 beat 内容，无组合环。
- `QRD` 的准入还受 Queen 自己的在途读表余量（`qrdDepth`）限制，那是 Queen 内部判定，不是设备端口。
- **Queen 侧 `resp.ready` 恒 1**：准入已为每条在途 QRD 预留响应槽，设备不得被读响应反压。因此 `QRD` beat 的 `cmd.ready` 不再等于 `resp.ready`，而由设备自己的读处理容量决定。
- 设备若有除 credit/队满之外的额外接收限制，必须并入对应 beat 的 `ready`，不得接受后再回 err。

硬约束：

- **纯写 beat 的 `ready` 恒 1**，不得被设备忙闲、也不得被未取走的回执反压。这是单 ready 方案成立的前提。
- `RUN` 在 credit 不足或队满时必须让 `ready=0` **反压**，不得接受后回 err：`RUN` 在 Queen 前端入队即退休，err 会导致命令永久丢失。
- `READ` 不得用“忙”拒绝后丢命令：要么 `ready=0` 反压，要么接受并按序回响应。
- **写不占 `resp` 通道**：`resp` 只承载 QRD 的 data/err，与被接受的读命令同拍有效。写错误走 `wrErr` per-lane pulse（无 ready），Queen 无条件采样并锁存为 fault 状态。这样读响应反压不会连带停住配置写。

### 13.7 credit 语义

- credit 只定义为“设备还能接受多少条 `RUN`”，**归还点由设备自定**：可以在执行上下文取走配置时归还，也可以在完成时归还。Queen 只看 `RUN` beat 的 `cmd.ready`，不假设归还点。
- 归还点影响吞吐口径：取走即还允许配置准备与执行充分重叠；按完成归还则把在途 `RUN` 数绑到执行资源数。设备必须在自己的规格中写明归还点与初值。
- 无论哪种归还点，credit 不足都必须反压，不得丢弃 `RUN`。

### 13.8 设备侧其它义务

- **同端点读响应必须按请求序返回**（硬义务）。Queen 的在途表 entry 不存 `regAddr`、不打 tag，队头只按来源配对响应；设备若乱序返回，数据会被写进错误的 `rd` 且 Queen 无法检测。跨端点乱序是允许的，由 Queen 三个来源 FIFO 吸收。
- `RUN` 被接受后，后续 `QWR` 不得改变该次已提交配置。
- 若设备要求每条命令全量配置（如双 bank 不继承旧值），必须在自己的规格中写明；Queen ISA 默认允许增量配置。该要求只适用于设备私有区，公共契约区寄存器不参与 bank 切换（13.2）。
- flush 后 credit 必须与 Queen 重新对齐。**flush 不复位任何寄存器**（公共区与私有区都不复位），只有 reset 才把寄存器取复位值。flush 要清的是在途工作与已采样未应用的上下文，不是配置。
- **flush 四相握手是硬义务**（时序见 5.5，设备侧动作见 13.10）：`flushReq` 拉起后必须丢弃已收未执行的命令、终止或等完运行中工作、不再产生属于旧 context 的 completion，然后才能拉 `flushAck`；`flushAck` 落下前不得开始新工作。不支持安全 abort 的设备必须等当前工作自然结束，不得提前回 ack。

并行 beat 带来的设备侧义务（5.2 的切分规则是 Queen 侧保证）：

- **`RUN` 独占 beat**，因此该次启动的全部配置写都在更早的 beat 落进 shadow。设备在 `RUN` 当拍直接 `live := shadow` 即正确，**不需要处理“同 beat 写进快照”**，也不必对同拍多启动做仲裁。
- **`WRITE2` 是一条命令写两个地址**：`reg1Addr = reg0Addr + 1` 由 Queen 给出，设备直接使用，不要自行推导；两个地址的写必须同时生效，不得只生效一半。地址合法性按整个地址对判定，任一非法则整条命令回 err 且两个寄存器都不改。
- **同 beat 内同一寄存器被多个 lane 写时以 lane 序最后一条为准**；但中断 `RAW` 的 W1C 与 `FORCE` 的 W1S 必须**跨 lane 合并**（清除位按位或、置位位按位或），不是 last-wins。

### 13.9 软件配置流程示例

```text
QWR1 endpoint=DMA, 0x080, 0x0000000D   // enable=1, kind=event, group=3；跨 RUN 不变时只写一次
QWR1 endpoint=DMA, 0x081, 0x00000008   // 置位 events[3] 的 bit3
QWR1/QWR2 endpoint=DMA, 0x00..0x22, ... // 设备私有配置（全量或增量按设备规格）
QCTRL RUN endpoint=DMA, rs2=0x2000     // 关闭配置组并启动，设备当拍采样 0x080/0x081 与 swTag
...                                    // 完成后回传 completion{swTag, hwTag, error=0, hwSignal}
QWR1 endpoint=DMA, 0x00..0x22, ...      // 下一组配置，可与上一次执行重叠；信号目标无需重写
QCTRL RUN endpoint=DMA, rs2=0
```

### 13.10 设备侧集成清单

本节是给 DSA 集成者的照做清单。契约本体在 13.1–13.9 与第 14 章，这里只回答「复用什么、自己写什么、怎么连、怎么验」。设备侧实现由设备团队自行对齐本规格，不属于 Queen 的交付范围。

#### 13.10.1 复用与自研的分界

| 部分 | 来源 | 说明 |
|---|---|---|
| 寄存器前端：shadow/live、中断四寄存器、公共契约区、单 ready、`wrErr`、`start` pulse、上下文与 `hwSignal` 组合输出 | **直接例化** `src/queen/scala/common/QueenDsaRegIf.scala` | 第 14 章；不必各自手写一套语义不一致的前端 |
| `QueenNativeCmd` / `QueenDsaRegResp` / `QueenDsaCompletion` / `QueenHwSignal` | **直接复用** `queen/scala/common/` 与 `QueenDsaAdapter.scala` 里的 bundle | 不要自定义等价结构 |
| 执行逻辑、`startReady`（credit）、`deviceIdle`、completion 生成与上下文采样、flush 四相状态机、`intrSrc`/`statusRegs` 源 | **设备自研** | RegIf 明确不含这些（14.5） |

#### 13.10.2 逐步集成与验证路径

最小可运行参考就在仓库里：`src/queen/scala/test/QueenConfigPathSpec.scala` 的 `QueenFakeDsa` + `QueenConfigPathDut`。它把 `QueenTop`、两个 `QueenDsaRegIf`、一个假设备连成整条闭环，是本章契约的可执行版本。

1. 读 `QueenConfigPathDut` 的连线（`top.io.gemm <> gemmReg.io.cmd` 等），与 13.10.3 的表对照。
2. 读 `QueenFakeDsa`：它示范了 `start` 当拍采样上下文、延迟若干拍回传 completion、四相 flush ack、`idle = 流水线全空`。**它不建模真实 abort 的等待语义**，真实设备必须自己补。
3. 用 `QueenDsaRegIfConfig(numCfgRegs, numStatusRegs, intrWidth, qcfg = QueenConfig())` 例化自己的 RegIf，`cfgRegs` 接执行逻辑。
4. 自研四件：`startReady`（credit）、`deviceIdle`（强 idle）、completion 生成（含采样副本）、flush 状态机。
5. 跑闭环验证：

```bash
CPATH=/opt/homebrew/include LIBRARY_PATH=/opt/homebrew/lib \
sbt -J-Xmx8G -J-Djava.io.tmpdir=<仓库绝对路径>/build/tmp \
  "testOnly QueenConfigPathSpec QueenDsaRegIfSpec"
```

判读：必须看到 `Tests: succeeded N, failed 0` 与 `All tests passed.` 两行才算过；只看日志尾部会漏掉退出码。单 suite 至少 `-J-Xmx6G`，多 suite 用 8G。

6. 验收 `deviceIdle` 与 flush：`deviceIdle` 必须覆盖命令队列空、无执行、无未完成内存请求/响应、无未回传 completion；`busy=0` 或输入 FIFO 空都不够。Queen 的 flush 会一直等两个 `deviceIdle` 都为 1，设备 idle 判据偏松会让 flush 提前完成并残留旧 context。

#### 13.10.3 连线表（以 GEMM 为例，DMA 同构）

| `QueenTop` 端口 | 方向（Queen 视角） | 接到 |
|---|---|---|
| `io.gemm` | 输出 | `regif.io.cmd` |
| `io.gemmResp` | 输入 | `regif.io.resp` |
| `io.gemmWrErr` | 输入 | `regif.io.wrErr` |
| `io.gemmCompletion` | 输入 | 设备自己的 completion 生成逻辑（**不经 RegIf、不经 adapter**） |
| `io.gemmDeviceIdle` | 输入 | 设备强 idle 判定 |
| `io.gemmFlushReq` | 输出 | 设备 flush 状态机 |
| `io.gemmFlushAck` | 输入 | 设备 flush 状态机 |

RegIf 其余端口的去向：`cfgRegs` → 执行逻辑的配置输入（live 组）；`statusRegs` ← 设备状态源；`intrSrc` ← 设备硬件事件（含无命令归属的本地错误）；`irq` → 设备自己到 CPU 的中断（Queen 不消费）；`start`/`startSwTag`/`hwSignal` → 设备**当拍采样**；`startReady` ← 设备 credit 与队列余量。

#### 13.10.4 completion 字段责任表

| 字段 | 谁填 | 从哪取 | 何时有效 |
|---|---|---|---|
| `swTag` | 设备 | `regif.io.startSwTag` | **`start` 当拍采样**，完成时原样带回 |
| `hwTag` | 设备 | 设备私有来源，Queen 不规定 | 完成当拍 |
| `hwSignal` | 设备 | `regif.io.hwSignal` | **`start` 当拍采样**，完成时原样带回 |
| `error` | 设备 | 自己的执行结果 | 完成当拍 |
| `code` | 设备 | 设备私有错误码 | `error=1` 时；Queen 原样透传进 `fault.code`，不瓜分设备码空间 |

硬约束：

- 每端点每拍至多一条；GEMM/DMA/VPU 可同拍各一条，Queen 必须全吸收。
- `Valid` 无 ready，Queen 无条件接收：设备**不得**因为「Queen 可能不收」而缓存或重发同一条完成。
- `error=1` 时 `hwSignal.enable` 必须为 0——失败工作不得发布 event/timeline 成功状态。
- **采样时机是最容易接错的地方**：RegIf 的 `startSwTag` 与 `hwSignal` 都是组合输出、不锁存任何在途副本。晚一拍采样就会把下一次 `RUN` 的目标附到前一次 completion 上，而 Queen 不做 tag 校验、查不出来。设备能接受多少条在途 `RUN`，就必须自己保存多少份采样副本。

#### 13.10.5 flush 四相的设备侧动作

时序见 5.5：`req↑ → ack↑ → req↓ → ack↓`。设备在 `flushReq` 拉起后必须做完下列全部才能拉 `flushAck`：

1. 丢弃已收下但尚未开始执行的命令；
2. 终止运行中工作，或等它自然结束（不支持安全 abort 就必须等，不得提前回 ack）；
3. 保证不再产生属于旧 context 的 completion，已采样未回传的副本一并作废；
4. credit 与 Queen 重新对齐。**不要复位寄存器**——flush 只丢弃在途工作与已采样上下文，配置保持软件写入的值。

`flushAck` 落下前不得开始新工作。

**RegIf 不需要 flush 端口**：flush 不复位寄存器，shadow/live、公共区与中断寄存器都保持原值，这正是契约要求的行为。设备只需在自己的执行侧丢弃在途工作与已采样上下文，不必给 RegIf 包复位门控。

#### 13.10.6 三个不能照抄的地方

1. **READ beat 的 ready**：RegIf 用 `cmd.ready = resp.ready`，这对它成立是因为它**当拍组合应答**（`resp.valid := accept && hasRd`），没有读积压；Queen 侧 `resp.ready` 恒 1，故 RegIf 的读恒可收。**若你的设备不能当拍应答，必须改用自己的读处理容量**，否则会收下答不出的读，破坏「同端点按序回响应」这条硬义务（13.8）。
2. **不要让 `resp.ready` 依赖 `resp.valid`**：RegIf 的 `resp.valid` 组合依赖 `cmd.fire`，而 `cmd.ready` 又取 `resp.ready`。Queen 侧恒 1 才没有环；设备侧若把 `resp.ready` 接到依赖 `resp.valid` 的信号上就成组合环。
3. **写不占 `resp`**：写错误只走 `wrErr` pulse。把写回执塞进 `resp` 会让读响应反压连带停住配置写，违反 13.6。

---

## 14. 通用 DSA 寄存器接口 `QueenDsaRegIf`

`src/queen/scala/common/QueenDsaRegIf.scala` 是本章契约的**设备侧参考实现**，DSA 可直接例化，不必各自手写一套语义不一致的寄存器前端。它消费 5.2 的并行 native beat，不做 ISA 解码。

### 14.1 参数

```scala
case class QueenDsaRegIfConfig(
  numCfgRegs: Int = 64,      // 1..64，RW 配置寄存器数量
  numStatusRegs: Int = 32,   // 0..32，RO 状态输入数量
  intrWidth: Int = 32,       // 1..32，中断源位数
  qcfg: QueenConfig = QueenConfig()
)
```

地址窗口固定（13.1），只有**数量**可配：小设备不必为用不到的槽位付出 shadow+live 两组触发器。cmd lane 数取 `qcfg.nativeWidth`，与 Queen 出口宽度天然对齐。寄存器数据宽度固定 32，`qcfg.xlen` 必须为 32。

### 14.2 地址映射

| 地址 | 名称 | 访问 | 复位值 | 说明 |
|---|---|---|---|---|
| `0x00..numCfgRegs-1` | 配置 | RW | 0 | shadow 可写可读；live 在 `RUN` 当拍整组 dump |
| `0x40..0x40+numStatusRegs-1` | 状态 | RO | — | 直接来自 `statusRegs` 输入 |
| `0x60` | `INT_RAW` | RO + W1C | 0 | 硬件事件置位，写 1 清对应位 |
| `0x64` | `INT_FORCE` | RO + W1S | 0 | 写 1 置 raw，供软件调试；读回 raw |
| `0x68` | `INT_MASK` | RW | 全 1 | 1=屏蔽，默认全屏蔽 |
| `0x6C` | `INT_STATUS` | RO | 0 | `raw & ~mask` |
| `0x80/0x81` | `HW_SIGNAL_TARGET/MASK` | RW | 0 | 13.2；组合输出到 `hwSignal`，由 DSA 在 `start` 当拍采样 |
| `0xA0` | `TRACE_TAG` | RW | 0 | 13.3；`RUN` 的 rs2 非 0 时覆盖它，结果由 `startSwTag` 组合给出 |

中断四寄存器的顺序与字段语义取自 `utils/bus/regif/Interrupts.scala` 的 `IntrRFMS4`，基址按 `0x60` 对齐。该库的 `BusIf` 是单写口模型，无法直接例化到 4 lane 并行写，故本模块**沿用其更新方程**而非复用其实例：

```text
raw := (raw & ~clrMask) | setMask | intrSrc      // 置位优先
clrMask = 各 lane 对 INT_RAW 的 W1C 数据按位或
setMask = 各 lane 对 INT_FORCE 的 W1S 数据按位或
```

### 14.3 端口

| 端口 | 方向 | 类型 | 含义 |
|---|---|---|---|
| `cmd` | 输入 | `Decoupled(Vec(lanes, Valid(QueenNativeCmd)))` | 并行 beat；单 ready，分类见 13.6 |
| `resp` | 输出 | `Decoupled({data, err})` | 只承载 QRD 读结果，与被接受的读命令同拍 |
| `wrErr` | 输出 | `Vec(lanes, Bool())` | 写错误 per-lane pulse，无 ready |
| `cfgRegs` | 输出 | `Vec(numCfgRegs, UInt(32.W))` | **live** 组，即已提交配置 |
| `statusRegs` | 输入 | `Vec(numStatusRegs, UInt(32.W))` | RO 状态源 |
| `intrSrc` | 输入 | `UInt(intrWidth.W)` | 硬件事件，逐拍置位 raw |
| `irq` | 输出 | `Bool` | `(raw & ~mask)` 非零 |
| `start` | 输出 | `Bool` | `RUN` 被接受当拍的一拍 pulse |
| `startReady` | 输入 | `Bool` | DSA 告知能否接受新 `RUN`；决定 `RUN` beat 的 ready |
| `startSwTag` | 输出 | `UInt(xlen.W)` | 随 `start` pulse 有效的软件标记：`RUN` 的 rs2 非 0 取 rs2，否则取 `TRACE_TAG` 寄存器；由 DSA 当拍采样 |
| `hwSignal` | 输出 | `QueenHwSignal` | `0x80/0x81` 的组合译码，`start` 当拍有效，由 DSA 采样后附到 completion |

### 14.4 语义要点

- **写恒可收**：纯写 beat 的 ready 恒 1，与 `resp.ready`、设备忙闲无关。写错误只体现在 `wrErr`，不影响接受。
- **`QRD` 读 shadow**：软件读到的是"我写了什么"，不是正在执行的配置；正在执行的配置只能从 `cfgRegs`（live）观察。
- **`RUN` 当拍**：`live := shadow`、`start` 拉高一拍。因为 `RUN` 独占 beat，shadow 已含该组全部写。
- **不锁存上下文**：`startSwTag/hwSignal` 都是组合输出，本模块不保存任何在途工作的副本。设备能接受多少条 `RUN` 由设备决定，故采样与回传是设备侧义务（5.4）。
- **credit 不在本模块**：`startReady` 由 DSA 自己产生（在途标志、队列余量等），本模块不做计数器，也不假设归还点。
- **中断逐拍更新**，不依赖命令是否被接受。无命令归属的本地错误由 DSA 接进 `intrSrc` 并把错误码放进 `statusRegs`，本模块不另设 `ERR_*` 寄存器（13.4）。
- **beat 形状断言**：`RUN`/`READ` 所在 beat 若含多于一条有效 lane，仿真断言失败——把 5.2 的 Queen 侧保证变成设备侧可检查的约束。

### 14.5 边界

本模块不含 completion 生成、上下文采样、`deviceIdle` 判定、flush 四相处理、trace 记录流与设备执行逻辑，这些属设备侧剩余工作。completion 由设备直接回 `QueenTop`，不经本模块也不经 adapter。各设备现有的自有 RegIf 是否改用本模块，由设备团队按 13.10 的清单自行对齐，Queen 不做代改。

---

## 15. SCHED 端点寄存器映射（已实现）

SCHED 端点的寄存器由 `QueenSchedCtrl` 就地实现，**不复用 `QueenDsaRegIf`**：SCHED 没有 `RUN`、没有配置 shadow/live 双组，读的是 Queen 自己的架构状态（event/timeline/fault/idle），而不是设备配置。地址沿用 10-bit 寄存器地址风格，软件用 `QWR1 endpoint=SCHED` 写、`QRD endpoint=SCHED` 读。

| 地址 | 名称 | 访问 | 复位值 | 功能 |
|---|---|---|---|---|
| `0x00` | `FAULT_CLEAR` | WO | 0 | 任意值写入即清 `faultValid`；同拍新错误优先。读回 `err=1/data=0` |
| `0x01` | `RECOVER` | WO | 0 | 任意值写入即触发一次 flush（5.5）。读回 `err=1/data=0` |
| `0x02` | `POLL_INTERVAL_GEMM` | RW | 8 | GEMM 队列 `POLL_EQ` 失配后的重读间隔（拍）。**写 0 非法**，报 `wrErr` 且保持原值。配置类寄存器，不随 flush 复位 |
| `0x03` | `POLL_TIMEOUT_GEMM` | RW | 0 | GEMM 队列一条 `POLL_EQ` 的最大 cycle 数；**0 = 禁用**。到期报 kind=3/code=2 并中止该命令。不随 flush 复位 |
| `0x04` | `POLL_INTERVAL_DMA` | RW | 8 | 同 `0x02`，DMA 队列 |
| `0x05` | `POLL_TIMEOUT_DMA` | RW | 0 | 同 `0x03`，DMA 队列 |
| `0x06..0x3F` | 保留 | — | 0 | 写报 `wrErr`，读报 `err=1/data=0` |
| `0x40..0x5F` | `EVENT[0..31]` | RO | 0 | `events[addr-0x40]`；同一地址窗口另由顶层 APB4 从口 `eventApb` 开放写 1 置位（见第 7 章） |
| `0x60..0x67` | `TIMELINE[0..7]` | RO | 0 | `timelines[addr-0x60]` |
| `0x68` | `FAULT_VALID` | RO | 0 | 最新一条 fault 的有效标志 |
| `0x69` | `FAULT_KIND` | RO | 0 | 3 bit：0=设备执行错误 / 1=写非法地址 / 2=timeline 回退 / 3=内存错误（code 0=总线错误、1=未对齐、2=POLL_EQ 超时）/ 4=QRD 读错误（code 恒 0）/ 5=指令队列（code 0=队列访存总线错误、1=队列配置非法）/ 6=循环控制器（code 见 15.1） |
| `0x6A` | `FAULT_ENDPOINT` | RO | 0 | GEMM=0、DMA=1、VPU=2、SCHED=3；kind=5 时 0/1 指 GEMM/DMA 队列、3 指配置类；kind=6 时恒为发起该循环的队列号 |
| `0x6B` | `FAULT_CODE` | RO | 0 | `faultCodeWidth` 位错误码 |
| `0x70` | `Q_BASE_GEMM` | RW | 0 | GEMM 指令队列基址（字节，32 位；低 5 位必须为 0，即 32 字节对齐） |
| `0x71` | `Q_BASE_DMA` | RW | 0 | 同上 |
| `0x72` | `Q_CAP_GEMM` | RW | 0 | GEMM 队列容量（**包数**，`0..cmdRingDepth`，每包 32 字节）；**0 = 禁用该队列**。最坏批次下至少要 `instructionLanes + 2` 才收得下第一批 |
| `0x73` | `Q_CAP_DMA` | RW | 0 | 同上 |
| `0x74` | `Q_WPTR_GEMM` | RO | 0 | 已提交写指针（包序号，调试用） |
| `0x75` | `Q_WPTR_DMA` | RO | 0 | 同上 |
| `0x76` | `Q_RPTR_GEMM` | RO | 0 | 读指针（包序号，调试用） |
| `0x77` | `Q_RPTR_DMA` | RO | 0 | 同上 |
| `0x78` | `Q_OSTATE` | RO | 0 | GEMM 队列的 `{rdOutstanding, wrOutstanding, empty}`（位宽 `cfg.qStateWidth = 1 + log2Ceil(queueWriteInflight+1) + log2Ceil(queueReadOutstanding+1)`，默认 7；bit0 选队列故 `0x78` 恒给 GEMM，DMA 队列的状态被 `0x79` 占住读不到；调试用） |
| `0x6C..0x6F` | 保留 | — | 0 | 写报 `wrErr`，读报 `err=1/data=0`（`0x6C` 原为 `IDLE`，已删除） |
| `0x79` | `Q_PACK_TIMEOUT` | RW | 8 | 打包超时（cycle，8 bit，**两条队列共用**）；0 = 不等待，累加器里有槽就封口。配置类寄存器，不随 flush 复位 |
| `0x7A` | `LOOP_STATE` | RO | 0 | bit0 GEMM 执行中、bit1 DMA 执行中、bit2 GEMM 已 abort、bit3 DMA 已 abort、bit4 GEMM 读回在途、bit5 DMA 读回在途，其余读 0 |
| `0x7B` | `LOOP_LEFT_GEMM` | RO | 0 | GEMM 剩余轮数（含当前这一轮），32 bit |
| `0x7C` | `LOOP_LEFT_DMA` | RO | 0 | 同上，DMA 队列 |
| `0x7D` | `LOOP_ABORT` | WO | 0 | bit0 终止 GEMM 循环、bit1 终止 DMA 循环；写 1 立即终止（清执行态、保留配置）。读回 `err=1/data=0` |
| `0x7E..0x3FF` | 保留 | — | 0 | 写报 `wrErr`，读报 `err=1/data=0` |

四个 fault 字段是四个独立寄存器，不打包成一个字，软件按需单读。

**`0x70..0x73`、`0x79` 与 `0x7D` 只能由 `QWR1` 写**：`QWR2` 的 `regBase` 只有 6 位（覆盖 `0x00..0x3F`），够不到该区；用 `QWR2` 指向该区按非法写地址报 `wrErr`。`0x02..0x05`（poll 配置）落在 `QWR2` 的 6 位范围内，`0x02/0x03` 与 `0x04/0x05` 各可由一条 `QWR2` 同拍写。`0x74..0x78` 与 `0x7A..0x7C` 是只读观测寄存器，写一律报 `wrErr`。队列配置走 SCHED 通路，与 GEMM/DMA 队列指令之间**没有顺序保证**，软件必须在该队列发第一条指令之前完成配置；运行中改配置需自行保证该队列已空。

`IDLE` 寄存器已删除：SCHED 不再提供可读的 idle 寄存器，`0x6C` 按保留地址处理（写报 `wrErr`、读报 `err=1/data=0`）。顶层 `idle` 端口仍与在途读表空、内存主接口空、flush 控制器空闲取与，只对硬件可见。

执行纪律：队头连续的 `QWR1/QWR2` 切片一拍并行执行（`wrErr` 为 per-lane pulse，`FAULT_CLEAR`/`RECOVER` 按 lane OR 归约）；`QRD`/`SIGNAL_EVENT`/`SIGNAL_TIMELINE`/`TRACE_TAG`/`FLUSH` 各独占一拍。因此 `QWR → SIGNAL → QRD` 天然保序。`QWR2` 的第二个地址是 `regBase+1`；指向 `0x00` 的 `QWR2` 会同时触发清除与 `wrErr`（`0x01` 合法而 `0x00` 的配对地址落在保留区），软件应只用 `QWR1` 写 `FAULT_CLEAR`/`RECOVER`。

顶层**没有 `faultClear` 端口**：清除故障的唯一通路是软件写 SCHED `0x00`。这保证清除动作与同步状态读走同一条按序通路，不会被 GEMM/DMA 的 WAIT/FENCE 阻塞。

`POLL_EQ`/`ATOMIC_RMW` 由 GEMM/DMA 队列自己的同步执行点 `QueenEndpointSync` 执行（第 8 章）：`POLL_EQ` 只阻塞本队列队头，`ATOMIC_RMW` 发出即放行。两者都不产生 CPU 可见完成通知。SCHED 端点不再执行这两条命令。

---

## 15.1 GEMM/DMA 队列的 Queen 内部寄存器窗口 `0x300..0x3FF`

`QWR1/QRD endpoint=GEMM/DMA` 落在 `0x300..0x3FF` 的访问由 Queen 队列侧就地消费，**不转发给设备**，也不占设备命令流。该段由本队列的 `QueenLoopReplay` 独占（接在队列读侧出口与 `QueenEndpointSync` 之间），是 `0x300..0x3FF` 的唯一归属者。

**设备侧义务：10 位寄存器地址的 `0x300..0x3FF` 段整体是 DSA 侧寄存器空间、只是由 Queen 实现，设备寄存器排布不得使用该段**（现状 WorkerBee 最大 `0x4C`、ForagerBee `numCfg = 0x23`，均无冲突）。设备侧不需要改已有排布、也不需要收窄地址空间，但设备文档必须声明不使用该段；软件写向该段的 `QWR1`/`QRD` 永远不会到达设备。

poll 配置是初始化期静态配置，不该占 DSA 侧地址段，因此 `POLL_INTERVAL`/`POLL_TIMEOUT` 位于 SCHED `0x02..0x05`（第 15 章）。软件必须在入队含 `POLL_EQ` 的队列命令**之前**写好，运行期不再调整。

| 地址 | 名称 | 访问 | 复位值 | 功能 |
|---|---|---|---|---|
| `0x300..0x33F` | GEMM 循环块 | QWR1/QRD | 0 | 块基址 `0x300`，解码 `addr[9:6] === 0xC`，寄存器排布见下表 |
| `0x340..0x37F` | DMA 循环块 | QWR1/QRD | 0 | 同上，块基址 `0x340`，解码 `addr[9:6] === 0xD` |
| `0x380..0x3FF` | 保留 | — | 0 | 写报该端点 `wrErr`（fault kind=1），读报 `err=1/data=0` |

写另一条队列的循环块同样报 `wrErr`（fault kind=1），读由本级应答 `err=1/data=0`；两者都不转发给设备。**循环块配置寄存器不随 flush 复位**，flush 只清执行态。

### 15.1.1 循环块寄存器（块内偏移）

| 偏移 | 名称 | 访问 | 复位值 | 功能 |
|---|---|---|---|---|
| `+0x00` | `LOOP_ITER` | RW | 0 | 迭代轮数 N（`>= 1`）。写 0 报 kind=6/code 0 并保持原值 |
| `+0x01` | `LOOP_START` | WO | — | 写入即启动循环；读回 `err=1/data=0` |
| `+0x02` | `LOOP_NSTEP` | RW | 0 | 参与步进的表项数 `0..loopParticipants`；启动时越界报 code 3 |
| `+0x03` | `LOOP_NRAW` | RW | 0 | 原始槽个数 `0..4`；启动时越界报 code 3 |
| `+0x04` | `LOOP_LEFT` | RO | 0 | 剩余轮数（含当前这一轮）。写报 code 2 |
| `+0x05..+0x07` | 保留 | — | 0 | 写报 code 2，读报 `err=1/data=0` |
| `+0x08 + 2k` | `LOOP_ADDR[k]` | RW | 0 | 步进项 k 的设备地址（10 bit），必须 `< 0x300`，否则报 code 1 且该项不置 `en_k` |
| `+0x09 + 2k` | `LOOP_STEP[k]` | RW | 0 | 步进项 k 的步长（32 bit，按 2^32 回绕，不饱和） |
| `+0x28 + 3j` | `LOOP_RAW_INST[j]` | RW | 0 | 原始槽 j 的 32 位指令字；写入时校验（15.1.3），非法报 code 4 且不置 `rawEn_j` |
| `+0x29 + 3j` | `LOOP_RAW_RS1[j]` | RW | 0 | 原始槽 j 的 `rs1` |
| `+0x2A + 3j` | `LOOP_RAW_RS2[j]` | RW | 0 | 原始槽 j 的 `rs2` |
| `+0x34..+0x3F` | 保留 | — | 0 | 同 `+0x05` |

`k = 0 .. cfg.loopParticipants - 1`（默认 4，上限 16），`k >= loopParticipants` 的表项偏移按保留处理；`j = 0..3` 固定 4 个原始槽。`en_k` 由「`LOOP_ADDR[k]` 被合法写过」置位，`rawEn_j` 由「`LOOP_RAW_INST[j]` 被合法写过」置位，`iterValid` 由「`LOOP_ITER` 被合法写过」置位，三者复位清零、不随 flush 复位。

### 15.1.2 循环执行

`LOOP_START` 独占一拍消费，写入时做启动校验：`iterValid = 0` 报 code 0；`LOOP_NSTEP > loopParticipants`、`LOOP_NRAW > 4`、`k < NSTEP` 中有 `en_k = 0`、`j < NRAW` 中有 `rawEn_j = 0`、`NSTEP == 0 && NRAW == 0` 均报 code 3。校验失败只报 fault、**不进入执行态**，命令流按原序继续推进。

`LOOP_START` 必须等**本队列设备侧在途读全部返回**才生效；等待期间原地等待、不消费、不报错。这是响应归属的时间分界点（见下）。

执行态下本队列命令流整体停在循环控制器，每轮按三相合成命令注入下游：

| 相 | 行为 |
|---|---|
| 读回 | 按 `k = 0..NSTEP-1` 合成 `QRD`（`addr = LOOP_ADDR[k]`），按 `lanes` 条一组下发；应答按请求序写入 `acc_k` |
| 写出 | 按 `k = 0..NSTEP-1` 合成 `QWR1`（`addr = LOOP_ADDR[k]`、`rs1 = acc_k + LOOP_STEP[k]`），按 `lanes` 条一组下发 |
| 原始槽 | 按 `j = 0..NRAW-1` 逐个下发（每组 1 条，lane 0 有效） |

收齐一轮的读回才进入写出相；`LOOP_ITER = N` 时总共执行 N 轮，**每一轮都先读回再写**，不缓存首轮值。`LOOP_STEP[k] = 0` 合法（每轮写回同一值）。多个表项配同一地址不检查、不报错。原始槽不步进。

循环读回**不经前端**、不占 `QueenQrdTracker` 的在途表槽；执行态期间到达的设备读应答归循环控制器，其余时间归指令流。循环块寄存器的 `QRD` 由本级就地应答，为保住 QRD 按请求序退休，只在**本队列设备侧没有在途读**时才应答。

**设备侧义务（循环读回累加依赖）**：**同一端点上先接受的写 beat 必须对后接受的 READ beat 可见**。`QueenDsaRegIf` 的 shadow 语义（写接受即更新、读组合读出）已满足；接真实 WorkerBee/ForagerBee 前须核对。

`LOOP_STATE`（SCHED `0x7A`）与 `LOOP_LEFT_*`（`0x7B`/`0x7C`）在循环期间可读；`LOOP_ABORT`（`0x7D`）立即终止对应队列的循环——清执行态、保留配置寄存器，已注入下游的命令无法收回。

flush 期间循环控制器 `in.ready` 恒 1 让队列排空并整包丢弃，清执行态与 sticky abort 位，配置寄存器保留；循环控制器的 `idle` 纳入顶层 `dispatchIdle` 与 flush 排空条件。

### 15.1.3 原始槽的合法性

原始槽是软件手写的指令字、绕过前端合法性检查，写入 `LOOP_RAW_INST[j]` 时校验，非法报 kind=6/code 4 且不置 `rawEn_j`：

| 校验项 | 合法值 |
|---|---|
| `inst[14:12]`（funct3） | 必须 `3'b011`（QCTRL）；`QWR1`/`QWR2`/`QRD` 一律非法 |
| `inst[29:26]`（cmd） | `FENCE(0)`/`WAIT_EVENT(1)`/`WAIT_TIMELINE(2)`/`SIGNAL_TIMELINE(3)`/`SIGNAL_EVENT(4)`/`TRACE_TAG(5)`/`POLL_EQ(6)`/`ATOMIC_RMW(8)`/`RUN(9)`；`7`（保留）、`10`（`FLUSH`）、`11..15` 非法 |
| `inst[25]` | 只有 `SIGNAL_EVENT` 可为 0/1，其余必须为 0 |
| `inst[31:30]`（endpoint） | 必须等于本队列（GEMM=`0`、DMA=`1`） |

opcode 不校验：下游只解 funct3/cmd/aux/addr/rs1/rs2。执行位置由指令类型决定——`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 由 `QueenEndpointSync` 消费且**不发到设备**，`FENCE`/`WAIT_*`/`TRACE_TAG` 由 `QueenEndpointCtrl` 消费，`RUN` 由 `QueenDsaAdapter` 下发设备（`swTag = rs2` 原样透传，N 轮内逐字相同）。

### 15.1.4 循环故障（fault kind=6）

`io.wrErr`（窗口内非本块地址、另一条队列的块的写）报 **kind=1**；循环机制自身的非法情形报 **kind=6**，endpoint 恒为发起该循环的队列号：

| code | 情形 | 处理 |
|---|---|---|
| 0 | 写 `LOOP_ITER = 0`；或 `LOOP_START` 时 `iterValid = 0` | 丢弃该写（保持原值）/ 不启动 |
| 1 | 写 `LOOP_ADDR[k] >= 0x300` | 丢弃该写，不置 `en_k` |
| 2 | 写/读本块保留偏移（含 `k >= loopParticipants` 的表项） | 丢弃该写 / 读回 `err=1` |
| 3 | 启动校验失败（`NSTEP`/`NRAW` 越界、表项未配置、`NSTEP == 0 && NRAW == 0`） | 不启动 |
| 4 | 原始槽 `inst` 非法（15.1.3） | 丢弃该写，不置 `rawEn_j` |
| 6 | 设备读回 `err=1` | **abort** |
| 5、7 | 保留 | — |

配置期非法与启动校验失败**不 abort**（此时没有循环在跑）；读回 `err=1` 触发 abort：清执行态回到直通态，配置寄存器保留，`LOOP_STATE` 的「已 abort」位 sticky 到下一次 `LOOP_START` 或 flush。

### 15.1.5 软件流程示例

```text
QWR1 endpoint=SCHED, 0x070, 0x00010000    // GEMM 队列基址（必须先配，否则 GEMM lane 不 ready）
QWR1 endpoint=SCHED, 0x071, 0x00020000    // DMA 队列基址
QWR1 endpoint=SCHED, 0x072, 8             // GEMM 队列容量（0 = 禁用）
QWR1 endpoint=SCHED, 0x073, 8             // DMA 队列容量
QWR1 endpoint=GEMM, 0x300, 4              // LOOP_ITER = 4 轮
QWR1 endpoint=GEMM, 0x302, 1              // LOOP_NSTEP = 1
QWR1 endpoint=GEMM, 0x303, 1              // LOOP_NRAW = 1
QWR1 endpoint=GEMM, 0x308, 0x040          // LOOP_ADDR[0] = 设备寄存器 0x040
QWR1 endpoint=GEMM, 0x309, 1              // LOOP_STEP[0] = +1
QWR1 endpoint=GEMM, 0x328, <RUN 指令字>    // LOOP_RAW_INST[0] = QCTRL RUN endpoint=GEMM
QWR1 endpoint=GEMM, 0x301, 1              // LOOP_START
QRD  rd, endpoint=SCHED, 0x7A             // 循环期间读 LOOP_STATE
QRD  rd, endpoint=SCHED, 0x7B             // 剩余轮数
QWR1 endpoint=SCHED, 0x07D, 0x1           // 需要时终止 GEMM 循环
QWR1 endpoint=SCHED, 0x000, 0             // 处理完后清 fault（若有）
```

循环块的配置写与 `LOOP_START` 必须落在**本队列自己的命令流**里（SCHED 侧的 `QWR1` 写循环块报 `wrErr`）。指令队列只在含 `RUN` 或 `QRD` 边界槽的包上推进读指针，因此承载循环块配置与 `LOOP_START` 的包必须以一条 `RUN` 或 `QRD` 收尾，否则该包不会被取指。

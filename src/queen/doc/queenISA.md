# Queen V2 扩展指令集及 DSA 软硬接口约束

## 1. 范围与架构边界

Queen 使用 RISC-V `custom-0`，固定 `opcode=7'b0001011`。

Queen 面向四个对等端点：

| endpoint | 名称 | 职责 |
| :---: | :--- | :--- |
| `2'b00` | GEMM | 矩阵计算 DSA |
| `2'b01` | DMA | 数据搬运 DSA |
| `2'b10` | VPU | 向量计算 DSA |
| `2'b11` | SCHED | 共享同步资源与状态配置 |

VPU 不归 Scheduler 调度或管理。Scheduler 只调度 GEMM 和 DMA，并提供 timeline、event/hwLock 等共享同步资源。SCHED endpoint 表示 Queen Scheduler 本身。Scalar Core decoder 根据 endpoint 直接分流：VPU 目标指令直接送入 VPU 前端，不进入 Queen；GEMM、DMA 和 SCHED 目标指令送入 Queen。

**`endpoint=2'b10` 送到 Queen 是非法指令**（前端报 trap cause 4 `endpoint`）。Queen 没有 VPU 队列，收下它就永远没有消费者；报错而不是让指令滞留，是为了让误路由立刻可见。

- `FENCE` 只在 GEMM/DMA 命令队列中等待目标设备 idle，`endpoint=SCHED/VPU` 为非法编码。Scheduler 派发路径不做任何条件等待；跨设备先后顺序由消费者队列一侧的 `FENCE`/`WAIT_*` 表达。
- `WAIT_EVENT/WAIT_TIMELINE` 携带 target endpoint：GEMM/DMA 在其命令队列处等待，VPU 在其后端派发队列处等待，`endpoint=SCHED` 为非法编码。
- `QWR1/QWR2` 只写 DSA 内部的配置寄存器，`QCTRL RUN` 关闭当前配置组并启动设备；Queen 不保存配置影子，设备用 credit 告知还能接受多少条 `RUN`，`QWR`/`QRD` 不受 credit 门控（见 6.4）。
- `SIGNAL_EVENT/SIGNAL_TIMELINE` 在 GEMM/DMA/SCHED 三个端点都合法，由该端点自己的同步执行点按程序序执行并更新集中管理的同步资源；同步资源的存放位置与 wait 指令的执行位置是两个不同概念。
- `POLL_EQ/ATOMIC_RMW` 只在 GEMM/DMA 命令队列里执行（`endpoint=SCHED` 为非法编码），由该队列自己的同步执行点消费，阻塞范围限于本队列。
- event/timeline 资源由软件通过读取 Queen 资源寄存器申请，申请/分配/消费协议不在本 ISA 中定义。资源申请成功后的 signal/wait 由 ISA 触发。
- 除 ISA signal 外，GEMM/DMA 完成也可以更新同一套 event/timeline。这类更新不占指令编码，目标由软件在提交前写入端点配置并由硬件在完成点应用，具体映射与可见性由 Queen 硬件规格定义；软件用同一条 wait 观察两类来源。
- `TRACE_TAG` 通过 endpoint 选择记录位置。GEMM/DMA/SCHED 的记录由 Queen 在该端点**派发口**消费指令时就地产生，指令本身不下发给设备；VPU 的记录由 VPU 前端自行产生。
- **V2 不提供 Queen 侧完成通知机制**：没有 notify 位、没有 notify pulse、没有通知计数寄存器。`inst[25]` 除 `SIGNAL_EVENT` 的 set/clr 外一律为保留位，必须为 0。
- CPU 感知完成走两条通路：单引擎完成由**设备自己的中断**上报；跨引擎条件由 event/timeline 表达，`WAIT_*` 在硬件里阻塞派发，CPU 不参与（见第 15 章）。
- 除 `QRD` 外，Queen 指令均为异步操作，前端接受入队后即可退休。标量核 RISC-V `FENCE` 只约束 CPU 侧退休与规定的内存访问顺序，不等待已退休异步命令对应的 DSA/VPU 执行完成。等待 GEMM/DMA idle 必须另向 Queen 发送 DSA fence；VPU 完成等待由 VPU 侧机制保证。
- GEMM/DMA 两条指令队列是**内存队列**：指令先写进软件指定的内存环，再由队列读侧取回派发。软件必须先配置基址/容量，并让每组配置写以 `RUN`（或 `QRD`）收尾，详见 2.4。

---

## 2. 通用规则

### 2.1 指令类别

`inst[14:12]` 为完整的 3-bit `funct3`：

| funct3 | 助记符 | 功能 |
| :---: | :--- | :--- |
| `3'b000` | `QWR2` | 将两个 CPU GPR 写入两个相邻 DSA 寄存器 |
| `3'b001` | `QWR1` | 将一个 CPU GPR 写入任意 DSA 寄存器 |
| `3'b010` | `QRD` | 读取一个 DSA 寄存器到 CPU GPR |
| `3'b011` | `QCTRL` | fence、同步、tracing、polling 与 atomic |
| `3'b100`–`3'b111` | Reserved | V2 必须解码为非法指令 |

### 2.2 DSA 配置与提交

配置寄存器位于 DSA 内部，Queen 不保存配置影子，也不生成配置快照。`QWR1/QWR2` 是按序转发的寄存器写，`QCTRL RUN` 是启动命令。配置寄存器之间不存在写入先后依赖，软件可以按任意顺序写入。

- CPU 顺序发送 Queen ISA 指令；Scalar Core decoder 先按 endpoint 选择 Queen 或 VPU 前端。指令握手时，对应前端锁存指令和 PC、预留完整请求 entry，所需 GPR 操作数按 CPU 接口约定在下一周期返回并锁存到该 entry。除 `QRD` 外，前端入队成功即满足退休条件。
- 后端按目标端点的指令顺序转发配置写，`RUN` 不得越过同端点此前的 `QWR`。
- 一个配置组指两次 `RUN` 之间的全部 `QWR`。设备把配置组写入当前打开的配置缓冲，在收到 `RUN` 之前不得执行。
- 同一寄存器被重复写入时，以最后一笔按序处理的值为准。
- `RUN` 关闭当前配置组并启动目标 DSA；该动作可以晚于 CPU 指令退休。
- 设备必须保证已启动的配置不被后续配置写修改：配置缓冲在被执行上下文取走前不得复用，取走后即归还 credit（见 6.4）。
- `RUN` 独占一个派发 beat，设备在该 beat 上用命令通道的 ready 告知能否接受新启动；纯写 beat 恒可写，`QRD` 只被 Queen 自己的读响应缓存反压，与设备忙闲无关。ready 为 0 时 `RUN` 停等，不得丢弃命令。只有前端也无法继续缓存请求时，才向 CPU 施加 backpressure。
- `RUN` 之后新的 `QWR` 开启新的配置组，不得修改已启动的配置。

`QCTRL` 使用 `rs1/rs2` 携带完整动态操作数，不用于拼接多指令 payload。

### 2.3 CPU GPR 使用原则

- 动态地址、timeline 值、event mask、比较值和 atomic operand 使用 `rs1/rs2`。
- endpoint、寄存器地址、command 和小型模式字段使用指令立即数字段。
- `rd` 只用于返回结果，不作为输入操作数。
- 每条 Queen 指令最多读取两个 GPR，软件封装通常只需使用 `t0/t1` 等 caller-saved 临时寄存器，不会形成明显寄存器压力。

使用 GPR 传递 32-bit 动态参数可以避免 2～4 条指令拼成一个有状态 macro，也避免 macro 中途发生异常、队列阻塞或上下文切换时的恢复问题。

### 2.4 GEMM/DMA 内存队列的软件约定

GEMM/DMA 两条端点队列是**内存队列**：CPU 发出的指令先写进软件指定的内存环，再由队列读侧取回并派发给设备。环上以 **32 字节的包**为单位，一包最多装 5 条指令（16 bit 包头 + 240 bit 载荷，槽宽 80 或 48 bit），包内布局由硬件负责，软件不构造也不解析。软件必须遵守下面几条约定。

**配置先行**（寄存器映射见 `queenHarewareInterface.md` 第 15 章）：

| 地址 | 名称 | 读写 | 说明 |
| :--- | :--- | :--- | :--- |
| `0x70` | `Q_BASE_GEMM` | RW | 队列基址（字节），低 5 位必须为 0（32 字节对齐） |
| `0x71` | `Q_BASE_DMA` | RW | 同上 |
| `0x72` | `Q_CAP_GEMM` | RW | 容量（**包数**），0 = 该队列不准入 |
| `0x73` | `Q_CAP_DMA` | RW | 同上 |
| `0x74..0x77` | `Q_WPTR_*` / `Q_RPTR_*` | RO | 已提交写指针 / 读指针（包序号），调试用 |
| `0x78` | `Q_OSTATE` | RO | 队列状态（`{rdOutstanding, wrOutstanding, empty}`，位宽 `QueenConfig.qStateWidth`；地址 bit0 选队列，故该地址恒给 GEMM 队列），调试用，正常运行不轮询 |
| `0x79` | `Q_PACK_TIMEOUT` | RW | 打包超时（cycle，8 bit，两条队列共用），复位 8，0 = 不等待 |

- 这组寄存器在 SCHED 地址空间，**只能由 `QWR1` 访问**：`QWR2` 的 `regBase` 只有 6 位（覆盖 `0x00..0x3F`），够不到该区；用 `QWR2` 指向该区按非法写地址报 `wrErr`。`0x74..0x78` 是只读观测寄存器，写一律报 `wrErr`；`0x79` 是配置类寄存器，可读可写，**不随 flush 复位**。
- 复位后 `Q_BASE_*`/`Q_CAP_*` 全为 0，两条队列都「不准入」：CPU 发 GEMM/DMA 指令会一直等前端 ready，不报错也不丢指令。
- **顺序约定**：这些寄存器走 SCHED 通路，与 GEMM/DMA 队列指令之间**没有顺序保证**。软件必须在该队列发出第一条指令之前完成基址与容量配置；运行中改配置需自行保证该队列已空。
- 配置非法（基址未 32 字节对齐、`基址 + 容量 × 32` 越出地址空间、容量超过 `QueenConfig.cmdRingDepth`）时该队列不发任何总线请求，并报 kind=5/code 1。
- 容量单位是**包**而非指令：准入按「已写入未消费 + 打包中/待写 + 本批与下一批」折算成包数来卡，最坏批次下 `Q_CAP_*` 至少要 `instructionLanes + 2`（默认 4 lane 时为 6）才可能收下第一批指令。`cmdRingDepth` 默认 32 包 = 1 KB。

**打包与封口**：写侧把收到的指令槽攒进一个 256 bit 累加器，凑满、下一槽放不下、`cnt == 5`、剩余不足 48 bit，或收到 `RUN`/`QRD` 时立即封口并写出；都没触发时等满 `Q_PACK_TIMEOUT` 拍后封口。`Q_PACK_TIMEOUT = 0` 表示不等超时，累加器里只要有槽就立刻封口。超时只影响包密度（进而影响容量占用与取指延迟），不改变指令顺序。

**提交边界**：队列包只有在**同一包里含 `RUN`（`QCTRL cmd=4'b1001`）或 `QRD`** 时，才会在它的写响应返回后提交给读侧；一个既无 `RUN` 也无 `QRD` 的包永远不会被取指执行。因此**每组配置写必须以一条 `RUN`（或 `QRD`）收尾**——边界包把它之前的包一并提交。

**写侧应答即退休**：GEMM/DMA 指令在队列写侧收下即应答，CPU 侧指令照常退休，此时该指令可能还在写内存的路上；`QRD` 例外，要等读侧真正执行后才经 `asyncRd` 应答。写内存阶段失败无法回溯成同步异常，只能报 kind=5/code 0（见 16.3）。

**容量与在途**：队列满时前端 ready 拉低，CPU 被反压，指令不丢不重；已开头的写突发必须发完，flush 也不能掐断。`QRD` 在前端接受时就占用在途表槽位，`qrdDepth` 是系统内 QRD 总数上限（已接受未执行 + 执行中 + 已响应未退休），软件发出的 QRD 总量不得超过它。

---

## 3. `QWR2`：相邻双寄存器写

`QWR2` 将 `rs1` 写入 `regBase`，将 `rs2` 写入 `regBase+1`。

| Field | Bits | Name | Description |
| :--- | :--- | :--- | :--- |
| `inst[31:30]` | 2 | endpoint | GEMM/DMA/VPU/SCHED |
| `inst[29:25]` | 5 | regBase[4:0] | 第一个 DSA 寄存器地址的低 5 位 |
| `inst[24:20]` | 5 | rs2 | CPU 源寄存器 2 |
| `inst[19:15]` | 5 | rs1 | CPU 源寄存器 1 |
| `inst[14:12]` | 3 | funct3 | 固定 `3'b000` |
| `inst[11]` | 1 | regBase[5] | 地址第 5 位；`regBase = {inst[11], inst[29:25]}`，只允许 `0..62` |
| `inst[10:7]` | 4 | rsv | V2 固定为 0 |
| `inst[6:0]` | 7 | opcode | 固定 `7'b0001011` |

约束：

- `regBase=63` 为非法指令，保证 `regBase+1` 不越出 6-bit 地址窗口。
- `QWR` 不携带提交语义，提交由 `QCTRL RUN` 承担。
- 在 Queen→DSA 原生接口上 `QWR2` 是**一条双地址写命令**（`WRITE2`，携带 `reg0Addr/reg1Addr` 与 `data0/data1`），不拆成两条单写；两个寄存器必须同时生效。见 Queen 硬件接口约束 5.2。
- 高频配置寄存器对应该在 DSA 寄存器表中按偶数/奇数或连续地址成对布局。
- 非相邻寄存器使用两条 `QWR1`，不得为少数非相邻场景恢复 `rs2Addr` 字段。
- 相邻双写释放了原 `rs2Addr` 占用的编码空间，使 `funct3` 恢复为标准 `[14:12]`。

伪汇编：

```text
qwr2 endpoint, regBase, rs1, rs2
```

---

## 4. `QWR1`：任意单寄存器写

| Field | Bits | Name | Description |
| :--- | :--- | :--- | :--- |
| `inst[31:30]` | 2 | endpoint | GEMM/DMA/VPU/SCHED |
| `inst[29:20]` | 10 | regAddr | DSA 寄存器地址 `0..1023` |
| `inst[19:15]` | 5 | rs1 | CPU 源寄存器 |
| `inst[14:12]` | 3 | funct3 | 固定 `3'b001` |
| `inst[11:7]` | 5 | rsv | V2 固定为 0 |
| `inst[6:0]` | 7 | opcode | 固定 `7'b0001011` |

伪汇编：

```text
qwr1 endpoint, regAddr, rs1
```

---

## 5. `QRD`：DSA 寄存器读

`QRD` 使用标准 RISC-V `rd[11:7]` 作为 CPU 目的寄存器。

| Field | Bits | Name | Description |
| :--- | :--- | :--- | :--- |
| `inst[31:30]` | 2 | endpoint | GEMM/DMA/VPU/SCHED |
| `inst[29:20]` | 10 | regAddr | DSA 寄存器地址 `0..1023` |
| `inst[19:15]` | 5 | rsv | V2 固定为 0 |
| `inst[14:12]` | 3 | funct3 | 固定 `3'b010` |
| `inst[11:7]` | 5 | rd | CPU 目的寄存器 |
| `inst[6:0]` | 7 | opcode | 固定 `7'b0001011` |

`QRD` 的完成由 `asyncRd` 写回表达——CPU 用 rd 记分板清依赖即可，**Queen 不提供退休通告端口**。`rd=x0` 的读没有写回，按 fire-and-forget 处理；读错误照常写回，但数据是哨兵值 `0xdeadbeef`，同时记 fault kind=4。CPU 顺序发送请求，Queen 按 `QRD` 请求顺序返回，因此请求/响应接口不需要 transaction ID。

即使允许多个 `QRD` 在途，CPU 也只需按顺序保留目的 `rd`，将第 N 个读响应对应到第 N 个读请求。不同端点的读延迟可以不同，但 Queen 不得将后发请求的响应提前返回；实现可以串行处理读请求，或在内部缓存早到响应以维持顺序。写与控制指令不产生读响应，不占用该响应顺序。

读取 DSA 配置寄存器时，读请求不得越过同端点此前的配置写入；配置值由设备按序返回，Queen 不缓存配置影子。读取资源分配寄存器可能包含申请副作用，其协议由 Queen 寄存器表定义；对 `rd=x0` 的读请求也必须执行一次，只有 CPU 写回结果被丢弃。

实现口径：Queen 在**前端接受**时就把 QRD 压入在途表（默认 `qrdDepth=16`，可配），按程序序写回并内部出队；GEMM/DMA/SCHED 三个来源各有一个响应 FIFO 吸收跨端点乱序。**同端点读响应必须按请求序返回是设备硬义务**——Queen 的表项不存寄存器地址、不打 tag，队头只按来源配对，设备乱序返回会把数据写进错误的 `rd` 且无法检测。SCHED 端点的寄存器映射见 `queenHarewareInterface.md` 第 15 章。

伪汇编：

```text
qrd rd, endpoint, regAddr
```

---

## 6. `QCTRL`：控制与同步指令

### 6.1 通用布局

| Field | Bits | Name | Description |
| :--- | :--- | :--- | :--- |
| `inst[31:30]` | 2 | endpoint | `FENCE/WAIT_EVENT/WAIT_TIMELINE/TRACE_TAG/RUN` 的执行端点；`SIGNAL_*` 取 GEMM/DMA/SCHED；`POLL_EQ/ATOMIC_RMW` 取 GEMM/DMA；`FLUSH` 固定 SCHED |
| `inst[29:26]` | 4 | cmd | 控制命令类型 |
| `inst[25]` | 1 | flag / rsv | SIGNAL_EVENT 的 set/clr；其他所有命令为保留位，必须为 0 |
| `inst[24:20]` | 5 | rs2 | CPU 源寄存器 2，未使用时必须为 `x0` |
| `inst[19:15]` | 5 | rs1 | CPU 源寄存器 1，未使用时必须为 `x0` |
| `inst[14:12]` | 3 | funct3 | 固定 `3'b011` |
| `inst[11:7]` | 5 | aux | timeline/event/op 等小型立即数 |
| `inst[6:0]` | 7 | opcode | 固定 `7'b0001011` |

### 6.2 cmd 分配

| cmd | 名称 | endpoint 规则与执行位置 |
| :---: | :--- | :--- |
| `4'b0000` | `FENCE` | GEMM/DMA 队列等待 idle；SCHED/VPU 非法 |
| `4'b0001` | `WAIT_EVENT` | GEMM/DMA 命令队列或 VPU 后端派发队列；SCHED 非法 |
| `4'b0010` | `WAIT_TIMELINE` | GEMM/DMA 命令队列或 VPU 后端派发队列；SCHED 非法 |
| `4'b0011` | `SIGNAL_TIMELINE` | GEMM/DMA/SCHED 均可，由该端点的同步执行点执行并更新同步资源 |
| `4'b0100` | `SIGNAL_EVENT` | GEMM/DMA/SCHED 均可，由该端点的同步执行点执行并更新同步资源 |
| `4'b0101` | `TRACE_TAG` | endpoint 指定 GEMM/DMA/SCHED 记录位置，Queen 派发口消费；VPU 由 VPU 前端定义 |
| `4'b0110` | `POLL_EQ` | GEMM/DMA 命令队列的同步执行点；SCHED/VPU 非法 |
| `4'b0111` | Reserved | V2 必须解码为非法指令 |
| `4'b1000` | `ATOMIC_RMW` | GEMM/DMA 命令队列的同步执行点；SCHED/VPU 非法 |
| `4'b1001` | `RUN` | endpoint=GEMM/DMA，关闭当前配置组并启动设备；SCHED 非法，VPU 由 VPU 前端定义 |
| `4'b1010` | `FLUSH` | endpoint 固定 SCHED，触发一次恢复流程（6.5） |
| 其他 | Reserved | V2 必须解码为非法指令 |

### 6.3 `inst[25]` 按 cmd 复用

| cmd | bit25 名称 | 为 0 | 为 1 |
| :--- | :--- | :--- | :--- |
| `SIGNAL_EVENT` | flag | 清除 event bit | 置位 event bit |
| 其他全部 cmd（含 `FENCE/WAIT_*/POLL_EQ/RUN`） | rsv | 合法 | 非法指令 |

V2 删除了完成通知机制，因此除 `SIGNAL_EVENT` 外 bit25 不再承载任何语义。前端对非 0 值报非法指令，该检查先于空组 `RUN` 判定。

### 6.4 `RUN`：配置组提交与 DSA 启动

`RUN` 是唯一的 DSA 启动命令。配置数据全部由 `QWR` 写入设备，`RUN` 本身不携带配置。

```text
endpoint  = GEMM / DMA
cmd       = 4'b1001
rs1       = 忽略（保留，建议 x0）
rs2       = swTag（可选，原样透传；0 表示沿用设备 TRACE_TAG 寄存器值）
aux       = 0
```

- `RUN` 关闭当前配置组并启动目标设备；设备在收到 `RUN` 之前不得执行该组配置。
- `RUN` 按序派发，不得越过同端点此前的 `QWR`；同端点的 `FENCE/WAIT_*` 仍按队头阻塞规则处理。
- `swTag` 取整个 `rs2` 值，透传为 completion 的 trace 字段，不影响执行语义。`rs2` 为 0 时设备沿用其公共区 `TRACE_TAG` 寄存器（`0x0A0`）的当前值。**不设 8-bit `cmdTag`，`rs1` 不参与执行**。操作数在次拍才返回，因此它们的取值不构成前端非法指令条件。
- `endpoint=SCHED` 为非法编码。VPU 的启动由 VPU 前端自行定义，不进入 Queen。
- 硬件完成信号目标 `HW_SIGNAL_TARGET/HW_SIGNAL_MASK` 是设备公共契约区寄存器（固定地址 `0x080/0x081`，见 Queen 硬件接口约束第 13 章），由 `QWR` 在 `RUN` 之前写入；设备在 `RUN` 被接受（`start`）当拍采样，完成时随 completion 回传，Queen 不保存副本。

配置组与 credit：

- Queen 为每个 GEMM/DMA 端点维护一个 openGroup 标志：`QWR` 置位，`RUN` 清零。`RUN` 时 openGroup 为 0 即空配置组，在前端报非法指令。
- 流控只门控 `RUN`：`QWR` 恒可写，`QRD` 只看 Queen 读响应通路。`RUN` beat 要求设备 ready 为 1，被接受即占用一个设备内部 credit；Queen 侧不读 credit 计数、不另设计数器，也没有独立的 `ready_start` 端口。
- credit 只表示“设备还能接受多少条 `RUN`”，归还点由设备自定（取走配置即还或完成时还），Queen 只看电平。设备须在自己的规格中写明归还点与初值；无论哪种，credit 不足都必须反压而不是报错丢弃。
- ready 为 0 时该 `RUN` beat 停等。因为 `RUN` 独占 beat，同组的配置写已在更早的 beat 发出，不会被它拖住。该端点后续指令仍按程序序等待，另一端点不受影响。
- 派发是并行的：只有 `QWR1/QWR2` 可以合并进一个 beat（至多 `nativeWidth` 条），任何 `QCTRL`/`QRD` 独占一个 beat。因此同端点一包内的多条 `RUN` 会分多个 beat 下发，设备同拍只会看到一条 `RUN`，且它不与任何配置写同拍。
- 设备侧义务：`RUN` 被接受后，后续 `QWR` 不得改变该 `RUN` 已提交的配置；要重叠配置准备与执行，设备需自行保证这一点（通常需要双缓冲）。DSA 侧实现不在本文范围内。

### 6.5 `FLUSH`：恢复流程触发

```text
endpoint = SCHED
cmd      = 4'b1010
aux      = 0
flag     = 0
rs1/rs2  = 忽略
```

`FLUSH` 与写 SCHED `0x01 RECOVER`、CPU 侧 `flushReq` 端口是**同一条恢复流程的三个触发源**，语义完全相同。四相 req/ack 握手、丢弃规则与完成条件见 `queenHarewareInterface.md` 第 5.5 节。

软件可见效果：

- 在途与 flush 期间新接收的 `QRD` 一律以 `asyncRd` 回 `data=0xdeadbeef`（`rd=x0` 则不回写），不记 fault；
- 已派发给设备的 queued 命令被丢弃，运行中工作由设备终止或等完；
- event/timeline 清零、fault 清除、openGroup 清零；
- `POLL_INTERVAL`/`POLL_TIMEOUT` 是软件配置旋钮，**不随 flush 复位**（两条队列各自保持）。

**软件义务**：flush 期间 CPU 可以继续发指令——它们被接受并丢弃，QRD 立刻回 `0xdeadbeef`，不会挂死。但**持续不间断地发射会让静默窗永远重新计数、flush 永不完成**（`flushAck` 要求排空后连续 `flushQuietCycles` 拍无新指令）。软件最终必须安静下来；判别恢复是否结束看 QRD 是否还回 `0xdeadbeef`。

`FLUSH` 指令与 `RECOVER` 写只触发 Queen 自己与两个设备的恢复；sys 级广播 `flushReq` 是第三条触发源，它有效期间 Queen 一直停在 flush 态，直到 sys 收齐所有模块的 ack 后落下 req。

---

## 7. `FENCE`

### 7.1 GEMM/DMA 本地 fence

当 `endpoint` 为 GEMM 或 DMA 时，fence 进入对应 DSA 命令队列。在队头执行时检查对应设备的 idle 状态：

- GEMM fence：等待 GEMM 为 idle，然后才允许继续向 GEMM 派发后续命令。
- DMA fence：等待 DMA 为 idle，然后才允许继续向 DMA 派发后续命令。
- 非目标端点不因本地 fence 而停止派发；目标队列中 fence 之前的命令继续推进，后续命令不得越过 fence。

这里的 idle 指设备已完成此前工作，不只是输入端 `ready=1` 或接收 FIFO 为空；需要等待的读写响应也必须计入设备 idle 判定。fence 在前端入队后即已退休，等待过程发生在后端，不阻塞 CPU 退休。

```text
rs1   = x0
rs2   = x0
aux   = 0
```

fence 只解除派发阻塞，不产生任何 CPU 可见事件。CPU 若需要知道设备已排空，读设备自己的中断/状态，而不是等 Queen 通知。

`endpoint=VPU` 对 Queen `FENCE` 为非法编码。

### 7.2 `endpoint=SCHED` 非法

Scheduler 的派发路径不执行任何条件等待。单线程 CPU 上，等待 Scheduler 派发点的指令会让后续所有指令都无法发射，而解除条件往往正需要后续指令，因此 `FENCE` 的 `endpoint=SCHED` 定义为非法编码，前端必须报非法指令异常。

跨设备先后顺序不经过 Scheduler，而是写进消费者队列：需要 GEMM 在 DMA 完成后才开始，就把 `WAIT_EVENT`/`WAIT_TIMELINE` 或 `FENCE` 放进 GEMM 队列，由 GEMM 在自己的派发点等待。Scheduler 通路只承载 signal、polling、atomic 与 trace，不承载完成顺序。

标量核 RISC-V `FENCE` 与 Queen DSA fence 不等价：

- RISC-V `FENCE` 对应 CPU 侧的指令退休与规定的内存访问排序，不自动等待异步 DSA/VPU 执行 idle。
- Queen 配置写、控制命令以及 push 给 DSA/VPU 的操作，在前端接受时即可退休。即使这些指令已经退休，GEMM/DMA/VPU 后端也可能仍在执行。
- 需要等待 GEMM/DMA idle 后继续派发时，软件必须额外发送本地 DSA fence，不能只使用 RISC-V `FENCE`。
- Queen fence 本身也为异步指令：它保证对应后端的派发顺序，不保证 CPU 在其退休时观察到设备 idle。CPU 若需要在设备排空后恢复任务，依赖设备自己的完成中断，或通过 `QRD` 读取规定的完成状态；VPU 完成等待由 VPU 自身机制实现。

---

## 8. `WAIT_EVENT`

`WAIT_EVENT` 携带 target endpoint；资源统一保存在 Scheduler，等待操作在 endpoint 指定的位置执行：

| endpoint | wait 执行位置 | 阻塞范围 |
| :--- | :--- | :--- |
| GEMM | GEMM 命令队列的最终派发处 | 该 GEMM 队列中 wait 之后的命令 |
| DMA | DMA 命令队列的最终派发处 | 该 DMA 队列中 wait 之后的命令 |
| VPU | VPU 后端派发队列，由 VPU 实现 | 该 VPU 队列中 wait 之后的命令 |

`endpoint=SCHED` 为非法编码：Scheduler 派发路径不做条件等待，需要顺序约束的一方应把 wait 放进自己的消费者队列。

GEMM/DMA/VPU 的 wait 执行单元通过同步资源查询接口读取 Scheduler event 状态；读取共享资源不改变 VPU 独立管理的边界。条件满足时移除队头 wait 并继续派发，否则保持等待。wait 不阻止此前已经派发的任务继续运行。

```text
endpoint   = GEMM / DMA / VPU
rs1[31:0] = event mask
aux[4:0]  = event group ID
rs2        = x0
```

满足条件为所选 event bit 全部为 1：

```text
(event[group] & rs1) == rs1
```

wait 只查询，不申请、不消费、不修改资源，也不产生任何 CPU 可见事件。资源存放在 Scheduler 不改变 wait 的执行位置：VPU 的 wait 由 VPU 后端自己执行。

event/timeline 的原子申请与消费由软件按 Queen 资源寄存器协议管理：软件通过 `QRD` 获取空闲资源，申请成功后使用 signal/wait。本 ISA 不定义资源分配寄存器地址、申请失败返回值或消费/回收协议。

---

## 9. `WAIT_TIMELINE`

`WAIT_TIMELINE` 与 `WAIT_EVENT` 使用相同的 target endpoint 语义：

- GEMM/DMA：在对应命令队列的最终派发处等待。
- VPU：在 VPU 后端派发队列等待，由 VPU 侧实现。
- `endpoint=SCHED`：非法编码，处理方式同第 8 节。

timeline 资源由 Scheduler 集中管理，各 wait 执行单元通过同步资源查询接口获取值；等待只阻塞第 8 节规定的后续派发范围，不申请或消费 timeline，也不阻止已派发任务继续执行。

```text
endpoint   = GEMM / DMA / VPU
rs1[31:0] = target sequence
aux[2:0]  = timeline ID
aux[4:3]  = 0
rs2        = x0
```

wait 满足后只解除后续派发阻塞，不额外申请或消费 timeline，也不通知 CPU。

Scheduler 保存 8 个 32-bit 单调 timeline。等待条件为：

```text
(int32_t)(completed[timelineId] - targetSequence) >= 0
```

资源由软件通过 Queen 资源寄存器申请，申请成功后的 signal/wait 使用上述 timeline ID。单个 context 内最大在途距离必须小于 `2^31`。普通命令禁止清零 timeline；context reset 必须确认引用该资源的 GEMM/DMA/VPU 等待、执行和信号更新均已退出，不能只检查 Scheduler 暂存空闲。

软件不得在被 wait 阻塞的同一派发路径后方安排其唯一解除条件，否则会形成队头死锁。

---

## 10. `SIGNAL_TIMELINE`

`SIGNAL_TIMELINE` 的 `endpoint` 取 GEMM/DMA/SCHED，命令进入该端点自己的队列并由其同步执行点按程序序消费，更新集中管理的 timeline 资源。

```text
endpoint  = GEMM / DMA / SCHED
rs1       = sequence source；编码为 x0 时表示自增
aux[2:0]  = timeline ID
aux[4:3]  = 0
flag      = 0
rs2       = x0
```

更新规则取决于指令编码中的 `rs1` 索引，而不是读取值是否为 0：

```text
rs1 == x0: completed[timelineId] = completed[timelineId] + 1
rs1 != x0: completed[timelineId] = GPR[rs1]
```

显式写入的新值不得相对当前值回退；非法回退产生同步错误。timeline 只能通过 context reset 清零。

硬件完成源只能自增 timeline，不能赋值或清除。软件显式赋值与硬件自增不得指向同一 timeline；软件自增可以与硬件自增并存，同一时钟沿的多次自增按次数累加。timeline 的分配协议必须把这条约束包含进去。

三个端点的 signal 共享同一套 timeline 资源：同一拍多条 `SIGNAL_TIMELINE` 指向同一条 timeline 时，若其中只有一条是显式赋值则按该赋值生效，若有两条以上显式赋值则全部被抑制并报 kind=2 fault（code 为该 timeline ID）。

signal 入队或 CPU 指令退休不等于所代表的 DSA 工作完成。若软件用该 signal 表示 GEMM/DMA 完成，必须确保相应的 idle fence 在 signal 更新之前已经满足；不能仅因配置指令在 CPU 侧已退休而提前发布完成值。改用硬件完成源时，发布时机由该完成点的定义决定，可见性口径见 Queen 硬件规格；若该完成点不保证写可见，软件仍需在提交前使用 fence。

---

## 11. `SIGNAL_EVENT`

`SIGNAL_EVENT` 的 `endpoint` 取 GEMM/DMA/SCHED，命令进入该端点自己的队列并由其同步执行点按程序序消费，更新集中管理的 event 资源。

```text
endpoint   = GEMM / DMA / SCHED
rs1[31:0] = event mask
aux[4:0]  = event group ID
rs2        = x0
```

- `flag=1`：置位所选 event bit。
- `flag=0`：清除所选 event bit。

置位/清除只更新已由软件申请的资源状态，不构成资源申请、原子消费或回收指令。若 signal 表示工作完成，软件必须保证其发布时机满足对应完成依赖，与第 10 节相同。

硬件完成源对 event 只能置位，不能清除。同一 event bit 的软件置位、软件清除与硬件置位在硬件规格规定的提交顺序下生效；同一时钟沿的多个置位取或。

事件区另有**总线从口置位通路**（顶层 APB4 从口 `eventApb`，不占指令编码）：只解码事件组地址 `0x40..0x5F`，写入数据按位作为**写 1 置位**掩码，字节写使能之外的字节按 0 处理；从口只能置位，不能清除事件，也不能写时间线与其它寄存器。读访问与事件区以外的写访问不改变任何状态并回 `PSLVERR`。软件用 `QRD endpoint=SCHED` 读同一地址窗口的通路不受影响；清除事件仍只有 `SIGNAL_EVENT flag=0` 与 flush 两条通路。

---

## 12. `TRACE_TAG`

```text
endpoint    = tracing 记录位置
rs1[31:0] = tracing tag
rs2        = x0
flag       = 0
aux        = 0
```

`TRACE_TAG` 不使用 flag，直接通过 `endpoint` 选择记录位置：

- `endpoint=GEMM`：进入 GEMM 队列，在 GEMM 实际派发点消费并从 `gemmTrace` 吐出记录。
- `endpoint=DMA`：进入 DMA 队列，在 DMA 实际派发点消费并从 `dmaTrace` 吐出记录。
- `endpoint=SCHED`：进入 Scheduler 暂存，在 Scheduler 实际执行点消费并从 `schedTrace` 吐出记录。
- `endpoint=VPU`：由 Scalar Core decoder 直接送入 VPU 队列，在 VPU 实际派发点记录，不进入 Queen。

记录只有两个 xlen 字段：`swTag` 取自本条指令的 `rs1`，`hwTag` 当前恒 0（预留给未来 trace 管理）。三个端口独立、无 ready，可同拍各吐一条。

**该指令永不下发给设备**：设备看不到 `TRACE_TAG` 编码，因此设备侧没有任何 enable 位能门控它。设备公共区的同名寄存器 `TRACE_TAG`（`0x0A0`）是另一件事——它只决定 completion 带回的 `swTag`（见第 11 章）。记录流下游的协议与格式仍未定。

---

## 13. `POLL_EQ`

`POLL_EQ` 的 `endpoint` 取 GEMM 或 DMA，由该队列自己的同步执行点执行；`endpoint=SCHED/VPU` 为非法编码：

```text
endpoint   = GEMM / DMA
rs1[31:0] = 4-byte aligned polling address
rs2[31:0] = expected value
aux        = 0
```

**完成语义（已裁定）**：`POLL_EQ` **不产生 CPU 可见完成通知**。它阻塞**本队列**的派发直到读值相等，效果只体现为后续指令的顺序——与 `WAIT_EVENT` 同构。另一条队列不受影响，SCHED 端点也不受影响。CPU 需要感知时读内存本身，这正是 polling 的语义。

polling 间隔 N 通过 **SCHED** 的 Queen 寄存器 `0x02 + 2*q POLL_INTERVAL` 设置（`q=0` 为 GEMM、`q=1` 为 DMA），复位默认值为 8 cycle，写 0 非法（报 `wrErr` 并保持原值）。N 为正整数，不在指令编码中携带。两条队列各自独立，互不影响。poll 是初始化期静态配置、不该占 DSA 侧地址段，因此放在 SCHED；软件必须在入队含 `POLL_EQ` 的队列命令**之前**写好，运行期不再调整。

每 N cycle 最多发起一次 32-bit polling 读取；实际发起还受总线 ready 和内存主接口在途容量（`memInflightDepth`，默认 8）限制。读值等于 `rs2` 时命令完成并放行后续，否则等满 N 拍再读。地址未 4-byte 对齐时不发请求，直接产生 kind=3/code=1 的 fault（endpoint 为实际发出该命令的端点）并消费该命令。总线错误产生 kind=3/code=0 的 fault。

**`POLL_INTERVAL` 下限由软件保证**：`POLL_EQ`/`ATOMIC_RMW` 在共享内存主接口上严格优先于两条队列的写侧与取指，**硬件不加防饿死保底**。N 过小（例如每拍都重读）会让 GEMM/DMA 队列的取指长期拿不到总线；软件必须按「队列取指可容忍的最长等待」来定 N，而不是按期望的响应延迟。

**超时**：SCHED 的 `0x03 + 2*q POLL_TIMEOUT`（RW，复位 **0 = 禁用**）给出一条 `POLL_EQ` 命令从开始到完成的最大 cycle 数。计数在命令启动时装载、`POLL_EQ` 持有本队列队头期间逐拍递减（含等响应与等间隔）。到 0 即超时：

- 产生 kind=3/code=2 的 fault（endpoint 为实际端点），拉 level `faultIrq`/`irq`；
- **中止该条 `POLL_EQ` 并放行本队列**——否则软件连清 fault 的 `QWR 0x00` 都发不进去，中断不可操作；
- 若超时瞬间还有一笔 READ 在途，必须等它回来才放行（无 transaction ID，陈旧响应否则会配到下一条 `POLL_EQ` 的比较器上）；
- 超时后不再发新的 READ；
- **是否 flush 由软件决定**，硬件不自动触发恢复。

**软件义务**：`POLL_EQ` 只挡住本队列，清 fault 的 `QWR1 endpoint=SCHED 0x00` 不受未完成的 `POLL_EQ` 影响。需要保证本队列可继续推进时请配置 `POLL_TIMEOUT`，超时中止后队头即放行。

V2 基础指令不携带 compare mask；需要 masked compare 时通过 Scheduler 配置寄存器扩展。

---

## 14. `ATOMIC_RMW`

`ATOMIC_RMW` 的 `endpoint` 取 GEMM 或 DMA，由该队列自己的同步执行点执行；`endpoint=SCHED/VPU` 为非法编码：

```text
endpoint   = GEMM / DMA
rs1[31:0] = 4-byte aligned address
rs2[31:0] = operand
aux[1:0]  = operation
aux[4:2]  = 0
flag       = 0
```

| aux[1:0] | 操作 |
| :---: | :--- |
| `2'b00` | `ADD`: `new = old + operand` |
| `2'b01` | `CLR`: `new = old & ~operand` |
| `2'b10` | `SET`: `new = old \| operand` |
| `2'b11` | `SWAP`: `new = operand`（无条件覆盖） |

Scheduler 必须通过具备原子语义的总线事务实现；若底层互连不支持与外部 CPU/cache 一致的 atomic，则该能力只能用于明确标记为 non-cacheable 且由 Scheduler 独占原子访问的地址区间。

**原子性取决于集成配置**（`QueenConfig.extAtomic`，例化时决定）：

- `extAtomic = true`：`ATOMIC_RMW` 编码成 AXI5 ATOP 事务交外部执行——`ADD = 0x10`、`CLR = 0x11`、`SET = 0x13` 为 AtomicStore（只需 B 响应），`SWAP = 0x30` 为 AtomicSwap（除 B 外 R 通道带回原值，原值不回 CPU）。对 CPU/cache 一致。
- `extAtomic = false`：Queen 自行「先读后写」，`SWAP` 直接写。**该序列不是原子的**：软件必须保证目标地址在这段时间内不被其它主机并发写。

**完成语义（已裁定）**：`ATOMIC_RMW` **发出即放行**，不等待响应，也不产生 CPU 可见完成通知；效果只是内存副作用。最多 `memInflightDepth`（默认 8）笔在途，两条队列共用这一个上限。访存口是 AXI4 主口：响应按 ID 归回在途槽位后**按请求序退休**，因此排在后续 `POLL_EQ` 之前的 `ATOMIC_RMW` 必然先落地，顺序无需额外握手；集成方只需满足 AXI「同 ID 按序返回、异 ID 可乱序」。

地址未对齐时不发请求，直接产生 kind=3/code=1 的 fault（endpoint 为实际端点）并消费该命令；总线错误产生 kind=3/code=0 的异步 fault。V2 基础指令不返回 old value。

---

## 15. CPU 完成感知

V2 **不提供 Queen 侧完成通知机制**：没有 notify 位、没有 notify pulse、没有 `NOTIFY_COUNT/ACK/PENDING/ENABLE`。`inst[25]` 除 `SIGNAL_EVENT` 的 set/clr 外一律为保留位。

CPU 感知后端完成有两条通路：

| 通路 | 用途 | 机制 |
| :--- | :--- | :--- |
| 设备自己的中断 | 单个引擎的工作完成 | 设备在产生 completion 的同一时刻置自己的 `INT_RAW`（设备地址 `0x60` 块）并拉 `irq`；CPU 读 `INT_STATUS` 判来源、写 1 清除 |
| 同步资源 | 跨引擎条件 | 硬件完成源置位 event / 自增 timeline；`WAIT_EVENT/WAIT_TIMELINE` 在硬件里阻塞派发，CPU 不参与；需要 CPU 可见时用 `QRD endpoint=SCHED` 读同步状态 |

删除理由：设备本来就知道自己何时完成，Queen 再复制一套四来源计数（4×32 COUNT + 4×32 ACK）是重复机制；而 `FENCE/WAIT` 是派发屏障，其完成对 CPU 本应透明。跨引擎条件由软件组合各设备中断，或用 event/timeline 表达后交给硬件等待。

约束：

- `FENCE/WAIT_*` 只阻塞本端点后续派发，不产生任何 CPU 可见事件。软件不得把"指令已退休"当作设备工作已完成。
- 设备中断是电平 + sticky 位，同一位在软件读走前多次完成会合并；需要计数时用设备私有的完成计数寄存器，Queen 不提供。
- **`POLL_EQ`/`ATOMIC_RMW` 不产生 CPU 可见完成通知**（已裁定，见第 13/14 章）：`POLL_EQ` 阻塞本队列队头，`ATOMIC_RMW` 发出即放行。CPU 需要感知时读内存本身。
- 同步状态的软件读通路已落地：`QRD endpoint=SCHED` 读 `0x40..0x5F EVENT[0..31]`、`0x60..0x67 TIMELINE[0..7]`、`0x68..0x6B FAULT_VALID/KIND/ENDPOINT/CODE`、`0x70..0x79` 队列配置、指针与打包超时；`QWR1 endpoint=SCHED, 0x00` 清 fault、`0x01` 触发恢复。SCHED **不提供可读的 idle 寄存器**（`0x6C` 已删除，读回 `err=1/data=0`）；`0x02..0x05` 是 poll 配置、`0x7A..0x7D` 是循环状态与终止（`LOOP_STATE`/`LOOP_LEFT_GEMM`/`LOOP_LEFT_DMA` 只读、`LOOP_ABORT` 只写），`0x06..0x3F` 读写均非法。完整映射见 `queenHarewareInterface.md` 第 15 章。
- 每条队列另有 **Queen 内部寄存器窗口 `0x300..0x3FF`**：`QWR1/QRD endpoint=GEMM/DMA` 落在该窗口的访问由该队列的循环控制器拦截并自行应答，**不转发给设备**。`0x300..0x33F`（GEMM）与 `0x340..0x37F`（DMA）是循环块（寄存器排布与执行语义见第 19 章），`0x380..0x3FF` 保留；写另一条队列的块或保留段一律回 `wrErr`（fault kind=1）、读回 `err=1`。poll 配置寄存器在 SCHED `0x02..0x05`。
- **DSA 设备侧寄存器排布不得占用 10 位地址的 `0x300..0x3FF` 段**：该段是 DSA 侧寄存器空间、只是由 Queen 实现（循环控制器 + 保留），写向该段的 `QWR1`/`QRD` 永远不会到达设备。设备侧不需要改已有排布，也不需要收窄地址空间，但设备文档必须声明不使用该段（现状 WorkerBee 最大 `0x4C`、ForagerBee `numCfg = 0x23`，均无冲突）。

---

## 16. 软硬件握手与异常

### 16.1 CPU 请求与退休

- CPU 顺序发出 Queen ISA 请求，Scalar Core decoder 按 endpoint 路由到 Queen 或 VPU 前端。请求握手时，对应前端锁存指令和 PC，并为完整请求及所需源操作数预留 entry；CPU 在约定的下一周期返回源 GPR 值，接收前端将其锁存到对应 entry，后续执行不再读取 CPU GPR。
- 除 `QRD` 外，`QWR1/QWR2/QCTRL` 都是异步操作，给到对应前端接收队列并成功入队后即可退休。VPU 目标指令由 Scalar Core decoder 直接送入 VPU 独立前端，不进入 Queen，也不表示由 Scheduler 管理 VPU。
- 配置写与 `RUN` 都在前端入队后退休，不等待设备应用配置、启动执行或设备 idle。
- GEMM/DMA 指令在**内存队列写侧收下即应答**（见 2.4）：CPU 侧指令照常退休，该项此时可能还在写内存的路上，读侧稍后才取回派发。写内存阶段失败只能报异步 fault kind=5/code 0，不能回溯成同步异常。
- fence/wait/polling 指令同样在前端入队后退休，其等待/比较条件在对应后端执行。CPU 可继续发送后续指令，直至前端队列背压。
- fence/wait 完成不产生 CPU 可见事件；设备工作完成由设备自己的中断上报。
- `QRD` 的 rd 依赖由 `asyncRd` 写回清除，没有独立的退休通告。`rd=x0` 不写回，按 fire-and-forget 处理；读错误照常写回 `data=0xdeadbeef` 并记 fault kind=4——软件据此判别该读失败，不要把哨兵值当真实数据。读响应只对应读请求，接口不要求 transaction ID。

### 16.2 Backpressure

- 前端没有空间保存完整请求及操作数时，必须拉低请求 ready，未接受的指令不得退休。
- DSA 命令队列满、wait/fence 未满足或设备配置 credit 不足，只阻塞对应后端推进，不撤销此前已接受指令的退休。
- 后端拥塞导致前端缓存也满时，才将背压传递到 CPU。
- `QRD` 请求和响应必须按序；没有读处理/响应缓存容量时暂停接受新的读请求。

当 response valid 为 1 而 ready 为 0 时，必须保持响应 valid、数据及错误状态不变，直到响应握手成功，不得丢失响应。

### 16.3 异常与异步错误

以下情况产生同步非法指令异常：

- opcode/funct3/cmd 为保留编码；
- V2 要求为 0 的保留字段非 0；
- `QWR2.regBase=63`；
- `RUN` 的 endpoint 不是 GEMM/DMA；
- `RUN` 之前没有配置写（空配置组）；
- `endpoint=2'b10`（VPU）的任何指令——Queen 无 VPU 队列，误路由必须立刻报错；
- `POLL_EQ/ATOMIC_RMW` 的 endpoint 不是 GEMM/DMA；
- `FLUSH` 的 endpoint 不是 SCHED；
- `SIGNAL_TIMELINE/SIGNAL_EVENT` 的 endpoint 不是 GEMM/DMA/SCHED；
- Queen `FENCE` 的 endpoint 为 VPU 或 SCHED；
- `WAIT_EVENT/WAIT_TIMELINE` 的 endpoint 为 SCHED；
- `SIGNAL_TIMELINE/TRACE_TAG/ATOMIC_RMW` 的 `inst[25]` 非 0；
- 前端可判定的保留编码与字段违规（寄存器地址合法性在执行期判定，走 `wrErr`/读错误响应，不在前端 trap）。

`QCTRL.cmd=4'b0111` 为保留编码，无论 endpoint、bit25 或操作数字段为何值，都必须在前端报非法指令。

只有 `SIGNAL_EVENT` 的 `inst[25]` 承载语义（set/clr，两种取值均合法）；其余全部 cmd 的该位为保留位，非 0 报非法指令。

同步编码错误必须在前端接受/退休之前检测。只有后端才能判定的寄存器访问或执行错误，不能回溯撤销已退休异步指令，必须走异步 fault；`QRD` 的访问错误通过按序读响应返回，记入异步 fault（kind=4、endpoint=读来源、code=0）并拉 `faultIrq`，**不产生 trap**——指令早已退休，带旧 pc 的同步异常无法精确恢复。软件读 SCHED `FAULT_*` 判因。

DSA 执行错误、polling/atomic 总线错误属于异步错误，由 Scheduler 状态寄存器记录：

```text
faultValid
faultEndpoint
faultCode
faultSequence
faultPc
```

发生异步错误后，关联 timeline 不得发布成功值；相关队列冻结并通知 CPU，由软件执行 flush/reset。

kind=5「指令队列」是内存队列引入的异步错误来源（`faultKindWidth = 3`，kind 0..4 已占用）：

| code | 含义 | endpoint |
| :---: | :--- | :--- |
| 0 | 队列内存读写总线错误 | 0 = GEMM 队列、1 = DMA 队列 |
| 1 | 队列配置非法（基址未 32 字节对齐、`基址 + 容量 × 32` 越界、容量超过 `cmdRingDepth`） | 3 = SCHED |

kind=5/code 1 是配置电平，只在它拉高的那一拍上报一次；软件改对配置前不会重复触发。

**kind=5/code 0 的软件恢复约定**：该错误发生在队列写侧已经应答之后——CPU 侧 ROB 项早已退休，软件拿不到同步异常，只能接受中断恢复：

1. 读 SCHED `FAULT_VALID/KIND/ENDPOINT/CODE` 判出是哪条队列；
2. 触发恢复流程（`QCTRL FLUSH`、写 SCHED `0x01 RECOVER` 或 sys 级 `flushReq`）：队列指针清零，环内未提交的项全部丢弃；
3. **把该队列环内的内容整体视为不可信**——出错的那一项可能只写进去一部分内存却已被提交，读侧取回的可能是残缺内容。软件应从自己记录的提交点重新发指令，而不是继续往环里追加；
4. 写 SCHED `0x00` 清 fault。

---

## 17. 软件接口建议

建议提供以下编译器 intrinsic 或内联汇编封装：

```c
void queen_wr2(unsigned endpoint, unsigned reg_base,
               uint32_t value0, uint32_t value1);
void queen_wr1(unsigned endpoint, unsigned reg_addr, uint32_t value);
uint32_t queen_rd(unsigned endpoint, unsigned reg_addr);
void queen_run(unsigned endpoint, uint32_t cmd_tag, uint32_t sw_tag);

void queen_fence(unsigned endpoint);
void queen_wait_event(unsigned endpoint, unsigned group, uint32_t mask);
void queen_wait_timeline(unsigned endpoint, unsigned timeline, uint32_t sequence);
void queen_signal_timeline_next(unsigned timeline);
void queen_signal_timeline_value(unsigned timeline, uint32_t sequence);
void queen_signal_event(unsigned group, uint32_t mask, bool set);
void queen_trace(unsigned endpoint, uint32_t tag);
void queen_poll_eq(uint32_t address, uint32_t expected);
void queen_atomic_rmw(uint32_t address, uint32_t operand, unsigned op);

// 内存队列配置：只能走 QWR1 endpoint=SCHED，且必须在该队列发第一条指令之前完成
void queen_queue_config(unsigned endpoint, uint32_t base, uint32_t cap);

```

`queen_run` 发出 `QCTRL RUN`，`cmd_tag` 取低 8 位、`sw_tag` 原样透传，两者为 0 表示不使用。

`queen_fence/queen_wait_event/queen_wait_timeline/queen_poll_eq` 各发出一条异步 ISA，只阻塞后端派发，不通知 CPU。`queen_signal_event` 的 `set` 参数编码到 `inst[25]`，是该位唯一的语义。

完成感知由设备中断处理封装提供，不属于 Queen ISA；同步状态的软件读写走 `QRD/QWR1 endpoint=SCHED`。

封装必须声明为 `volatile`，并根据命令是否访问内存插入必要的 compiler barrier。CPU 与 Queen 共享内存但不具备硬件 cache coherence 时，软件还必须在提交前执行平台规定的 cache clean/invalidate。

---

## 18. V2 最小验证要求

1. 为每条指令提供 encode/decode 十六进制测试向量。
2. 验证全部保留编码在前端退休前触发非法指令。
3. 验证 `QWR2` 相邻地址与 6-bit `regBase` 拼接（含 `inst[11]=1` 的高位地址）、`regBase=63` 异常。
4. 随机重排同一配置组内不同 DSA 配置寄存器的写入顺序，设备最终看到的配置必须一致；`RUN` 不得越过前序写入。
5. 验证 GEMM/DMA 本地 fence 在设备 idle 后才继续目标队列派发，非目标队列不受阻塞。
6. 验证 `FENCE/WAIT_EVENT/WAIT_TIMELINE` 的 `endpoint=SCHED` 在前端报非法指令，Scheduler 派发路径不出现条件等待。
7. 验证 Queen 配置/控制指令前端入队即退休；RISC-V `FENCE` 不因已退休异步命令的 DSA/VPU 尚未 idle 而额外等待。
8. 验证 wait endpoint 路由：GEMM/DMA 命令队列与 VPU 后端派发队列分别执行等待，SCHED 为非法编码。
9. 验证 `WAIT_EVENT` 只查询、不申请/消费/修改资源；资源申请由 Queen 寄存器协议处理，不在 wait ISA 中实现。
10. 验证 `SIGNAL_TIMELINE rs1=x0` 自增（按寄存器索引判定，不看读回值）、显式赋值、回绕比较、禁止回退和资源安全 reset。
11. 验证 TRACE_TAG 仅由 endpoint 选择 GEMM/DMA/SCHED 记录位置（VPU 由 VPU 前端定义），flag 非 0 报非法指令。
12. 验证跨端点多个 `QRD` 延迟不同时仍按请求顺序返回，混入异步写/控制不影响响应配对，不需要 transaction ID。
13. 验证前端 queue full、后端阻塞、response backpressure 和异步 fault 不丢失。
14. 验证每条队列的 polling 间隔复位为 8 cycle，写 SCHED `0x02+2*q` 后使用配置的 N cycle，写 0 报 `wrErr` 且保持原值；两条队列互不影响。
15. 验证 polling/atomic 的地址对齐与总线错误路径（kind=3，code 1=未对齐、0=总线错误，endpoint 为实际发出该命令的端点）；验证 `POLL_TIMEOUT`（SCHED `0x03+2*q`，复位 0=禁用）到期报 kind=3/code=2、中止 `POLL_EQ` 并放行本队列队头，且在途 READ 未回时不得提前放行、超时后不得再发 READ。
16. 验证 `SIGNAL_EVENT` 的 bit25 两种取值均合法（set/clr）；其余全部 cmd 的 bit25 非 0 在前端报非法指令，且该检查先于空组 `RUN` 判定。
17. 验证 `QCTRL.cmd=4'b0111` 在全部 endpoint、bit25 两种取值及不同操作数字段下均在前端报非法指令，不入队。
18. 验证 `FENCE` 等目标设备强 idle、`WAIT_EVENT/WAIT_TIMELINE` 等同步条件，条件未满足时只停本端点队头，其后 lane 不越过，另一端点与 SCHED 不受影响。
19. 验证 `WAIT_TIMELINE` 用 signed 距离判定：计数回绕后仍能正确判满足，且不会把回绕误判为回退。
20. 验证 `SIGNAL_EVENT` 与硬件置位同拍冲突时逐位置位优先；`SIGNAL_TIMELINE` 软件自增与三端点硬件自增同拍按次数累加。
21. 验证 `SIGNAL_TIMELINE` 显式回退被抑制更新并报 fault（kind=2、code=timeline ID），同拍硬件自增仍生效。
22. 验证 `TRACE_TAG` 在派发口消费当拍从对应 trace 端口吐出一条 `swTag=rs1`、`hwTag=0` 的记录，不停等派发通路，也不出现在设备命令流上；三端点同拍各一条时都不丢。
23. 验证 Queen 不产生任何完成通知 pulse：fence/wait 完成、RUN 完成均无 CPU 可见事件，设备中断是唯一的单引擎完成通路。
24. 验证 `POLL_EQ` 只阻塞本队列队头直到读值相等、失配后等满 `POLL_INTERVAL` 才重读，另一条队列的 `RUN` 与 SCHED 端点照常执行；`ATOMIC_RMW` 发出即放行、最多 `memInflightDepth` 笔在途、按序响应保证它先于其后的 `POLL_EQ` 落地；两者均不产生 CPU 可见完成通知。
24a. 验证 `SIGNAL_EVENT/SIGNAL_TIMELINE` 在 GEMM/DMA/SCHED 三个端点都合法并按各队列程序序执行；三条来源同拍命中同一 event group 时逐位或、命中同一条 timeline 时按次数累加，两条以上显式赋值同拍命中同一条 timeline 时全部被抑制并报 kind=2。
24b. 验证 `QWR1/QRD endpoint=GEMM/DMA` 落在 `0x300..0x3FF` 的访问由 Queen 直接消费、不出现在设备命令流上；窗口读在设备侧还有在途读时应答不超车；写另一条队列的循环块或 `0x380..0x3FF` 保留段一律回 `wrErr`（fault kind=1）、读回 `err=1`。
25. 验证设备写非法地址经 `wrErr` 进入 Queen fault（kind=1），同拍与 completion 错误竞争时按固定优先级取一条。
26. 验证 fault 只保留最新一条、`faultIrq` 电平保持到软件写 SCHED `0x00`、同拍新错误优先于清除。
27. 验证 `RUN` 关闭配置组并启动设备：`RUN` 之前设备不得执行，`RUN` 之后的 `QWR` 不得修改已启动配置。
28. 验证空配置组 `RUN`、`RUN endpoint=SCHED`、`RUN aux` 非 0 均在前端报非法指令；`rs1` 任意取值都不报非法也不影响执行，`rs2` 为 0 时 completion 的 `swTag` 取设备 `TRACE_TAG` 寄存器值。
29. 验证流控只门控 `RUN`：`RUN` beat 的 ready 为 0 时纯写 beat 仍可接受与转发、`RUN` 停等而非报错；`QRD` 只被 Queen 读响应缓存反压；设备按其声明的归还点返还 credit 后 `RUN` 恢复派发。
30. 验证 `RUN` 的 `cmd_tag/sw_tag` 原样透传到设备命令，并由设备在 `start` 当拍采样后随 completion 回传。
31. 验证 `QWR1` 的 `inst[11]` 非 0 报非法指令；`QWR2` 的 `inst[11]` 作为地址高位不报非法。
32. 验证 `FLUSH`（cmd=10）、写 SCHED `0x01 RECOVER`、CPU `flushReq` 三个触发源走同一条恢复流程，效果一致。
33. 验证两侧四相握手：`req` 拉起后必须等 `ack` 拉起才落下，`ack` 再随 `req` 落下；设备侧两路 `flushReq/flushAck` 都走完才进入排空。
34. 验证 flush 期间前端接受并丢弃（合法指令照常 fire、不入队、不派发），在途与新收 `QRD` 一律以 `asyncRd` 回 `data=0xdeadbeef`（`rd=x0` 不回写）、不记 fault，迟到 completion 不置同步状态也不记 fault。
35. 验证 `flushAck` 只在内部全排空、两设备 `deviceIdle` 且连续 `flushQuietCycles` 拍无扰动后拉起；静默窗内 CPU 再发指令须重新计数；`flushReq` 有效期间 Queen 全程停在 flush 态（`idle=0`、新 QRD 仍回 dummy）；完成后 event/timeline/fault/openGroup 清零而 `POLL_INTERVAL` 保持。
36. 验证内存队列的配置顺序：先写 `Q_BASE_*`/`Q_CAP_*` 再发该端点第一条指令；未配置（复位值 0）时该端点 ready 恒为 0、指令不丢不报；配置非法时报 kind=5/code 1 且该队列不发任何总线请求。
37. 验证提交边界：读指针只在含 `RUN` 或 `QRD` 边界槽的包收到写响应后才推进，且一次跨过该包之前的全部包；末尾那个没有边界槽的包（靠打包超时或放不下封口）写入内存后永不被取指派发；读侧不取未提交段。
38. 验证写侧应答即退休：GEMM/DMA 指令在写侧收下当拍即应答；写内存阶段的总线错误报 kind=5/code 0（endpoint 0=GEMM 队列、1=DMA 队列），软件按 16.3 的流程 flush 并重新提交。
39. 验证 `POLL_EQ`/`ATOMIC_RMW` 在共享内存主接口上严格优先于两条队列的写侧与取指，且无硬件保底；软件侧按 13 章的下限约定设置 `POLL_INTERVAL` 后，队列取指不被饿死。
40. 验证事件区总线从口：写 `0x40..0x5F` 按写 1 置位、字节使能之外的字节不生效、写 0 与窗口外地址无副作用且回 `PSLVERR`、读访问回 `PSLVERR`；远端置位与 `SIGNAL_EVENT flag=0` 同拍逐位置位优先，与硬件完成源同拍按位或；flush 后清零。
41. 验证循环块寄存器读写口径：`LOOP_ITER`/`LOOP_NSTEP`/`LOOP_NRAW`/`LOOP_ADDR[k]`/`LOOP_STEP[k]`/`LOOP_RAW_*[j]` 复位为 0、`LOOP_LEFT` 只读、保留偏移写报 kind=6/code 2 读回 `err=1`；`LOOP_START` 读回 `err=1`；`LOOP_ADDR[k] >= 0x300` 报 code 1 且该项不生效；配置寄存器不随 flush 复位。
42. 验证循环执行：`LOOP_ITER = N` 时恰好执行 N 轮，每轮顺序为「`NSTEP` 条读回 → `NSTEP` 条写 → `NRAW` 个原始槽」；第 i 轮写回值 = 第 i 轮轮首设备值 + `LOOP_STEP[k]`（32 位回绕、不缓存首轮值）；`LOOP_STEP[k] = 0` 时每轮同值；未配置的表项在 `LOOP_START` 报 kind=6/code 3 且循环不启动。
43. 验证原始槽：每个原始槽独占一组下发；`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 每轮各执行一次且不发到设备，`FENCE`/`WAIT_*`/`TRACE_TAG` 由端点控制器消费，`RUN` 每轮下发一次且 `swTag` 逐字相同；非法原始槽（funct3/cmd/bit25/endpoint）写入报 kind=6/code 4 且不置 `rawEn_j`。
44. 验证循环响应归属与终止：`LOOP_START` 在本队列设备侧还有在途读时原地等待；执行态期间设备读应答全部归循环控制器、QRD 在途表不收到循环读回的应答；设备读回 `err=1` 报 kind=6/code 6 并 abort；循环期间读 SCHED `0x7A..0x7C` 能拿到执行中/剩余轮数/已 abort，写 `0x7D` 立即终止对应队列且配置寄存器保留；`0x7A..0x7C` 写报 `wrErr`、`0x7D` 读报 `err=1`。
45. 验证循环与 flush：循环中途 flush 清执行态、保留循环块配置寄存器、`idle` 在循环期间为 0、flush 后不残留循环命令；承载循环块配置与 `LOOP_START` 的队列包必须以 `RUN` 或 `QRD` 收尾，否则该包不被取指。
## 19. 循环机制

### 19.1 归属与地址段

`0x300..0x3FF` 是 DSA 侧寄存器空间里由 Queen 自己实现的一段，不下发到设备：

| 地址段 | 归属 |
| --- | --- |
| `0x300..0x33F` | GEMM 队列的循环块（`endpoint=GEMM` 的 `QWR1/QRD`） |
| `0x340..0x37F` | DMA 队列的循环块（`endpoint=DMA` 的 `QWR1/QRD`） |
| `0x380..0x3FF` | 保留 |

访问规则：

- 只有 `QWR1`/`QRD` 能访问这一段，其它指令类型落在该段按各自规则报非法指令。
- 写另一条队列的循环块或保留段报 `wrErr`（fault kind=1，endpoint 为发起访问的队列），不转发给设备。
- 读另一条队列的循环块或保留段由 Queen 直接回 `err=1`，不转发给设备。
- 设备不得实现 `0x300..0x3FF` 内的任何寄存器；这一段的访问永远不会出现在设备命令流上。

poll 的间隔与超时是初始化期静态配置，不占 DSA 侧地址段，放在 SCHED `0x02..0x05`（见 13 章）。

### 19.2 循环块寄存器（块内偏移）

块基址 `0x300 + 0x40*queue`，下表为块内偏移：

| 偏移 | 名称 | 读写 | 位宽 | 说明 |
| --- | --- | --- | --- | --- |
| `0x00` | `LOOP_ITER` | RW | 32 | 轮数，复位 0；写 0 报 kind=6/code 0 且不生效；`LOOP_START` 时 `iterValid=0` 同样报 code 0 |
| `0x01` | `LOOP_START` | WO | — | 写 1 启动循环；读回 `err=1` |
| `0x02` | `LOOP_NSTEP` | RW | 32 | 参与步进的设备寄存器个数，`0..loopParticipants` |
| `0x03` | `LOOP_NRAW` | RW | 32 | 原始槽个数，`0..4` |
| `0x04` | `LOOP_LEFT` | RO | 32 | 剩余轮数，循环不执行时为 0 |
| `0x05..0x07` | 保留 | — | — | 写报 kind=6/code 2、读回 `err=1` |
| `0x08+2k` | `LOOP_ADDR[k]` | RW | 10 | 第 k 个步进寄存器的设备地址；写 `>= 0x300` 报 kind=6/code 1 且不置该项有效 |
| `0x09+2k` | `LOOP_STEP[k]` | RW | 32 | 第 k 个步进寄存器每轮增量 |
| `0x28+3j` | `LOOP_RAW_INST[j]` | RW | 32 | 第 j 个原始槽的指令字；非法指令字报 kind=6/code 4 且不置该项有效 |
| `0x29+3j` | `LOOP_RAW_RS1[j]` | RW | xlen | 第 j 个原始槽的 `rs1` |
| `0x2A+3j` | `LOOP_RAW_RS2[j]` | RW | xlen | 第 j 个原始槽的 `rs2` |
| `0x34..0x3F` | 保留 | — | — | 写报 kind=6/code 2、读回 `err=1` |

`k` 取 `0..loopParticipants-1`，`j` 取 `0..3`。循环块的全部配置寄存器**不随 flush 复位**，flush 只清执行态；软件在 flush 之后可以重新 `LOOP_START` 而不必重配。

### 19.3 循环执行

写 `LOOP_START` 且校验通过后进入执行态，随后按 `LOOP_ITER` 轮重复。每轮固定三个相位：

1. **读回相**：按 `k = 0..LOOP_NSTEP-1` 依次向设备发 `QRD addr=LOOP_ADDR[k]`（一次最多下发 `instructionLanes` 条）。
2. **写回相**：按同样顺序发 `QWR1 addr=LOOP_ADDR[k] data=本轮读回值 + LOOP_STEP[k]`（32 位回绕）。本轮读回值是该轮读回相当场拿到的设备值，不缓存首轮值。
3. **原始相**：按 `j = 0..LOOP_NRAW-1` 依次注入 `LOOP_RAW_INST[j]` 及其 `rs1/rs2`，每个原始槽独占一组下发。

本轮读回全部返回后才进入写回相，写回相全部发完后才进入原始相，原始相结束后进入下一轮；`iterLeft <= 1` 时结束循环退回指令流。

响应归属按时间分界：

- 执行态（含排空）期间到达的设备读应答属于循环控制器，用于累加写回值。
- 其余时间到达的设备读应答属于指令流，走 `QRD` 在途表。
- `LOOP_START` 必须等本队列设备侧在途读清空才生效，一轮读全部返回才退回指令流，因此两段响应不会混序。

设备侧义务：同一端点上先接受的写 beat 必须对后接受的 `READ` beat 可见，否则写回值会用到上一轮的值。

### 19.4 原始槽

原始槽的指令字必须是 `QCTRL`，校验规则：

| 字段 | 要求 | 违反 |
| --- | --- | --- |
| `inst[14:12]` | 固定 `3'b011` | kind=6/code 4 |
| `inst[29:26]` cmd | `0/1/2/3/4/5/6/8/9`（不含 FLUSH=10 与保留值 7） | kind=6/code 4 |
| `inst[25]` | 仅 `SIGNAL_EVENT`（cmd=4）可为 1，其余必须为 0 | kind=6/code 4 |
| `inst[31:30]` | 等于本队列号（GEMM=0、DMA=1） | kind=6/code 4 |

执行位置：原始槽注入后走与指令流相同的后续通路——`POLL_EQ`/`ATOMIC_RMW`/`SIGNAL_*` 由本队列的端点同步执行点消费、不发到设备；`FENCE`/`WAIT_*`/`TRACE_TAG` 由端点控制器消费；`RUN` 每轮下发一次，设备回传的 completion `swTag` 逐字相同。

原始槽不参与步进：它们没有对应的 `LOOP_ADDR/LOOP_STEP`，每轮发出的字完全一致。

### 19.5 状态观测与终止

循环状态通过 SCHED 寄存器暴露，与指令流上的窗口访问互不干扰：

| SCHED 地址 | 名称 | 读写 | 说明 |
| --- | --- | --- | --- |
| `0x7A` | `LOOP_STATE` | RO | bit0 GEMM 执行中、bit1 DMA 执行中、bit2 GEMM 已 abort、bit3 DMA 已 abort、bit4 GEMM 读回在途、bit5 DMA 读回在途 |
| `0x7B` | `LOOP_LEFT_GEMM` | RO | GEMM 队列剩余轮数 |
| `0x7C` | `LOOP_LEFT_DMA` | RO | DMA 队列剩余轮数 |
| `0x7D` | `LOOP_ABORT` | WO | 写 bit0 终止 GEMM 循环、写 bit1 终止 DMA 循环；读回 `err=1` |

`0x7A..0x7C` 写报 `wrErr`。终止后循环块配置寄存器保留，软件可以直接重新 `LOOP_START`。

abort 不能收回已经下发的设备读：终止后先停注入，再等在途读全部返回才把响应归属还给指令流。

### 19.6 循环故障（fault kind=6）

`FAULT_ENDPOINT` 在 kind=6 时恒为发起该循环的队列号。

| code | 含义 |
| --- | --- |
| 0 | `LOOP_ITER` 写 0，或 `LOOP_START` 时 `LOOP_ITER` 尚未配置 |
| 1 | `LOOP_ADDR[k] >= 0x300` |
| 2 | 写/读循环块内保留偏移 |
| 3 | `LOOP_START` 校验失败：`LOOP_NSTEP > loopParticipants`、`LOOP_NRAW > 4`、用到的表项未配置，或 `LOOP_NSTEP == 0 && LOOP_NRAW == 0` |
| 4 | 原始槽指令字非法 |
| 6 | 循环读回时设备应答 `err=1`（同时 abort 循环） |

code 5、7 保留。

### 19.7 软件流程

```text
// 1. 配置循环块（GEMM 队列）
QWR1 GEMM 0x300 = ITER          // 轮数
QWR1 GEMM 0x302 = NSTEP         // 步进寄存器个数
QWR1 GEMM 0x303 = NRAW          // 原始槽个数
QWR1 GEMM 0x308+2k = ADDR[k]    // 设备寄存器地址（< 0x300）
QWR1 GEMM 0x309+2k = STEP[k]    // 每轮增量
QWR1 GEMM 0x328+3j = RAW_INST[j]
QWR1 GEMM 0x329+3j = RAW_RS1[j]
QWR1 GEMM 0x32A+3j = RAW_RS2[j]

// 2. 启动：同一个包必须以 RUN 或 QRD 收尾
QWR1 GEMM 0x301 = 1              // LOOP_START
QRD  GEMM 0x300                  // 边界槽（读回 ITER，由 Queen 本地应答）

// 3. 观测与终止
QRD  SCHED 0x7A                  // LOOP_STATE
QRD  SCHED 0x7B                  // LOOP_LEFT_GEMM
QWR1 SCHED 0x7D = 1              // LOOP_ABORT
```

指令队列只在含 `RUN` 或 `QRD` 边界槽的包上推进读指针，因此承载循环块配置与 `LOOP_START` 的包必须以一条 `RUN` 或 `QRD` 收尾，否则该包不会被取指。

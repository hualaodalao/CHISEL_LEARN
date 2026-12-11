
import chisel3._
import chisel3.util._

case class QueenConfig(
    val pcWidth : Int = 32,
    val xlen: Int = 32,
    val instructionLanes: Int = 4,
    val nativeLanes: Int = 0,
    // GEMM/DMA 各一条内存命令队列，此深度是**每端点**的条目数上限；软件配的 Q_CAP_* 不得超过它。
    // 单位是 32 字节的打包后队列包，不是指令条数。
    val cmdRingDepth: Int = 32,
    // 单条队列同时可挂在总线上的读笔数；读侧包缓冲深度与仲裁器 rOrder 深度随之放大。
    val queueReadOutstanding: Int = 8,
    // 单条队列同时可挂在总线上的写笔数；只放大 B 响应配对 FIFO 与仲裁器 bOrder/awOrder。
    val queueWriteInflight: Int = 2,
    val trapCauseWidth: Int = 8,
    val faultCodeWidth: Int = 8,
    val faultKindWidth: Int = 3,
    val eventGroupCount: Int = 32,
    val timelineCount: Int = 8,
    // 系统内 QRD 总数上限：已 accept 但仍在队列里未执行 + 执行中 + 已应答未退休，都各占一个槽。
    val qrdDepth: Int = 16,
    // 单条队列循环块里可配的步进项个数；一轮 rd/wr 相各最多发这么多条设备寄存器访问。
    val loopParticipants: Int = 4,
    // QueenMemMaster 在途表的槽数：同一时刻可接受的 POLL_EQ/ATOMIC_RMW 请求数上限。
    val memInflightDepth: Int = 8,
    val memDataBits: Int = 256,
    // true：原子指令作为 AXI5 ATOP 事务直接下发；false：Queen 内部读-改-写。
    val extAtomic: Boolean = false,
    val flushQuietCycles: Int = 8
) {
    require(xlen == 32, s"QueenConfig: 数据通路固定 32 位，xlen($xlen) 须为 32")
    require(instructionLanes >= 1)
    require(qrdDepth >= 1)
    require(loopParticipants >= 1 && loopParticipants <= 16,
        s"QueenConfig: loopParticipants($loopParticipants) 须在 1..16")
    // 一轮读回相会同时挂出 loopParticipants 笔设备读，必须装得进在途表。
    require(qrdDepth >= loopParticipants,
        s"QueenConfig: qrdDepth($qrdDepth) 须 >= loopParticipants($loopParticipants)")
    require(memInflightDepth >= 1)
    require(flushQuietCycles >= 1)
    require(cmdRingDepth >= 2)
    require(queueReadOutstanding >= 1 && queueReadOutstanding <= 64,
        s"QueenConfig: queueReadOutstanding($queueReadOutstanding) 须在 1..64")
    require(queueWriteInflight >= 1 && queueWriteInflight <= 16,
        s"QueenConfig: queueWriteInflight($queueWriteInflight) 须在 1..16")
    require(trapCauseWidth >= 4)
    require(faultCodeWidth >= 1)
    // 当前定义 kind 0..6，至少要装得下 6。
    require(faultKindWidth >= 3,
        s"QueenConfig: faultKindWidth($faultKindWidth) 须 >= 3 以容纳 kind 0..6")
    require(eventGroupCount == 32, "QueenConfig: hwSignal.group 为 5-bit，事件组固定 32")
    require(timelineCount == 8, "QueenConfig: hwSignal.timeline 为 3-bit，时间线固定 8")
    require(nativeLanes >= 0)
    require(nativeWidth <= instructionLanes,
        s"QueenConfig: nativeLanes($nativeLanes) 不得超过 instructionLanes($instructionLanes)")
    require(List(32, 64, 128, 256, 512, 1024).contains(memDataBits),
        s"QueenConfig: memDataBits($memDataBits) 必须是 32/64/128/256/512/1024")

    /** 原生配置命令出口并行度；0 表示与上游指令 lane 数对齐。 */
    def nativeWidth: Int = if (nativeLanes == 0) instructionLanes else nativeLanes

    /** 读与内部读-改-写用 ID 0，原子事务用「槽号+1」（1..memInflightDepth），队列流量用 queueAxiId。 */
    def memIdWidth: Int = log2Ceil(memInflightDepth + 2)

    /** 指令队列的写与取指共用的固定 ID，与原子 ID 段和 ID 0 都不重叠。 */
    def queueAxiId: Int = memInflightDepth + 1

    /** `Q_OSTATE` 位宽：`Cat(rdOutstanding, wrOutstanding, empty)`。 */
    def qStateWidth: Int =
        1 + log2Ceil(queueWriteInflight + 1) + log2Ceil(queueReadOutstanding + 1)

    def memAxiConfig: Axi4Config = Axi4Config(
        addressWidth = xlen,
        dataWidth = memDataBits,
        idWidth = memIdWidth,
        useRegion = false,
        useLock = false,
        useCache = false,
        useQos = false,
        useProt = false,
        useAtop = extAtomic)
}

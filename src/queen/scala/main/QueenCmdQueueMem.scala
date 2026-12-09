import chisel3._
import chisel3.util._

object QueenQueueRdState extends ChiselEnum {
    val idle, receiving, presenting = Value
}

/** 指令队列的内存实现：GEMM/DMA 各例化一个实例。
  *
  * 队列项定长 64 字节：lane i 占 12 字节（`inst`/`rs1`/`rs2` 各 4 字节），偏移 48 处是 4 字节
  * valid 掩码。写侧收下即应答（`in.fire`），写命令用固定 ID 发出，B 响应按发出序返回，因此只需
  * 一条发出序 FIFO 记下每笔的槽号与「是否 RUN/QRD 边界」。已提交写指针只在边界项的写响应返回后
  * 推进，读侧只取已提交段，在途读深度为 1（不预取）。
  * flush 清指针与未发出的项；flush 期间上游仍 `ready=1` 接受并丢弃。已经发过 AW 或 W 的那一笔
  * 必须把突发发完，否则从口会一直等 WLAST。迟到的总线响应按在途计数吞掉。
  */
class QueenCmdQueueMem(val cfg: QueenConfig) extends Module {
    private val lanes = cfg.instructionLanes
    private val itemBytes = 64
    private val itemBits = itemBytes * 8
    private val beatBytes = cfg.memDataBits / 8
    private val beatBits = cfg.memDataBits
    private val beats = (itemBytes + beatBytes - 1) / beatBytes
    private val xferBytes = math.min(beatBytes, itemBytes)
    private val ptrW = log2Ceil(cfg.cmdRingDepth)
    private val countW = log2Ceil(cfg.cmdRingDepth + 1)
    // 在途写上限由响应 FIFO 的深度决定：它满了就不能再发 AW，否则响应无处配对。
    private val wrInflight = 2
    // 待发项缓冲要比在途写多一格：上游 accept 到入队有一拍延迟，admit 要为「本拍入队 + 下拍入队」留位。
    private val itemQDepth = wrInflight + 1

    require(lanes <= 4, s"QueenCmdQueueMem: valid 掩码固定在偏移 48，lane 数($lanes)不得超过 4")
    require(cfg.xlen >= 6, "QueenCmdQueueMem: 基址需要按 64 字节对齐检查")
    require(ptrW >= 1, "QueenCmdQueueMem: cmdRingDepth 至少为 2")

    val io = IO(new Bundle {
        val in = Flipped(Decoupled(Vec(lanes, Valid(new QueenDsaCommand(cfg)))))
        val admit = Output(Bool())
        val out = Decoupled(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
        val axi = master(Axi4(cfg.memAxiConfig))
        val base = Input(UInt(cfg.xlen.W))
        val cap = Input(UInt(countW.W))
        val flushing = Input(Bool())
        val wptr = Output(UInt(ptrW.W))
        val rptr = Output(UInt(ptrW.W))
        val wrOutstanding = Output(UInt(log2Ceil(wrInflight + 1).W))
        val empty = Output(Bool())
        val busErr = Output(Bool())
        val cfgErr = Output(Bool())
        val idle = Output(Bool())
    })

    // ---- 配置：基址必须 64 字节对齐，容量不得越过地址空间 ----
    private val spanWide = io.cap.pad(cfg.xlen + 1) << 6
    private val endWide = io.base.pad(spanWide.getWidth) + spanWide
    private val rangeOk = !endWide(cfg.xlen)
    private val capOk = io.cap <= cfg.cmdRingDepth.U
    private val cfgErr = io.base(5, 0) =/= 0.U || !rangeOk || !capOk
    private val enabled = !cfgErr && io.cap =/= 0.U

    private val awptr = RegInit(0.U(ptrW.W))
    private val cwptr = RegInit(0.U(ptrW.W))
    private val rptr = RegInit(0.U(ptrW.W))
    private val count = RegInit(0.U(countW.W))

    private def nextPtr(p: UInt): UInt =
        Mux(p === io.cap - 1.U, 0.U(ptrW.W), (p + 1.U)(ptrW - 1, 0))

    // ---- 队列项打包与解包 ----
    private def packItem(cmd: Vec[Valid[QueenDsaCommand]]): UInt = {
        val bytes = Wire(Vec(itemBytes, UInt(8.W)))
        bytes.foreach(_ := 0.U)
        for (i <- 0 until lanes) {
            for (b <- 0 until 4) {
                bytes(i * 12 + b) := cmd(i).bits.inst(8 * b + 7, 8 * b)
                bytes(i * 12 + 4 + b) := cmd(i).bits.rs1(8 * b + 7, 8 * b)
                bytes(i * 12 + 8 + b) := cmd(i).bits.rs2(8 * b + 7, 8 * b)
            }
        }
        val mask = (0 until lanes).map(i =>
            Mux(cmd(i).valid, (BigInt(1) << i).U(32.W), 0.U(32.W))).reduce(_ | _)
        for (b <- 0 until 4) bytes(48 + b) := mask(8 * b + 7, 8 * b)
        bytes.asUInt
    }

    private def unpackItem(item: UInt): Vec[Valid[QueenDsaCommand]] = {
        val bytes = item.asTypeOf(Vec(itemBytes, UInt(8.W)))
        val mask = Cat(bytes(51), bytes(50), bytes(49), bytes(48))
        VecInit((0 until lanes).map { i =>
            val c = Wire(Valid(new QueenDsaCommand(cfg)))
            c.valid := mask(i)
            c.bits.inst := Cat(bytes(i * 12 + 3), bytes(i * 12 + 2),
                bytes(i * 12 + 1), bytes(i * 12))
            c.bits.rs1 := Cat(bytes(i * 12 + 7), bytes(i * 12 + 6),
                bytes(i * 12 + 5), bytes(i * 12 + 4))
            c.bits.rs2 := Cat(bytes(i * 12 + 11), bytes(i * 12 + 10),
                bytes(i * 12 + 9), bytes(i * 12 + 8))
            c
        })
    }

    private def isBoundary(cmd: Vec[Valid[QueenDsaCommand]]): Bool =
        cmd.map { c =>
            val f3 = c.bits.inst(14, 12)
            c.valid && (f3 === 2.U || (f3 === 3.U && c.bits.inst(29, 26) === 9.U))
        }.reduce(_ || _)

    private val totalBits = beats * beatBits
    private val beatIdxW = if (beats > 1) log2Ceil(beats) else 1
    private def beatIdx(b: UInt): UInt = if (beats > 1) b(beatIdxW - 1, 0) else 0.U
    private def beatData(item: UInt, b: UInt): UInt = {
        val padded = item.pad(totalBits)
        VecInit((0 until beats).map(i =>
            padded(i * beatBits + beatBits - 1, i * beatBits)))(beatIdx(b))
    }
    private val strbMask =
        if (beatBytes <= itemBytes) (BigInt(1) << beatBytes) - 1
        else (BigInt(1) << itemBytes) - 1
    private val sizeBits = log2Ceil(xferBytes)

    // ---- 写侧：待发项缓冲 + 当前命令快照 + AW/W 状态机 ----
    private class ItemEntry extends Bundle {
        val item = UInt(itemBits.W)
        val idx = UInt(ptrW.W)
        val boundary = Bool()
    }
    private class RespEntry extends Bundle {
        val idx = UInt(ptrW.W)
        val boundary = Bool()
    }

    private val itemQ = Module(new Queue(new ItemEntry, itemQDepth, hasFlush = true))
    private val wrQ = Module(new Queue(new RespEntry, wrInflight, flow = true))

    private val curValid = RegInit(false.B)
    private val curItem = Reg(UInt(itemBits.W))
    private val curIdx = Reg(UInt(ptrW.W))
    private val curBoundary = Reg(Bool())
    private val awDone = RegInit(false.B)
    private val wBeat = RegInit(0.U(log2Ceil(beats + 1).W))

    private val awFire = io.axi.aw.fire
    private val wFire = io.axi.w.fire
    private val awComplete = awDone || awFire
    private val wComplete = (wBeat === (beats - 1).U) && wFire
    private val curDone = curValid && awComplete && wComplete
    // 已开头的突发必须发完，flush 也不能掐断；本拍刚握手出去的通道同样算数。
    private val partial = awDone || wBeat =/= 0.U || awFire || wFire
    private val issuing = curValid && !cfgErr

    io.axi.aw.valid := issuing && !awDone && wrQ.io.enq.ready
    io.axi.aw.payload.addr := io.base + (curIdx << 6)
    io.axi.aw.payload.id.foreach(_ := cfg.queueAxiId.U)
    io.axi.aw.payload.len.foreach(_ := (beats - 1).U)
    io.axi.aw.payload.size.foreach(_ := sizeBits.U)
    io.axi.aw.payload.burst.foreach(_ := Axi4.burst.INCR)
    if (cfg.extAtomic) io.axi.aw.payload.atop.foreach(_ := 0.U)

    // WVALID 不能依赖 AWREADY（AXI 禁止），因此等 AW 握手后的下一拍再发 W，
    // 写命令的 AW/W 配对因此始终一一对应。
    io.axi.w.valid := issuing && awDone && wBeat < beats.U
    io.axi.w.payload.data := beatData(curItem, wBeat)
    io.axi.w.payload.strb.foreach(_ := strbMask.U(beatBytes.W))
    io.axi.w.payload.last.foreach(_ := wBeat === (beats - 1).U)

    wrQ.io.enq.valid := awFire
    wrQ.io.enq.bits.idx := curIdx
    wrQ.io.enq.bits.boundary := curBoundary

    when(awFire) { awDone := true.B }
    when(wFire) { wBeat := wBeat + 1.U }
    // 快照复位必须排在握手之后：上一笔的最后一拍 W 与下一笔的快照可以同拍发生。
    itemQ.io.deq.ready := !io.flushing && (!curValid || curDone)
    when(itemQ.io.deq.fire) {
        curItem := itemQ.io.deq.bits.item
        curIdx := itemQ.io.deq.bits.idx
        curBoundary := itemQ.io.deq.bits.boundary
        curValid := true.B
        awDone := false.B
        wBeat := 0.U
    }.elsewhen(curDone) {
        curValid := false.B
    }

    // ---- 读侧：在途读深度 1，只取已提交段 ----
    private val rdState = RegInit(QueenQueueRdState.idle)
    private val rdBeat = RegInit(0.U(log2Ceil(beats + 1).W))
    private val rdBeats = Reg(Vec(beats, UInt(beatBits.W)))
    private val rdItem = rdBeats.asUInt(itemBits - 1, 0)

    private val canFetch = rdState === QueenQueueRdState.idle && !io.flushing &&
        enabled && rptr =/= cwptr
    io.axi.ar.valid := canFetch
    io.axi.ar.payload.addr := io.base + (rptr << 6)
    io.axi.ar.payload.id.foreach(_ := cfg.queueAxiId.U)
    io.axi.ar.payload.len.foreach(_ := (beats - 1).U)
    io.axi.ar.payload.size.foreach(_ := sizeBits.U)
    io.axi.ar.payload.burst.foreach(_ := Axi4.burst.INCR)

    io.out.valid := rdState === QueenQueueRdState.presenting && !io.flushing
    io.out.bits := unpackItem(rdItem)

    // ---- 响应与在途计数 ----
    io.axi.r.ready := true.B
    io.axi.b.ready := true.B
    private val rFire = io.axi.r.fire
    private val bFire = io.axi.b.fire
    private val rErr = io.axi.r.payload.resp.get =/= Axi4.resp.OKAY
    private val bErr = io.axi.b.payload.resp.get =/= Axi4.resp.OKAY

    private val deadWr = RegInit(0.U(log2Ceil(wrInflight + 1).W))
    private val deadRd = RegInit(0.U(log2Ceil(beats + 1).W))
    private val bPending = RegInit(0.U(log2Ceil(wrInflight + 1).W))
    private val swallowB = io.flushing || deadWr =/= 0.U
    private val swallowR = io.flushing || deadRd =/= 0.U

    assert(!io.axi.b.valid || wrQ.io.deq.valid,
        "QueenCmdQueueMem: write response without an outstanding transaction")
    assert(!io.axi.r.valid || rdState === QueenQueueRdState.receiving,
        "QueenCmdQueueMem: read response without an outstanding transaction")

    wrQ.io.deq.ready := bFire
    bPending := bPending + awFire.asUInt - bFire.asUInt

    when(bFire && !swallowB && wrQ.io.deq.bits.boundary) {
        cwptr := nextPtr(wrQ.io.deq.bits.idx)
    }

    when(rFire && !swallowR) {
        rdBeats(beatIdx(rdBeat)) := io.axi.r.payload.data
        when(rdBeat === (beats - 1).U) {
            rdState := QueenQueueRdState.presenting
        }.otherwise {
            rdBeat := rdBeat + 1.U
        }
    }
    when(io.axi.ar.fire) {
        rdState := QueenQueueRdState.receiving
        rdBeat := 0.U
    }
    when(io.out.fire) {
        rptr := nextPtr(rptr)
        rdState := QueenQueueRdState.idle
        rdBeat := 0.U
    }

    // ---- 上游准入：本拍出队释放的槽可被本拍接受的命令预约 ----
    private val accept = io.in.fire && !io.flushing
    private val usedAfterDeq = count - io.out.fire.asUInt
    private val room = usedAfterDeq < io.cap
    io.in.ready := io.flushing || (enabled && itemQ.io.enq.ready && room)
    // 上游 accept 后要到下一拍才入队，所以准入要看「本拍入队 + 下拍入队」两格是否都放得下。
    private val itemSpare = itemQ.io.count +& io.in.valid.asUInt
    io.admit := io.flushing || (enabled && (itemSpare +& 1.U) <= itemQDepth.U &&
        (usedAfterDeq +& io.in.valid.asUInt +& 1.U) <= io.cap)

    itemQ.io.enq.valid := accept
    itemQ.io.enq.bits.item := packItem(io.in.bits)
    itemQ.io.enq.bits.idx := awptr
    itemQ.io.enq.bits.boundary := isBoundary(io.in.bits)
    itemQ.io.flush.get := io.flushing

    when(accept) { awptr := nextPtr(awptr) }
    count := count + accept.asUInt - io.out.fire.asUInt

    // ---- flush：清指针，迟到响应按在途计数吞掉 ----
    private val wasFlushing = RegNext(io.flushing, false.B)
    when(io.flushing && !wasFlushing) {
        deadWr := bPending + awFire.asUInt - bFire.asUInt
        deadRd := Mux(rdState === QueenQueueRdState.receiving,
            beats.U - rdBeat - rFire.asUInt, 0.U)
    }.otherwise {
        when(swallowB && bFire && deadWr =/= 0.U) { deadWr := deadWr - 1.U }
        when(swallowR && rFire && deadRd =/= 0.U) { deadRd := deadRd - 1.U }
    }
    when(io.flushing) {
        awptr := 0.U
        cwptr := 0.U
        rptr := 0.U
        count := 0.U
        rdState := QueenQueueRdState.idle
        rdBeat := 0.U
        when(curValid && (!partial || curDone)) { curValid := false.B }
    }

    io.busErr := (bFire && bErr && !swallowB) || (rFire && rErr && !swallowR)
    io.cfgErr := cfgErr
    io.wptr := cwptr
    io.rptr := rptr
    io.wrOutstanding := bPending
    io.empty := count === 0.U
    io.idle := count === 0.U && !itemQ.io.deq.valid && !curValid &&
        wrQ.io.count === 0.U && rdState === QueenQueueRdState.idle &&
        deadWr === 0.U && deadRd === 0.U
}

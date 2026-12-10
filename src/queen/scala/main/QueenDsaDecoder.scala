import chisel3._
import chisel3.util._

class QueenDsaCommand(val cfg: QueenConfig) extends Bundle {
    val inst = UInt(32.W)
    val rs1 = UInt(cfg.xlen.W)
    val rs2 = UInt(cfg.xlen.W)
}

class QueenDsaDecoder(val cfg: QueenConfig) extends Module {
    val io = IO(new Bundle {
        val inst = Vec(cfg.instructionLanes, Flipped(Decoupled(new QueenIssue(cfg))))
        // 与 scalar core 的 reg_read 总线同形：每 lane 两个槽，[2i]=rs1、[2i+1]=rs2。
        val regRead = Vec(2 * cfg.instructionLanes, Flipped(Valid(UInt(cfg.xlen.W))))
        val gemm = Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
        val dma = Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
        val scheduler = Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
        val trap = Valid(new QueenTrap(cfg))
        val qrdUsed = Input(UInt(log2Ceil(cfg.qrdDepth + 1).W))
        val qrdAlloc = Vec(cfg.instructionLanes, Valid(new QueenQrdEntry(cfg)))
        val flushing = Input(Bool())
        // 队列 0 = GEMM、1 = DMA；基址/容量由 SCHED 寄存器区配置，软件必须在发第一条指令前写好。
        val qBase = Input(Vec(2, UInt(cfg.xlen.W)))
        val qCap = Input(Vec(2, UInt(log2Ceil(cfg.cmdRingDepth + 1).W)))
        val qWptr = Output(Vec(2, UInt(log2Ceil(cfg.cmdRingDepth).W)))
        val qRptr = Output(Vec(2, UInt(log2Ceil(cfg.cmdRingDepth).W)))
        val qState = Output(Vec(2, UInt(3.W)))
        val qBusErr = Output(Vec(2, Bool()))
        val qCfgErr = Output(Vec(2, Bool()))
        // 每个来源的越权掩码：bit0 允许 GEMM、bit1 允许 DMA，SCHED 恒允许。
        val srcAllow = Input(Vec(cfg.numSources, UInt(2.W)))
        // 本拍被 accept 后丢弃的越权 lane，按端点分：0 = GEMM、1 = DMA。
        val srcFault = Output(Vec(2, Bool()))
        val gemmAxi = master(Axi4(cfg.memAxiConfig))
        val dmaAxi = master(Axi4(cfg.memAxiConfig))
        val idle = Output(Bool())
    })

    private val GEMM = 0
    private val DMA = 1
    private val SCHED = 3

    private def hasLane(packet: Vec[Valid[QueenDsaCommand]], endpoint: Int): Bool =
        packet.zipWithIndex.map { case (lane, i) =>
            lane.valid && !batchDenied(i) && lane.bits.inst(31, 30) === endpoint.U
        }.reduce(_ || _)

    private def selectLanes(packet: Vec[Valid[QueenDsaCommand]], endpoint: Int):
        Vec[Valid[QueenDsaCommand]] = VecInit(packet.zipWithIndex.map { case (lane, i) =>
        val out = Wire(Valid(new QueenDsaCommand(cfg)))
        val hit = lane.valid && !batchDenied(i) && lane.bits.inst(31, 30) === endpoint.U
        out.valid := hit
        out.bits := Mux(hit, lane.bits, 0.U.asTypeOf(chiselTypeOf(lane.bits)))
        out
    })

    /** 越权 lane 在 accept 时判定：来源掩码不覆盖该端点，或该队列容量为 0，都算越权。
      * 来源编号超出 numSources 时按全 0 掩码处理，同样越权。 */
    private def srcAllowOf(src: UInt): UInt =
        if (cfg.numSources == 1) Mux(src === 0.U, io.srcAllow(0), 0.U(2.W))
        else Mux(src < cfg.numSources.U, io.srcAllow(src), 0.U(2.W))

    private val pending = RegInit(VecInit(Seq.fill(cfg.instructionLanes)(false.B)))
    private val pendingInst = Reg(Vec(cfg.instructionLanes, UInt(32.W)))
    private val pendingDenied = RegInit(VecInit(Seq.fill(cfg.instructionLanes)(false.B)))
    private val batch = Wire(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
    private val denied = Wire(Vec(cfg.instructionLanes, Bool()))
    private val deniedFire = Wire(Vec(cfg.instructionLanes, Bool()))
    private val batchDenied = Wire(Vec(cfg.instructionLanes, Bool()))

    for (i <- 0 until cfg.instructionLanes) {
        pending(i) := io.inst(i).fire && !io.flushing
        pendingDenied(i) := io.inst(i).fire && !io.flushing && denied(i)
        when(io.inst(i).fire && !io.flushing) {
            pendingInst(i) := io.inst(i).bits.inst
        }
        batch(i).valid := pending(i)
        batchDenied(i) := pending(i) && pendingDenied(i)
        batch(i).bits.inst := Mux(pending(i), pendingInst(i), 0.U)
        val r1 = io.regRead(2 * i)
        val r2 = io.regRead(2 * i + 1)
        batch(i).bits.rs1 := Mux(pending(i) && r1.valid, r1.bits, 0.U)
        batch(i).bits.rs2 := Mux(pending(i) && r2.valid, r2.bits, 0.U)
    }

    // GEMM 与 DMA 各持一条内存队列，项落在外部内存里；一侧停住只钉住自己的队列。
    // 准入由队列模块的 admit 给出：上游 accept 到入队有一拍延迟，admit 预留了本拍与下拍两格。
    private val gemmQueue = Module(new QueenCmdQueueMem(cfg))
    private val dmaQueue = Module(new QueenCmdQueueMem(cfg))
    private val queues = Seq(gemmQueue, dmaQueue)
    for ((q, i) <- queues.zipWithIndex) {
        q.io.base := io.qBase(i)
        q.io.cap := io.qCap(i)
        q.io.flushing := io.flushing
        io.qWptr(i) := q.io.wptr
        io.qRptr(i) := q.io.rptr
        io.qState(i) := Cat(q.io.empty, q.io.wrOutstanding)
        io.qBusErr(i) := q.io.busErr
        io.qCfgErr(i) := q.io.cfgErr
    }
    io.gemmAxi <> gemmQueue.io.axi
    io.dmaAxi <> dmaQueue.io.axi

    private val gemmEnqValid = hasLane(batch, GEMM) && !io.flushing
    private val dmaEnqValid = hasLane(batch, DMA) && !io.flushing
    gemmQueue.io.in.valid := gemmEnqValid
    gemmQueue.io.in.bits := selectLanes(batch, GEMM)
    dmaQueue.io.in.valid := dmaEnqValid
    dmaQueue.io.in.bits := selectLanes(batch, DMA)
    io.gemm <> gemmQueue.io.out
    io.dma <> dmaQueue.io.out

    private val gemmReady = gemmQueue.io.admit
    private val dmaReady = dmaQueue.io.admit

    // SCHED never waits, so it bypasses the command FIFOs and keeps a single entry.
    private val schedValid = RegInit(false.B)
    private val schedBits = Reg(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
    io.scheduler.valid := schedValid
    io.scheduler.bits := schedBits
    private val schedEnq = hasLane(batch, SCHED) && !io.flushing
    when(io.scheduler.fire) { schedValid := false.B }
    when(schedEnq) {
        schedValid := true.B
        schedBits := selectLanes(batch, SCHED)
    }
    when(io.flushing) { schedValid := false.B }
    private val schedUsed = schedValid.asUInt +& schedEnq.asUInt - io.scheduler.fire.asUInt
    private val schedReady = schedUsed < 1.U

    // Capacity is reserved at accept time because the next-cycle operands cannot stall.
    // Legality is decided before accept: an illegal lane never fires, and every lane at or
    // after the first illegal one is held back so program order stays intact.
    private val gemmOpen = RegInit(false.B)
    private val dmaOpen = RegInit(false.B)

    private def trapCause(inst: UInt, gOpen: Bool, dOpen: Bool): UInt = {
        val funct3 = inst(14, 12)
        val endpoint = inst(31, 30)
        val cmd = inst(29, 26)
        val aux = inst(11, 7)
        val isCtrl = funct3 === 3.U
        val schedOnly = cmd === 10.U
        // POLL_EQ/ATOMIC_RMW 由端点队列自己的同步执行点执行，只接受 GEMM/DMA。
        val gemmDmaOnly = cmd === 0.U || cmd === 6.U || cmd === 8.U || cmd === 9.U
        val noSched = cmd === 1.U || cmd === 2.U
        val auxZero = cmd === 0.U || cmd === 5.U || cmd === 6.U || cmd === 9.U || cmd === 10.U
        val auxHiZero = cmd === 2.U || cmd === 3.U
        val bit25Zero = cmd =/= 4.U
        val cause = Wire(UInt(cfg.trapCauseWidth.W))
        cause := QueenTrapCause.none.U
        when(inst(6, 0) =/= 0x0b.U) {
            cause := QueenTrapCause.opcode.U
        }.elsewhen(funct3 > 3.U) {
            cause := QueenTrapCause.funct3.U
        }.elsewhen(isCtrl && (cmd === 7.U || cmd >= 11.U)) {
            cause := QueenTrapCause.cmd.U
        }.elsewhen(endpoint === 2.U || (isCtrl && ((schedOnly && endpoint =/= SCHED.U) ||
            (gemmDmaOnly && endpoint =/= GEMM.U && endpoint =/= DMA.U) ||
            (noSched && endpoint === SCHED.U)))) {
            // endpoint=2 是 VPU，由 scalar decoder 直发，进 Queen 就没有队列可入。
            cause := QueenTrapCause.endpoint.U
        }.elsewhen((funct3 === 0.U && inst(10, 7) =/= 0.U) ||
            (funct3 === 1.U && aux =/= 0.U) ||
            (funct3 === 2.U && inst(19, 15) =/= 0.U) ||
            (isCtrl && ((auxZero && aux =/= 0.U) ||
                (auxHiZero && aux(4, 3) =/= 0.U) ||
                (cmd === 8.U && aux(4, 2) =/= 0.U)))) {
            cause := QueenTrapCause.reserved.U
        }.elsewhen(funct3 === 0.U && Cat(inst(11), inst(29, 25)) === 63.U) {
            cause := QueenTrapCause.regBase.U
        }.elsewhen(isCtrl && bit25Zero && inst(25)) {
            cause := QueenTrapCause.bit25.U
        }.elsewhen(isCtrl && cmd === 9.U && !Mux(endpoint === GEMM.U, gOpen, dOpen)) {
            cause := QueenTrapCause.emptyRun.U
        }
        cause
    }

    private val illegal = Wire(Vec(cfg.instructionLanes, UInt(cfg.trapCauseWidth.W)))
    private val blocked = Wire(Vec(cfg.instructionLanes, Bool()))
    private val ready = Wire(Vec(cfg.instructionLanes, Bool()))
    private var gOpen: Bool = gemmOpen
    private var dOpen: Bool = dmaOpen
    // QRD 槽在 accept 时分配，不是在派发时：否则排在 WAIT 后面的读会被后发的读超车。
    private var qrdCnt = 0.U(log2Ceil(cfg.instructionLanes + 1).W)
    for (i <- 0 until cfg.instructionLanes) {
        val inst = io.inst(i).bits.inst
        illegal(i) := trapCause(inst, gOpen, dOpen)
        blocked(i) := (0 to i).map(j => io.inst(j).valid && illegal(j) =/= 0.U).reduce(_ || _)
        val endpoint = inst(31, 30)
        val isQwr = inst(14, 12) === 0.U || inst(14, 12) === 1.U
        val isRun = inst(14, 12) === 3.U && inst(29, 26) === 9.U
        val isQrd = inst(14, 12) === 2.U
        val allow = srcAllowOf(io.inst(i).bits.source)
        denied(i) := (endpoint === GEMM.U && (!allow(0) || io.qCap(0) === 0.U)) ||
            (endpoint === DMA.U && (!allow(1) || io.qCap(1) === 0.U))
        val resourceReady = io.flushing ||
            (endpoint === GEMM.U) && gemmReady ||
            (endpoint === DMA.U) && dmaReady ||
            (endpoint === SCHED.U) && schedReady
        val qrdRoom = (io.qrdUsed +& qrdCnt +& isQrd.asUInt) <= cfg.qrdDepth.U
        // 越权 lane 照常 accept（否则发起方会一直等 ready），但不入队、不开/关组。
        ready(i) := !blocked(i) && (!isQrd || qrdRoom) && (denied(i) || resourceReady)
        val fire = io.inst(i).valid && ready(i)
        deniedFire(i) := fire && denied(i)
        qrdCnt = qrdCnt + Mux(fire && isQrd, 1.U, 0.U)
        io.qrdAlloc(i).valid := fire && isQrd
        io.qrdAlloc(i).bits.pc := io.inst(i).bits.pc
        io.qrdAlloc(i).bits.rdIndex := inst(11, 7)
        io.qrdAlloc(i).bits.source := Mux(endpoint === SCHED.U, 2.U, endpoint)
        // 被丢弃的读拿不到响应，只能按 dummy 出队，否则发起方会一直等写回。
        io.qrdAlloc(i).bits.dummy := io.flushing || denied(i)
        // openGroup folds in lane order so a QWR and a RUN in the same packet stay ordered.
        gOpen = Mux(endpoint === GEMM.U,
            Mux(fire && isQwr && !denied(i), true.B,
                Mux(fire && isRun && !denied(i), false.B, gOpen)), gOpen)
        dOpen = Mux(endpoint === DMA.U,
            Mux(fire && isQwr && !denied(i), true.B,
                Mux(fire && isRun && !denied(i), false.B, dOpen)), dOpen)
    }
    gemmOpen := Mux(io.flushing, false.B, gOpen)
    dmaOpen := Mux(io.flushing, false.B, dOpen)

    private val illegalValid = VecInit((0 until cfg.instructionLanes).map(i =>
        io.inst(i).valid && illegal(i) =/= 0.U))
    private val firstIllegal = PriorityEncoder(illegalValid)
    io.trap.valid := illegalValid.asUInt.orR
    io.trap.bits.pc := io.inst(firstIllegal).bits.pc
    io.trap.bits.inst := io.inst(firstIllegal).bits.inst
    io.trap.bits.cause := illegal(firstIllegal)

    for (i <- 0 until cfg.instructionLanes) {
        io.inst(i).ready := ready(i)
    }

    for (k <- 0 until 2) {
        io.srcFault(k) := !io.flushing && VecInit((0 until cfg.instructionLanes).map(i =>
            deniedFire(i) && io.inst(i).bits.inst(31, 30) === k.U)).asUInt.orR
    }

    io.idle := gemmQueue.io.idle && dmaQueue.io.idle &&
        !schedValid && !pending.asUInt.orR
}

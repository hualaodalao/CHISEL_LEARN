import chisel3._
import chisel3.util._

/** 端点同步执行点：队列读侧与 `QueenEndpointCtrl` 之间，按程序序执行本端点的同步命令。
  *
  * 本级消费 SIGNAL_EVENT/SIGNAL_TIMELINE、POLL_EQ、ATOMIC_RMW，以及落在 `0x300..0x3FF` 的
  * QWR1/QRD（Queen 内部寄存器窗口，不转发给设备）；其余命令整片转发给 `QueenEndpointCtrl`。
  * POLL_EQ 只阻塞本端点队列，ATOMIC_RMW 发出即放行，在途笔数受共用内存主接口的在途表约束。
  * QRD 应答可能来自设备或本窗口：窗口读只在设备侧无在途读时才应答，保证响应按请求序退休。
  */
class QueenEndpointSync(val cfg: QueenConfig, val queue: Int) extends Module {
    require(queue == 0 || queue == 1, "QueenEndpointSync: queue 只能是 0(GEMM) 或 1(DMA)")
    val io = IO(new Bundle {
        val in = Flipped(Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg)))))
        val out = Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
        val sw = Output(new QueenSyncWrite(cfg))
        val wrErr = Output(Bool())
        val devResp = Flipped(Decoupled(new QueenDsaRegResp))
        val resp = Decoupled(new QueenDsaRegResp)
        val memReq = Decoupled(new QueenMemReq(cfg))
        val rdData = Flipped(Valid(UInt(32.W)))
        val memUsed = Input(UInt(log2Ceil(cfg.memInflightDepth + 1).W))
        val addrErr = Output(Bool())
        val timeout = Output(Bool())
        val flushing = Input(Bool())
        val idle = Output(Bool())
    })

    private val lanes = cfg.instructionLanes
    private val cntW = log2Ceil(lanes + 1)
    private val active = RegInit(false.B)
    private val pkt = Reg(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
    private val base = RegInit(0.U(cntW.W))

    private val done = active && base >= lanes.U
    io.in.ready := !active || done
    io.idle := !active

    private val inRange = active && base < lanes.U
    private def at(i: UInt): Valid[QueenDsaCommand] =
        if (lanes == 1) pkt(0) else pkt(i(log2Ceil(lanes) - 1, 0))

    private val cand = Wire(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
    private val candSync = Wire(Vec(lanes, Bool()))
    for (j <- 0 until lanes) {
        val idx = base +& j.U
        val slot = at(idx)
        val funct3 = slot.bits.inst(14, 12)
        val cmd = slot.bits.inst(29, 26)
        val addr = slot.bits.inst(29, 20)
        cand(j).valid := inRange && idx < lanes.U && slot.valid
        cand(j).bits := slot.bits
        val isCtrl = funct3 === 3.U
        val syncCmd = isCtrl && (cmd === 3.U || cmd === 4.U || cmd === 6.U || cmd === 8.U)
        val window = (funct3 === 1.U || funct3 === 2.U) && addr >= 0x300.U
        candSync(j) := cand(j).valid && (syncCmd || window)
    }

    private def firstIdx(sel: Vec[Bool]): UInt = {
        val idx = WireDefault(0.U(cntW.W))
        for (j <- (0 until lanes).reverse) {
            when(sel(j)) { idx := j.U(cntW.W) }
        }
        idx
    }

    private def pick[T <: Data](sel: Vec[Bool], get: Int => T, zero: T): T = {
        val out = WireDefault(zero)
        for (j <- (0 until lanes).reverse) {
            when(sel(j)) { out := get(j) }
        }
        out
    }

    private val hasSync = candSync.asUInt.orR
    private val firstValidIdx = firstIdx(VecInit(cand.map(_.valid)))
    private val firstSyncIdx = firstIdx(candSync)
    // 首条有效 lane 就是同步命令时独占一拍消费，否则把排在它之前的切片转发下去。
    private val alone = hasSync && firstValidIdx === firstSyncIdx
    private val room = lanes.U(cntW.W) - base
    private val fwdLen = Mux(hasSync, firstSyncIdx, room)
    private val beatLen = Mux(alone, firstSyncIdx + 1.U, fwdLen)

    private val fwd = VecInit((0 until lanes).map(j =>
        !alone && cand(j).valid && j.U(cntW.W) < fwdLen))
    for (j <- 0 until lanes) {
        io.out.bits(j).valid := fwd(j)
        io.out.bits(j).bits := Mux(fwd(j), cand(j).bits, 0.U.asTypeOf(new QueenDsaCommand(cfg)))
    }
    io.out.valid := fwd.asUInt.orR && !io.flushing

    private val sel = VecInit((0 until lanes).map(j => alone && j.U(cntW.W) === firstSyncIdx))
    private val inst = pick(sel, j => cand(j).bits.inst, 0.U(32.W))
    private val rs1 = pick(sel, j => cand(j).bits.rs1, 0.U(cfg.xlen.W))
    private val rs2 = pick(sel, j => cand(j).bits.rs2, 0.U(cfg.xlen.W))
    private val funct3 = inst(14, 12)
    private val cmd = inst(29, 26)
    private val addr = inst(29, 20)
    private val isCtrl = funct3 === 3.U
    private val isQrd = funct3 === 2.U
    private val isQwr1 = funct3 === 1.U
    private val isSignalEvent = isCtrl && cmd === 4.U
    private val isSignalTimeline = isCtrl && cmd === 3.U
    private val isPollEq = isCtrl && cmd === 6.U
    private val isAtomic = isCtrl && cmd === 8.U
    private val supported = isQrd || isQwr1 || isSignalEvent || isSignalTimeline ||
        isPollEq || isAtomic
    private val exec = alone && supported && !io.flushing

    assert(!alone || supported,
        "QueenEndpointSync: unsupported command reached the endpoint sync point")

    // ---- Queen 内部寄存器窗口：本端点只认自己的 0x300+0x10q 子段，其余窗口地址一律拒绝 ----
    private val pollInterval = RegInit(8.U(32.W))
    private val pollTimeoutReg = RegInit(0.U(32.W))
    private val ownWindow = addr(7, 4) === queue.U(4.W)
    private val isIntervalAddr = ownWindow && addr(3, 0) === 0.U
    private val isTimeoutAddr = ownWindow && addr(3, 0) === 1.U
    private val rdOk = isIntervalAddr || isTimeoutAddr

    private val winWr = exec && isQwr1
    private val winRd = exec && isQrd
    private val wrOk = isTimeoutAddr || (isIntervalAddr && rs1 =/= 0.U)
    when(winWr && isIntervalAddr && rs1 =/= 0.U) { pollInterval := rs1 }
    when(winWr && isTimeoutAddr) { pollTimeoutReg := rs1 }
    io.wrErr := winWr && !wrOk

    private val localResp = Wire(new QueenDsaRegResp)
    localResp.err := !rdOk
    localResp.data := Mux(!rdOk, 0.U(32.W), Mux(isIntervalAddr, pollInterval, pollTimeoutReg))

    // ---- QRD 应答合并：设备应答直接透传，窗口读等设备侧在途读清空后再应答 ----
    private val pendW = log2Ceil(cfg.qrdDepth + 1)
    private val devPending = RegInit(0.U(pendW.W))
    private val fwdQrd = PopCount(VecInit((0 until lanes).map(j =>
        fwd(j) && cand(j).bits.inst(14, 12) === 2.U)))
    private val devRespValid = io.devResp.valid && devPending =/= 0.U && !io.flushing
    private val localReady = winRd && devPending === 0.U
    io.devResp.ready := true.B
    io.resp.valid := localReady || devRespValid
    io.resp.bits := Mux(localReady, localResp, io.devResp.bits)
    devPending := Mux(io.flushing, 0.U(pendW.W),
        (devPending +& Mux(io.out.fire, fwdQrd, 0.U) - devRespValid.asUInt)(pendW - 1, 0))

    io.sw.valid := exec && (isSignalEvent || isSignalTimeline)
    io.sw.isTimeline := isSignalTimeline
    io.sw.index := inst(11, 7)
    io.sw.clr := isSignalEvent && !inst(25)
    // 自增/赋值取决于 rs1 的寄存器索引是否为 x0，不是读回值。
    io.sw.assign := isSignalTimeline && inst(19, 15) =/= 0.U
    io.sw.data := rs1

    // ---- polling 执行点：POLL_EQ 跨多拍持有队头，期间不执行本队列的其它命令 ----
    private val pollBusy = RegInit(false.B)
    private val pollWait = RegInit(false.B)
    private val pollTimer = RegInit(0.U(32.W))
    private val pollAddr = Reg(UInt(cfg.xlen.W))
    private val pollExp = Reg(UInt(32.W))
    private val timeoutCnt = RegInit(0.U(32.W))

    private val pollStart = exec && isPollEq && !pollBusy
    private val pollMisalign = pollStart && rs1(1, 0) =/= 0.U
    private val timeoutEn = pollTimeoutReg =/= 0.U
    private val pollTimeout = pollBusy && timeoutEn && timeoutCnt === 0.U
    private val pollMatch = pollBusy && pollWait && io.rdData.valid &&
        io.rdData.bits === pollExp && !pollTimeout
    private val pollMiss = pollBusy && pollWait && io.rdData.valid &&
        io.rdData.bits =/= pollExp && !pollTimeout
    private val pollIssue = pollBusy && !pollWait && pollTimer === 0.U && !pollTimeout
    // 超时中止前必须等已发出的那笔 READ 回来：rdData 按请求序在退休时给出，提前放行会让这笔
    // 迟到的读结果先于下一条 POLL_EQ 的读到达并被比较器误用。pollWait 恰好标记「有一笔 READ 在途」。
    private val pollAbort = pollTimeout && (!pollWait || io.rdData.valid)

    when(pollStart && !pollMisalign) {
        pollBusy := true.B
        pollWait := false.B
        pollTimer := 0.U
        pollAddr := rs1
        pollExp := rs2
        timeoutCnt := pollTimeoutReg
    }
    when(pollIssue && io.memReq.fire) { pollWait := true.B }
    when(pollMatch) { pollBusy := false.B; pollWait := false.B }
    when(pollMiss) { pollWait := false.B; pollTimer := pollInterval }
    when(pollAbort) { pollBusy := false.B; pollWait := false.B }
    when(pollBusy && !pollWait && pollTimer =/= 0.U) { pollTimer := pollTimer - 1.U }
    when(pollBusy && timeoutEn && timeoutCnt =/= 0.U) { timeoutCnt := timeoutCnt - 1.U }
    io.timeout := pollAbort && !io.flushing

    private val atomicOp = MuxLookup(inst(8, 7), QueenMemOp.READ.asUInt)(Seq(
        0.U -> QueenMemOp.ATOMIC_ADD.asUInt,
        1.U -> QueenMemOp.ATOMIC_CLR.asUInt,
        2.U -> QueenMemOp.ATOMIC_SET.asUInt,
        3.U -> QueenMemOp.ATOMIC_SWAP.asUInt)).asTypeOf(QueenMemOp())
    private val atomicStart = exec && isAtomic && !pollBusy
    private val atomicMisalign = atomicStart && rs1(1, 0) =/= 0.U
    private val memRoom = io.memUsed < cfg.memInflightDepth.U

    io.memReq.valid := (pollIssue || (atomicStart && !atomicMisalign)) && memRoom && !io.flushing
    io.memReq.bits.op := Mux(pollIssue, QueenMemOp.READ.asUInt, atomicOp.asUInt)
        .asTypeOf(QueenMemOp())
    io.memReq.bits.address := Mux(pollIssue, pollAddr, rs1)
    io.memReq.bits.operand := Mux(pollIssue, 0.U(32.W), rs2)
    io.addrErr := pollMisalign || atomicMisalign

    private val aloneDone = Mux(isPollEq, pollMatch || pollMisalign || pollAbort,
        Mux(isAtomic, atomicMisalign || io.memReq.fire,
            Mux(isQrd, localReady && io.resp.ready, exec)))
    private val advance = inRange && Mux(alone, aloneDone,
        !pollBusy && (io.out.fire || !io.out.valid))
    when(advance) { base := base + beatLen }
    when(done && !io.in.fire) { active := false.B }
    when(io.in.fire && !io.flushing) {
        pkt := io.in.bits
        base := 0.U
        active := true.B
    }
    // flush 期间整包丢弃并中止 polling：ready 仍为 1 让队列读侧排空。
    when(io.flushing) {
        active := false.B
        base := 0.U
        pollBusy := false.B
        pollWait := false.B
        pollTimer := 0.U
        timeoutCnt := 0.U
    }
}

import chisel3._
import chisel3.util._

/** SCHED 端点控制器：同步指令执行 + Scheduler 寄存器前端。
  *
  * 队头连续的 QWR1/QWR2 切片一拍并行执行；其余命令独占执行点，因此 QWR→SIGNAL→QRD 天然保序。
  * POLL_EQ/ATOMIC_RMW 由各端点队列自己的同步执行点执行（`QueenEndpointSync`），不再进 SCHED。
  *
  * 寄存器映射：0x00 FAULT_CLEAR(WO) / 0x01 RECOVER(WO) /
  * 0x02..0x05 POLL_INTERVAL/POLL_TIMEOUT_GEMM/DMA(RW) /
  * 0x40..0x5F EVENT[0..31](RO) / 0x60..0x67 TIMELINE[0..7](RO) /
  * 0x68..0x6B FAULT_VALID/KIND/ENDPOINT/CODE(RO) /
  * 0x70..0x71 Q_BASE_GEMM/DMA(RW) / 0x72..0x73 Q_CAP_GEMM/DMA(RW) /
  * 0x74..0x75 Q_WPTR(RO) / 0x76..0x77 Q_RPTR(RO) / 0x78 Q_OSTATE(RO) / 0x79 Q_PACK_TIMEOUT(RW) /
  * 0x7A LOOP_STATE(RO) / 0x7B..0x7C LOOP_LEFT_GEMM/DMA(RO) / 0x7D LOOP_ABORT(WO)。
  * 队列寄存器只能由 QWR1 访问：QWR2 的 regBase 只有 6 位，够不到 0x70 以上。
  * poll 配置落在 QWR2 的 6 位范围内，0x02/0x03 与 0x04/0x05 各可由一条 QWR2 同拍写。
  * 其余地址写回 wrErr、读回 err。
  */
class QueenSchedCtrl(val cfg: QueenConfig) extends Module {
    val io = IO(new Bundle {
        val in = Flipped(Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg)))))
        val sw = Output(new QueenSyncWrite(cfg))
        val resp = Decoupled(new QueenDsaRegResp)
        val wrErr = Output(Vec(cfg.instructionLanes, Bool()))
        val faultClear = Output(Bool())
        val flushTrig = Output(Bool())
        val trace = Valid(new QueenTraceRecord(cfg))
        val events = Input(Vec(cfg.eventGroupCount, UInt(32.W)))
        val timelines = Input(Vec(cfg.timelineCount, UInt(32.W)))
        val faultValid = Input(Bool())
        val faultKind = Input(UInt(cfg.faultKindWidth.W))
        val faultEndpoint = Input(UInt(2.W))
        val faultCode = Input(UInt(cfg.faultCodeWidth.W))
        val flushing = Input(Bool())
        val idle = Output(Bool())
        // 指令队列配置与状态；两条队列的基址/容量由 SCHED 寄存器区持有。
        val qBase = Output(Vec(2, UInt(cfg.xlen.W)))
        val qCap = Output(Vec(2, UInt(log2Ceil(cfg.cmdRingDepth + 1).W)))
        val qWptr = Input(Vec(2, UInt(log2Ceil(cfg.cmdRingDepth).W)))
        val qRptr = Input(Vec(2, UInt(log2Ceil(cfg.cmdRingDepth).W)))
        val qState = Input(Vec(2, UInt(cfg.qStateWidth.W)))
        val qPackTimeout = Output(UInt(8.W))
        // poll 的间隔与超时是初始化期静态配置：两条队列各一对，不随 flush 复位。
        val pollInterval = Output(Vec(2, UInt(32.W)))
        val pollTimeout = Output(Vec(2, UInt(32.W)))
        // 两条队列循环控制器的状态汇总与剩余轮数；abort 由软件写 0x7D 触发。
        val loopState = Input(UInt(32.W))
        val loopLeft = Input(Vec(2, UInt(32.W)))
        val loopAbort = Output(Vec(2, Bool()))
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
    private val candWr = Wire(Vec(lanes, Bool()))
    private val candOther = Wire(Vec(lanes, Bool()))
    for (j <- 0 until lanes) {
        val idx = base +& j.U
        val slot = at(idx)
        val funct3 = slot.bits.inst(14, 12)
        cand(j).valid := inRange && idx < lanes.U && slot.valid
        cand(j).bits := slot.bits
        candWr(j) := cand(j).valid && (funct3 === 0.U || funct3 === 1.U)
        candOther(j) := cand(j).valid && !candWr(j)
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

    private val hasOther = candOther.asUInt.orR
    private val hasValid = cand.map(_.valid).reduce(_ || _)
    private val firstValidIdx = firstIdx(VecInit(cand.map(_.valid)))
    private val firstOtherIdx = firstIdx(candOther)
    private val alone = hasOther && firstValidIdx === firstOtherIdx
    private val room = lanes.U(cntW.W) - base
    private val fwdLen = Mux(hasOther, firstOtherIdx, room)
    private val beatLen = Mux(alone, firstOtherIdx + 1.U, fwdLen)

    private val wrSel = VecInit((0 until lanes).map(j =>
        !alone && !io.flushing && cand(j).valid && j.U(cntW.W) < fwdLen))
    // QWR2 的 regBase 只有 6 位，够不到 0x70 以上的队列寄存器，所以队列配置只能由 QWR1 写。
    private def qwr1(addr: UInt): Bool =
        addr === 0x70.U || addr === 0x71.U || addr === 0x72.U || addr === 0x73.U ||
            addr === 0x79.U
    private def isPollAddr(addr: UInt): Bool = addr >= 2.U && addr <= 5.U
    private def isPollIntervalAddr(addr: UInt): Bool = addr === 2.U || addr === 4.U
    private def wrLegal(addr: UInt, w1: Bool): Bool =
        addr === 0.U || addr === 1.U || isPollAddr(addr) ||
            (w1 && (qwr1(addr) || addr === 0x7d.U))
    private val qBaseReg = RegInit(VecInit(Seq.fill(2)(0.U(cfg.xlen.W))))
    private val qCapReg = RegInit(VecInit(Seq.fill(2)(0.U(log2Ceil(cfg.cmdRingDepth + 1).W))))
    // 打包超时是配置类寄存器：两条队列共用一个，不随 flush 复位。
    private val qPackTimeoutReg = RegInit(8.U(8.W))
    private val pollIntervalReg = RegInit(VecInit(Seq.fill(2)(8.U(32.W))))
    private val pollTimeoutReg = RegInit(VecInit(Seq.fill(2)(0.U(32.W))))
    private val clear = Wire(Vec(lanes, Bool()))
    private val recover = Wire(Vec(lanes, Bool()))
    private val abortWr = Wire(Vec(lanes, Bool()))
    for (j <- 0 until lanes) {
        val b = cand(j).bits
        val isW2 = b.inst(14, 12) === 0.U
        val isW1 = b.inst(14, 12) === 1.U
        val regBase = Cat(0.U(4.W), Cat(b.inst(11), b.inst(29, 25)))
        val addr0 = Mux(isW2, regBase, b.inst(29, 20))
        val addr1 = regBase + 1.U(10.W)
        // 间隔写 0 会让 POLL_EQ 退化成每拍重试，判非法并保留原值。
        val bad0 = isPollIntervalAddr(addr0) && b.rs1 === 0.U
        val bad1 = isPollIntervalAddr(addr1) && b.rs2 === 0.U
        io.wrErr(j) := wrSel(j) &&
            (!wrLegal(addr0, isW1) || bad0 || (isW2 && (!wrLegal(addr1, false.B) || bad1)))
        clear(j) := wrSel(j) && (addr0 === 0.U || (isW2 && addr1 === 0.U))
        recover(j) := wrSel(j) && (addr0 === 1.U || (isW2 && addr1 === 1.U))
        abortWr(j) := wrSel(j) && isW1 && addr0 === 0x7d.U
        when(wrSel(j) && isW1 && addr0 === 0x70.U) { qBaseReg(0) := b.rs1 }
        when(wrSel(j) && isW1 && addr0 === 0x71.U) { qBaseReg(1) := b.rs1 }
        when(wrSel(j) && isW1 && addr0 === 0x72.U) { qCapReg(0) := b.rs1 }
        when(wrSel(j) && isW1 && addr0 === 0x73.U) { qCapReg(1) := b.rs1 }
        when(wrSel(j) && isW1 && addr0 === 0x79.U) { qPackTimeoutReg := b.rs1(7, 0) }
        when(wrSel(j) && isPollAddr(addr0) && !bad0) {
            when(addr0(0)) { pollTimeoutReg(addr0(2)) := b.rs1 }
                .otherwise { pollIntervalReg(addr0(2)) := b.rs1 }
        }
        when(wrSel(j) && isW2 && isPollAddr(addr1) && !bad1) {
            when(addr1(0)) { pollTimeoutReg(addr1(2)) := b.rs2 }
                .otherwise { pollIntervalReg(addr1(2)) := b.rs2 }
        }
    }
    io.qBase := qBaseReg
    io.qCap := qCapReg
    io.qPackTimeout := qPackTimeoutReg
    io.pollInterval := pollIntervalReg
    io.pollTimeout := pollTimeoutReg
    io.faultClear := clear.asUInt.orR
    io.loopAbort(0) := (0 until lanes).map(j => abortWr(j) && cand(j).bits.rs1(0)).reduce(_ || _)
    io.loopAbort(1) := (0 until lanes).map(j => abortWr(j) && cand(j).bits.rs1(1)).reduce(_ || _)

    private val sel = VecInit((0 until lanes).map(j => alone && j.U(cntW.W) === firstOtherIdx))
    private val inst = pick(sel, j => cand(j).bits.inst, 0.U(32.W))
    private val rs1 = pick(sel, j => cand(j).bits.rs1, 0.U(cfg.xlen.W))
    private val cmd = inst(29, 26)
    private val isQrd = inst(14, 12) === 2.U
    private val isCtrl = inst(14, 12) === 3.U
    private val isSignalEvent = isCtrl && cmd === 4.U
    private val isSignalTimeline = isCtrl && cmd === 3.U
    private val isTrace = isCtrl && cmd === 5.U
    private val isFlush = isCtrl && cmd === 10.U
    private val supported = isQrd || isSignalEvent || isSignalTimeline || isTrace || isFlush
    private val exec = alone && supported && !io.flushing

    assert(!alone || supported,
        "QueenSchedCtrl: unsupported QCTRL cmd reached the SCHED execution point")

    io.sw.valid := exec && (isSignalEvent || isSignalTimeline)
    io.sw.isTimeline := isSignalTimeline
    io.sw.index := inst(11, 7)
    io.sw.clr := isSignalEvent && !inst(25)
    // 自增/赋值取决于 rs1 的寄存器索引是否为 x0，不是读回值。
    io.sw.assign := isSignalTimeline && inst(19, 15) =/= 0.U
    io.sw.data := rs1

    io.trace.valid := exec && isTrace
    io.trace.bits.swTag := rs1
    io.trace.bits.hwTag := 0.U(cfg.xlen.W)
    io.flushTrig := recover.asUInt.orR || (exec && isFlush)

    private val rdAddr = inst(29, 20)
    private val isEvent = rdAddr >= 0x40.U && rdAddr <= 0x5f.U
    private val isTimeline = rdAddr >= 0x60.U && rdAddr <= 0x67.U
    private val isFault = rdAddr >= 0x68.U && rdAddr <= 0x6b.U
    private val isQBase = rdAddr === 0x70.U || rdAddr === 0x71.U
    private val isQCap = rdAddr === 0x72.U || rdAddr === 0x73.U
    private val isQWptr = rdAddr === 0x74.U || rdAddr === 0x75.U
    private val isQRptr = rdAddr === 0x76.U || rdAddr === 0x77.U
    private val isQOstate = rdAddr === 0x78.U
    private val isQPackTimeout = rdAddr === 0x79.U
    private val isPoll = isPollAddr(rdAddr)
    private val isLoopState = rdAddr === 0x7a.U
    private val isLoopLeft = rdAddr === 0x7b.U || rdAddr === 0x7c.U
    // 0x70 起每对寄存器的低位选队列：0 = GEMM、1 = DMA；poll 的队列选择落在 bit2。
    private val qSel = rdAddr(0)
    private val pollField = Mux(rdAddr(0), pollTimeoutReg(rdAddr(2)), pollIntervalReg(rdAddr(2)))
    // 0x7B 是 GEMM、0x7C 是 DMA，与 0x70 起的「低位选队列」相反。
    private val loopField = Mux(isLoopState, io.loopState, io.loopLeft(!rdAddr(0)))
    private val qField = Mux(isQPackTimeout, qPackTimeoutReg.pad(32),
        Mux(isQBase, qBaseReg(qSel),
            Mux(isQCap, qCapReg(qSel).pad(32),
                Mux(isQWptr, io.qWptr(qSel).pad(32),
                    Mux(isQRptr, io.qRptr(qSel).pad(32), io.qState(qSel).pad(32))))))
    private val faultField = VecInit(Seq(
        Cat(0.U(32.W), io.faultValid)(31, 0),
        Cat(0.U(32.W), io.faultKind)(31, 0),
        Cat(0.U(32.W), io.faultEndpoint)(31, 0),
        Cat(0.U(32.W), io.faultCode)(31, 0)))(rdAddr(1, 0))
    private val rdLegal = isEvent || isTimeline || isFault || isPoll ||
        isQBase || isQCap || isQWptr || isQRptr || isQOstate || isQPackTimeout ||
        isLoopState || isLoopLeft
    io.resp.valid := exec && isQrd
    io.resp.bits.err := !rdLegal
    io.resp.bits.data := Mux(!rdLegal, 0.U(32.W),
        Mux(isEvent, io.events(rdAddr(4, 0)),
            Mux(isTimeline, io.timelines(rdAddr(2, 0)),
                Mux(isFault, faultField,
                    Mux(isPoll, pollField,
                        Mux(isLoopState || isLoopLeft, loopField, qField))))))

    private val aloneDone = Mux(isQrd, io.resp.fire, exec)
    private val advance = inRange && (!alone || aloneDone)
    when(advance) { base := base + beatLen }
    when(done && !io.in.fire) { active := false.B }
    when(io.in.fire && !io.flushing) {
        pkt := io.in.bits
        base := 0.U
        active := true.B
    }
    // flush 期间整包丢弃：ready 仍为 1 让 SCHED 暂存排空。
    when(io.flushing) {
        active := false.B
        base := 0.U
    }
}
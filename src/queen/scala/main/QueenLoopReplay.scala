import chisel3._
import chisel3.util._

/** 循环控制器：本队列命令流里 `0x300..0x3FF` 的唯一归属者。
  *
  * 拦截本队列命令流里的窗口 QWR1/QRD：落在 `0x300+0x40*queue` 的 64 字节循环块内就地生效或应答，
  * 另一条队列的块与 `0x380..0x3FF` 保留段写报 `io.wrErr`、读由本级回 `err`，都不转发给设备。
  * 循环块里的配置寄存器不随 flush 复位，flush 只清执行态。
  *
  * `LOOP_START` 之后进入执行态：每轮先按 `LOOP_ADDR[k]` 读回设备寄存器，累加 `LOOP_STEP[k]` 后写回，
  * 最后按寄存器顺序注入 `LOOP_NRAW` 条原始命令，重复 `LOOP_ITER` 轮。
  *
  * 响应归属按时间分界：执行态（含排空）期间到达的设备读应答属于循环，走 `io.syncResp`；其余时间属于
  * 指令流，走 `io.resp`。`LOOP_START` 必须等本队列设备侧在途读清空才生效，一轮读全部返回才退回指令流，
  * 因此两段响应不会混序。
  */
class QueenLoopReplay(val cfg: QueenConfig, val queue: Int) extends Module {
    require(queue == 0 || queue == 1, "QueenLoopReplay: queue 只能是 0(GEMM) 或 1(DMA)")

    val io = IO(new Bundle {
        val in = Flipped(Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg)))))
        val out = Decoupled(Vec(cfg.instructionLanes, Valid(new QueenDsaCommand(cfg))))
        val syncResp = Flipped(Decoupled(new QueenDsaRegResp))
        val resp = Decoupled(new QueenDsaRegResp)
        val devPending = Input(Bool())
        val abort = Input(Bool())
        val wrErr = Output(Bool())
        val loopErr = Output(Bool())
        val loopErrCode = Output(UInt(3.W))
        val active = Output(Bool())
        val state = Output(UInt(32.W))
        val iterLeft = Output(UInt(32.W))
        val flushing = Input(Bool())
        val idle = Output(Bool())
    })

    private val lanes = cfg.instructionLanes
    private val K = cfg.loopParticipants
    private val RAW = 4
    private val cntW = log2Ceil(lanes + 1)
    private val kW = math.max(1, log2Ceil(K))
    private val kIdxW = log2Ceil(K + lanes + 1)
    private val rdCntW = log2Ceil(K + 1)

    private val PH_RD = 0.U(2.W)
    private val PH_WR = 1.U(2.W)
    private val PH_RAW = 2.U(2.W)

    private def atK(i: UInt): UInt = if (K == 1) 0.U else i(kW - 1, 0)

    // ---- 配置寄存器：不随 flush 复位 ----
    private val iterReg = RegInit(0.U(32.W))
    private val iterValid = RegInit(false.B)
    private val nStep = RegInit(0.U(32.W))
    private val nRaw = RegInit(0.U(32.W))
    private val addrReg = Reg(Vec(K, UInt(10.W)))
    private val stepReg = Reg(Vec(K, UInt(32.W)))
    private val enReg = RegInit(VecInit(Seq.fill(K)(false.B)))
    private val rawInst = Reg(Vec(RAW, UInt(32.W)))
    private val rawRs1 = Reg(Vec(RAW, UInt(cfg.xlen.W)))
    private val rawRs2 = Reg(Vec(RAW, UInt(cfg.xlen.W)))
    private val rawEn = RegInit(VecInit(Seq.fill(RAW)(false.B)))

    // ---- 执行态 ----
    private val busy = RegInit(false.B)
    private val pkt = Reg(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
    private val base = RegInit(0.U(cntW.W))
    private val run = RegInit(false.B)
    private val draining = RegInit(false.B)
    private val phase = RegInit(PH_RD)
    private val idx = RegInit(0.U(kIdxW.W))
    private val rawIdx = RegInit(0.U(3.W))
    private val rdOut = RegInit(0.U(rdCntW.W))
    private val rdRespCnt = RegInit(0.U(rdCntW.W))
    private val iterLeft = RegInit(0.U(32.W))
    private val aborted = RegInit(false.B)
    private val acc = Reg(Vec(K, UInt(32.W)))

    private val loopActive = run || draining
    io.active := loopActive
    io.iterLeft := iterLeft

    private val done = busy && base >= lanes.U
    io.in.ready := !loopActive && (!busy || done)

    private val inRange = busy && base < lanes.U
    private def at(i: UInt): Valid[QueenDsaCommand] =
        if (lanes == 1) pkt(0) else pkt(i(log2Ceil(lanes) - 1, 0))

    private val cand = Wire(Vec(lanes, Valid(new QueenDsaCommand(cfg))))
    private val candWin = Wire(Vec(lanes, Bool()))
    for (j <- 0 until lanes) {
        val i = base +& j.U
        val slot = at(i)
        val funct3 = slot.bits.inst(14, 12)
        val addr = slot.bits.inst(29, 20)
        cand(j).valid := inRange && i < lanes.U && slot.valid
        cand(j).bits := slot.bits
        candWin(j) := cand(j).valid && (funct3 === 1.U || funct3 === 2.U) && addr >= 0x300.U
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

    private val hasWin = candWin.asUInt.orR
    private val firstValidIdx = firstIdx(VecInit(cand.map(_.valid)))
    private val firstWinIdx = firstIdx(candWin)
    // 首条有效 lane 就是窗口命令时独占一拍消费，否则把排在它之前的切片转发下去。
    private val alone = hasWin && firstValidIdx === firstWinIdx
    private val room = lanes.U(cntW.W) - base
    private val fwdLen = Mux(hasWin, firstWinIdx, room)
    private val beatLen = Mux(alone, firstWinIdx + 1.U, fwdLen)
    private val fwd = VecInit((0 until lanes).map(j =>
        !alone && cand(j).valid && j.U(cntW.W) < fwdLen))

    private val sel = VecInit((0 until lanes).map(j => alone && j.U(cntW.W) === firstWinIdx))
    private val inst = pick(sel, j => cand(j).bits.inst, 0.U(32.W))
    private val rs1 = pick(sel, j => cand(j).bits.rs1, 0.U(cfg.xlen.W))
    private val funct3 = inst(14, 12)
    private val addr = inst(29, 20)
    private val isQwr1 = funct3 === 1.U
    private val isQrd = funct3 === 2.U
    private val ownBlock = addr(9, 6) === (0xC + queue).U(4.W)
    private val off = addr(5, 0)
    private val exec = alone && !io.flushing
    private val winWr = exec && isQwr1
    private val winRd = exec && isQrd

    // ---- 循环块偏移译码 ----
    private val isIter = off === 0x00.U
    private val isStart = off === 0x01.U
    private val isNStep = off === 0x02.U
    private val isNRaw = off === 0x03.U
    private val isLeft = off === 0x04.U
    private val stepOff = off - 0x08.U
    private val isStepArea = off >= 0x08.U && off < (0x08 + 2 * K).U
    private val isAddrSlot = isStepArea && !off(0)
    private val isStepSlot = isStepArea && off(0)
    private val stepK = stepOff(5, 1)
    private val isRawArea = off >= 0x28.U && off <= 0x33.U
    private val rawSub = off - 0x28.U
    private val rawMapJ = VecInit((0 until 12).map(i => (i / 3).U(2.W)))
    private val rawMapSub = VecInit((0 until 12).map(i => (i % 3).U(2.W)))
    private val rawJ = rawMapJ(rawSub(3, 0))
    private val rawSubIdx = rawMapSub(rawSub(3, 0))

    // 原始槽只允许 QCTRL：funct3 固定 3'b011，cmd 排除 FLUSH 与保留值，endpoint 必须是本队列。
    private def rawLegal(v: UInt): Bool = {
        val c = v(29, 26)
        val cmdOk = c === 0.U || c === 1.U || c === 2.U || c === 3.U || c === 4.U ||
            c === 5.U || c === 6.U || c === 8.U || c === 9.U
        v(14, 12) === 3.U && cmdOk && v(31, 30) === queue.U && (c === 4.U || !v(25))
    }

    private val errValid = WireDefault(false.B)
    private val errCode = WireDefault(0.U(3.W))

    // ---- 窗口写 ----
    io.wrErr := winWr && !ownBlock
    when(winWr && ownBlock) {
        when(isIter) {
            when(rs1 === 0.U) { errValid := true.B; errCode := 0.U }
                .otherwise { iterReg := rs1; iterValid := true.B }
        }.elsewhen(isNStep) { nStep := rs1 }
            .elsewhen(isNRaw) { nRaw := rs1 }
            .elsewhen(isAddrSlot) {
                when(rs1 >= 0x300.U) { errValid := true.B; errCode := 1.U }
                    .otherwise { addrReg(atK(stepK)) := rs1(9, 0); enReg(atK(stepK)) := true.B }
            }.elsewhen(isStepSlot) { stepReg(atK(stepK)) := rs1 }
            .elsewhen(isRawArea) {
                when(rawSubIdx === 0.U) {
                    when(!rawLegal(rs1)) { errValid := true.B; errCode := 4.U }
                        .otherwise { rawInst(rawJ) := rs1; rawEn(rawJ) := true.B }
                }.elsewhen(rawSubIdx === 1.U) { rawRs1(rawJ) := rs1 }
                    .otherwise { rawRs2(rawJ) := rs1 }
            }.elsewhen(!isStart) { errValid := true.B; errCode := 2.U }
    }

    // ---- 窗口读：本地应答，等设备侧在途读清空后才放行，保住 QRD 的请求序 ----
    private val rdData = WireDefault(0.U(32.W))
    private val rdOk = WireDefault(false.B)
    when(ownBlock) {
        when(isIter) { rdData := iterReg; rdOk := true.B }
            .elsewhen(isNStep) { rdData := nStep; rdOk := true.B }
            .elsewhen(isNRaw) { rdData := nRaw; rdOk := true.B }
            .elsewhen(isLeft) { rdData := iterLeft; rdOk := true.B }
            .elsewhen(isAddrSlot) { rdData := addrReg(atK(stepK)).pad(32); rdOk := true.B }
            .elsewhen(isStepSlot) { rdData := stepReg(atK(stepK)); rdOk := true.B }
            .elsewhen(isRawArea) {
                rdOk := true.B
                when(rawSubIdx === 0.U) { rdData := rawInst(rawJ) }
                    .elsewhen(rawSubIdx === 1.U) { rdData := rawRs1(rawJ) }
                    .otherwise { rdData := rawRs2(rawJ) }
            }
    }
    io.resp.valid := winRd && !io.devPending
    io.resp.bits.err := !rdOk
    io.resp.bits.data := Mux(rdOk, rdData, 0.U(32.W))

    // ---- LOOP_START 校验与生效 ----
    private val startCmd = winWr && ownBlock && isStart
    private val stepEnOk = VecInit((0 until K).map(k => !(k.U < nStep) || enReg(k))).asUInt.andR
    private val rawEnOk = VecInit((0 until RAW).map(j => !(j.U < nRaw) || rawEn(j))).asUInt.andR
    private val startOk = WireDefault(false.B)
    private val startCode = WireDefault(0.U(3.W))
    when(!iterValid) { startCode := 0.U }
        .elsewhen(nStep > K.U || nRaw > RAW.U || !stepEnOk || !rawEnOk ||
            (nStep === 0.U && nRaw === 0.U)) { startCode := 3.U }
        .otherwise { startOk := true.B }
    when(startCmd && !startOk) { errValid := true.B; errCode := startCode }
    when(startCmd && startOk && !io.devPending) {
        run := true.B
        aborted := false.B
        iterLeft := iterReg
        phase := PH_RD
        idx := 0.U
        rawIdx := 0.U
        rdRespCnt := 0.U
    }

    // ---- 执行态：三相合成命令 ----
    private val rem = nStep - idx
    private val groupLen = Mux(rem >= lanes.U, lanes.U(cntW.W), rem(cntW - 1, 0))
    private val runValid = Wire(Vec(lanes, Bool()))
    private val runBits = Wire(Vec(lanes, new QueenDsaCommand(cfg)))
    for (j <- 0 until lanes) {
        val k = idx +& j.U
        val inGrp = k < nStep
        val kk = atK(k)
        val qrdInst = Cat(queue.U(2.W), addrReg(kk), 0.U(5.W), 2.U(3.W), 0.U(5.W), 0x0b.U(7.W))
        val qwrInst = Cat(queue.U(2.W), addrReg(kk), 0.U(5.W), 1.U(3.W), 0.U(5.W), 0x0b.U(7.W))
        val useRaw = phase === PH_RAW
        val rj = rawIdx(1, 0)
        runValid(j) := Mux(useRaw, j.U === 0.U && rawIdx < nRaw,
            inGrp && (phase === PH_RD || phase === PH_WR))
        runBits(j).inst := Mux(useRaw, rawInst(rj), Mux(phase === PH_RD, qrdInst, qwrInst))
        runBits(j).rs1 := Mux(useRaw, rawRs1(rj),
            Mux(phase === PH_WR, acc(kk) + stepReg(kk), 0.U(cfg.xlen.W)))
        runBits(j).rs2 := Mux(useRaw, rawRs2(rj), 0.U(cfg.xlen.W))
    }
    for (j <- 0 until lanes) {
        io.out.bits(j).valid := Mux(run, runValid(j), fwd(j))
        io.out.bits(j).bits := Mux(run, runBits(j),
            Mux(fwd(j), cand(j).bits, 0.U.asTypeOf(new QueenDsaCommand(cfg))))
    }
    io.out.valid := Mux(run, runValid.asUInt.orR, !draining && fwd.asUInt.orR) && !io.flushing

    private val emitReads = run && phase === PH_RD && io.out.fire
    when(run && io.out.fire) {
        when(phase === PH_RAW) { rawIdx := rawIdx + 1.U }
            .otherwise { idx := idx + groupLen }
    }
    when(run) {
        when(phase === PH_RD) {
            when(idx >= nStep && rdOut === 0.U) { phase := PH_WR; idx := 0.U }
        }.elsewhen(phase === PH_WR) {
            when(idx >= nStep) { phase := PH_RAW; rawIdx := 0.U }
        }.otherwise {
            when(rawIdx >= nRaw) {
                when(iterLeft <= 1.U) { run := false.B; iterLeft := 0.U }
                    .otherwise { iterLeft := iterLeft - 1.U; phase := PH_RD; idx := 0.U; rdRespCnt := 0.U }
            }
        }
    }

    // ---- 读回应答：执行态期间的设备应答归循环 ----
    io.syncResp.ready := loopActive
    private val respFire = io.syncResp.fire
    when(respFire) {
        acc(atK(rdRespCnt)) := io.syncResp.bits.data
        rdRespCnt := rdRespCnt + 1.U
    }
    rdOut := (rdOut +& Mux(emitReads, groupLen, 0.U) - respFire.asUInt)(rdCntW - 1, 0)

    // abort 不能收回已下发的设备读：先停注入，再等在途读排空才把响应归属还给指令流。
    private val abortTrig = run && (io.abort || (respFire && io.syncResp.bits.err))
    when(respFire && io.syncResp.bits.err && run) { errValid := true.B; errCode := 6.U }
    when(draining && rdOut === 0.U) { draining := false.B }
    when(abortTrig) {
        run := false.B
        draining := true.B
        aborted := true.B
        phase := PH_RD
        idx := 0.U
        rawIdx := 0.U
        rdRespCnt := 0.U
        iterLeft := 0.U
    }

    // ---- 指令流推进 ----
    private val aloneDone = Mux(isQrd, io.resp.fire,
        Mux(startCmd, Mux(startOk, !io.devPending, true.B), true.B))
    private val advance = !loopActive && inRange && Mux(alone, aloneDone,
        io.out.fire || !io.out.valid)
    when(advance) { base := base + beatLen }
    when(!loopActive && done && !io.in.fire) { busy := false.B }
    when(io.in.fire && !io.flushing) {
        pkt := io.in.bits
        base := 0.U
        busy := true.B
    }

    // flush 只清执行态；循环块配置留给软件重新 LOOP_START。
    when(io.flushing) {
        busy := false.B
        base := 0.U
        run := false.B
        draining := false.B
        aborted := false.B
        phase := PH_RD
        idx := 0.U
        rawIdx := 0.U
        rdOut := 0.U
        rdRespCnt := 0.U
        iterLeft := 0.U
        acc.foreach(_ := 0.U)
    }

    private val rdInflight = run && phase === PH_RD && rdOut =/= 0.U
    private val stateBits = WireDefault(VecInit(Seq.fill(6)(false.B)))
    stateBits(queue) := loopActive
    stateBits(queue + 2) := aborted
    stateBits(queue + 4) := rdInflight
    io.state := Cat(0.U(26.W), stateBits.asUInt)
    io.loopErr := errValid
    io.loopErrCode := errCode
    io.idle := !busy && !loopActive
}

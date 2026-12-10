import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.util.Random

class QueenEndpointSyncSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val Gemm = 0
    private val Dma = 1

    private case class Cmd(inst: BigInt, rs1: BigInt = 0, rs2: BigInt = 0, pc: BigInt = 0) {
        def funct3: Int = ((inst >> 12) & 7).toInt
        def cmd: Int = ((inst >> 26) & 15).toInt
        def aux: Int = ((inst >> 7) & 31).toInt
        def memOp: Int = ((inst >> 7) & 3).toInt
        def rs1Idx: Int = ((inst >> 15) & 31).toInt
        def set: Boolean = ((inst >> 25) & 1) == 1
        def addr: Int = ((inst >> 20) & 1023).toInt
        def regBase: Int = ((((inst >> 11) & 1) << 5) | ((inst >> 25) & 31)).toInt
        // 本级消费的同步命令与 Queen 内部寄存器窗口访问。
        def isSync: Boolean =
            (funct3 == 3 && Set(3, 4, 6, 8).contains(cmd)) ||
                ((funct3 == 1 || funct3 == 2) && addr >= 0x300)
    }

    private def ep(e: Int) = BigInt(e) << 30

    private def qwr1(e: Int, addr: Int, data: BigInt, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(addr) << 20) | (BigInt(1) << 15) | (BigInt(1) << 12) | 0x0b,
            data, 0, pc)

    private def qwr2(e: Int, base: Int, d0: BigInt, d1: BigInt, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(base & 31) << 25) | (BigInt(2) << 20) |
            (BigInt(1) << 15) | (BigInt((base >> 5) & 1) << 11) | 0x0b, d0, d1, pc)

    private def qrd(e: Int, addr: Int, rd: Int = 1, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(addr) << 20) | (BigInt(2) << 12) | (BigInt(rd) << 7) | 0x0b,
            0, 0, pc)

    private def run(e: Int, sw: BigInt = 0, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(9) << 26) | (BigInt(1) << 15) | (BigInt(3) << 12) | 0x0b, 0, sw, pc)

    private def fence(e: Int, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(0) << 26) | (BigInt(3) << 12) | 0x0b, 0, 0, pc)

    private def signalEvent(e: Int, group: Int, mask: BigInt, set: Boolean = true, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(4) << 26) | (BigInt(if (set) 1 else 0) << 25) | (BigInt(1) << 15) |
            (BigInt(group) << 7) | (BigInt(3) << 12) | 0x0b, mask, 0, pc)

    private def signalTimeline(e: Int, id: Int, value: BigInt, inc: Boolean = false,
                               pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(3) << 26) | (BigInt(if (inc) 0 else 1) << 15) |
            (BigInt(id) << 7) | (BigInt(3) << 12) | 0x0b, value, 0, pc)

    private def pollEq(e: Int, addr: BigInt, exp: BigInt = 0, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(6) << 26) | (BigInt(1) << 15) | (BigInt(3) << 12) | 0x0b,
            addr, exp, pc)

    private def atomicRmw(e: Int, op: Int, addr: BigInt, operand: BigInt, pc: BigInt = 0) =
        Cmd(ep(e) | (BigInt(8) << 26) | (BigInt(op) << 7) | (BigInt(1) << 15) |
            (BigInt(3) << 12) | 0x0b, addr, operand, pc)

    private case class Sw(isTimeline: Boolean, index: Int, clr: Boolean, assign: Boolean,
                          data: BigInt)

    private class Driver(dut: QueenEndpointSync, cfg: QueenConfig, q: Int) {
        private val lanes = cfg.instructionLanes
        private var active = false
        private var pkt = Vector.fill[Option[Cmd]](lanes)(None)
        private var base = 0
        var writes = Vector.empty[Sw]
        var consumed = Vector.empty[Cmd]
        var forwarded = Vector.empty[Vector[Cmd]]
        var retired = Vector.empty[Cmd]
        var resps = Vector.empty[(BigInt, Boolean)]
        var wrErrs = 0
        var addrErrs = 0
        var timeouts = 0
        var memReqs = Vector.empty[(Int, BigInt, BigInt)]
        var pollInterval = BigInt(8)
        var pollTimeoutReg = BigInt(0)
        var outReady = true
        var memReqReady = true
        var memInflight = 0
        var rdDataNext = Option.empty[BigInt]
        var devRespNext = Option.empty[(BigInt, Boolean)]
        var flushing = false
        private var devPending = 0
        private var pollBusy = false
        private var pollWait = false
        private var pollTimer = BigInt(0)
        private var pollAddr = BigInt(0)
        private var pollExp = BigInt(0)
        private var timeoutCnt = BigInt(0)

        dut.io.in.valid.poke(false.B)
        dut.io.in.bits.foreach { l =>
            l.valid.poke(false.B); l.bits.inst.poke(0.U)
            l.bits.rs1.poke(0.U); l.bits.rs2.poke(0.U)
        }
        dut.io.out.ready.poke(true.B)
        dut.io.resp.ready.poke(true.B)
        dut.io.devResp.valid.poke(false.B)
        dut.io.devResp.bits.data.poke(0.U)
        dut.io.devResp.bits.err.poke(false.B)
        dut.io.memReq.ready.poke(true.B)
        dut.io.rdData.valid.poke(false.B)
        dut.io.rdData.bits.poke(0.U)
        dut.io.memUsed.poke(0.U)
        dut.io.flushing.poke(false.B)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def offer(commands: (Int, Cmd)*): Vector[Option[Cmd]] =
            commands.foldLeft(Vector.fill[Option[Cmd]](lanes)(None)) {
                case (v, (i, c)) => v.updated(i, Some(c))
            }

        private def localRead(addr: Int): (BigInt, Boolean) = {
            val own = ((addr >> 4) & 0xf) == q
            if (own && (addr & 0xf) == 0) (pollInterval, false)
            else if (own && (addr & 0xf) == 1) (pollTimeoutReg, false)
            else (BigInt(0), true)
        }

        def pollWaiting: Boolean = pollBusy && pollWait
        def pollExpected: BigInt = pollExp
        def devOutstanding: Int = devPending

        private var cycleNo = 0

        def cycle(offered: Option[Vector[Option[Cmd]]] = None): Boolean = {
            cycleNo += 1
            dut.io.in.valid.poke((offered.nonEmpty && !flushing).B)
            for (i <- 0 until lanes) {
                val l = dut.io.in.bits(i)
                val c = offered.flatMap(_(i))
                l.valid.poke(c.nonEmpty.B)
                l.bits.inst.poke(c.map(_.inst).getOrElse(BigInt(0)).U)
                l.bits.rs1.poke(c.map(_.rs1).getOrElse(BigInt(0)).U)
                l.bits.rs2.poke(c.map(_.rs2).getOrElse(BigInt(0)).U)
            }
            dut.io.out.ready.poke(outReady.B)
            dut.io.memReq.ready.poke(memReqReady.B)
            dut.io.memUsed.poke(memInflight.U)
            dut.io.rdData.valid.poke(rdDataNext.nonEmpty.B)
            dut.io.rdData.bits.poke(rdDataNext.getOrElse(BigInt(0)).U)
            dut.io.devResp.valid.poke(devRespNext.nonEmpty.B)
            devRespNext.foreach { case (d, e) =>
                dut.io.devResp.bits.data.poke(d.U)
                dut.io.devResp.bits.err.poke(e.B)
            }
            dut.io.flushing.poke(flushing.B)

            val done = active && base >= lanes
            val inReady = !active || done
            dut.io.in.ready.expect(inReady.B)
            dut.io.idle.expect((!active).B)
            val inFire = offered.nonEmpty && inReady && !flushing

            val inRange = active && base < lanes
            val cand = Vector.tabulate(lanes) { j =>
                if (inRange && base + j < lanes) pkt(base + j) else None
            }
            val candSync = cand.map(c => c.nonEmpty && c.get.isSync)
            val hasSync = candSync.exists(identity)
            val firstValidIdx = cand.indexWhere(_.nonEmpty)
            val firstSyncIdx = candSync.indexWhere(identity)
            val alone = hasSync && firstValidIdx == firstSyncIdx
            val room = lanes - base
            val fwdLen = if (hasSync) firstSyncIdx else room
            val beatLen = if (alone) firstSyncIdx + 1 else fwdLen
            val fwd = Vector.tabulate(lanes)(j => !alone && cand(j).nonEmpty && j < fwdLen)
            val outValid = fwd.exists(identity) && !flushing
            dut.io.out.valid.expect(outValid.B)
            for (j <- 0 until lanes) {
                val exp = if (fwd(j)) cand(j) else None
                withClue(s"cycle=$cycleNo lane=$j out ") {
                    dut.io.out.bits(j).valid.expect(exp.nonEmpty.B)
                    if (exp.nonEmpty) {
                        dut.io.out.bits(j).bits.inst.expect(exp.get.inst.U)
                        dut.io.out.bits(j).bits.rs1.expect(exp.get.rs1.U)
                        dut.io.out.bits(j).bits.rs2.expect(exp.get.rs2.U)
                    }
                }
            }
            val outFire = outValid && outReady
            val fwdQrd = fwd.zip(cand).count { case (f, c) => f && c.exists(_.funct3 == 2) }

            val head = if (alone) Some(cand(firstSyncIdx).get) else None
            val isQrd = head.exists(_.funct3 == 2)
            val isQwr1 = head.exists(_.funct3 == 1)
            val isSignalEvent = head.exists(c => c.funct3 == 3 && c.cmd == 4)
            val isSignalTimeline = head.exists(c => c.funct3 == 3 && c.cmd == 3)
            val isPoll = head.exists(c => c.funct3 == 3 && c.cmd == 6)
            val isAtomic = head.exists(c => c.funct3 == 3 && c.cmd == 8)
            val exec = alone && !flushing

            val expSw = exec && (isSignalEvent || isSignalTimeline)
            dut.io.sw.valid.expect(expSw.B)
            head.foreach { c =>
                if (expSw) {
                    val exp = Sw(c.cmd == 3, c.aux, c.cmd == 4 && !c.set,
                        c.cmd == 3 && c.rs1Idx != 0, c.rs1)
                    val act = Sw(dut.io.sw.isTimeline.peek().litToBoolean,
                        dut.io.sw.index.peek().litValue.toInt,
                        dut.io.sw.clr.peek().litToBoolean,
                        dut.io.sw.assign.peek().litToBoolean,
                        dut.io.sw.data.peek().litValue)
                    withClue(s"cycle=$cycleNo sw ") { act shouldBe exp }
                    writes = writes :+ exp
                }
            }

            val winWr = exec && isQwr1
            val own = head.exists(c => ((c.addr >> 4) & 0xf) == q)
            val isIntervalAddr = head.exists(c => own && (c.addr & 0xf) == 0)
            val isTimeoutAddr = head.exists(c => own && (c.addr & 0xf) == 1)
            val wrOk = isTimeoutAddr || (isIntervalAddr && head.exists(_.rs1 != 0))
            dut.io.wrErr.expect((winWr && !wrOk).B)
            if (winWr && !wrOk) wrErrs += 1
            if (winWr && isIntervalAddr && head.exists(_.rs1 != 0)) pollInterval = head.get.rs1
            if (winWr && isTimeoutAddr) pollTimeoutReg = head.get.rs1

            val localReady = exec && isQrd && devPending == 0
            val devRespValid = devRespNext.nonEmpty && devPending != 0 && !flushing
            dut.io.resp.valid.expect((localReady || devRespValid).B)
            val expResp =
                if (localReady) Some(localRead(head.get.addr))
                else if (devRespValid) devRespNext
                else None
            expResp.foreach { case (d, e) =>
                withClue(s"cycle=$cycleNo resp ") {
                    dut.io.resp.bits.data.expect(d.U)
                    dut.io.resp.bits.err.expect(e.B)
                }
                resps = resps :+ ((d, e))
            }

            val interval0 = pollInterval
            val tReg0 = pollTimeoutReg
            val pBusy0 = pollBusy
            val pWait0 = pollWait
            val pTimer0 = pollTimer
            val tCnt0 = timeoutCnt
            val timeoutEn = tReg0 != 0
            val pollTimeout = pBusy0 && timeoutEn && tCnt0 == 0
            val pollStart = exec && isPoll && !pBusy0
            val pollMisalign = pollStart && head.get.rs1 % 4 != 0
            val pollIssue = pBusy0 && !pWait0 && pTimer0 == 0 && !pollTimeout
            val pollMatch = pBusy0 && pWait0 && rdDataNext.contains(pollExp) && !pollTimeout
            val pollMiss = pBusy0 && pWait0 && rdDataNext.exists(_ != pollExp) && !pollTimeout
            val pollAbort = pollTimeout && (!pWait0 || rdDataNext.nonEmpty)
            val atomicStart = exec && isAtomic && !pBusy0
            val atomicMisalign = atomicStart && head.get.rs1 % 4 != 0
            val memRoom = memInflight < cfg.memInflightDepth
            val expMemValid = (pollIssue || (atomicStart && !atomicMisalign)) &&
                memRoom && !flushing
            val memFire = expMemValid && memReqReady
            val expOp = if (pollIssue) 0 else Vector(1, 2, 3, 4)(head.map(_.memOp).getOrElse(0))
            val expAddr = if (pollIssue) pollAddr else head.map(_.rs1).getOrElse(BigInt(0))
            val expOperand = if (pollIssue) BigInt(0) else head.map(_.rs2).getOrElse(BigInt(0))

            dut.io.memReq.valid.expect(expMemValid.B)
            if (expMemValid) {
                val act = (dut.io.memReq.bits.op.peek().litValue.toInt,
                    dut.io.memReq.bits.address.peek().litValue,
                    dut.io.memReq.bits.operand.peek().litValue)
                withClue(s"cycle=$cycleNo memReq ") { act shouldBe ((expOp, expAddr, expOperand)) }
            }
            val expAddrErr = pollMisalign || atomicMisalign
            dut.io.addrErr.expect(expAddrErr.B)
            if (expAddrErr) addrErrs += 1
            dut.io.timeout.expect((pollAbort && !flushing).B)
            if (pollAbort && !flushing) timeouts += 1

            val aloneDone =
                if (isPoll) pollMatch || pollMisalign || pollAbort
                else if (isAtomic) atomicMisalign || memFire
                else if (isQrd) localReady
                else exec
            val advance = inRange && (if (alone) aloneDone
                else !pBusy0 && (outFire || !outValid))
            if (advance && alone) consumed = consumed :+ head.get
            if (advance && alone) retired = retired :+ head.get
            if (outFire) {
                val beat = cand.zipWithIndex.filter { case (_, j) => fwd(j) }.map(_._1.get)
                forwarded = forwarded :+ beat
                retired = retired ++ beat
            }

            if (pollStart && !pollMisalign) {
                pollBusy = true; pollWait = false; pollTimer = BigInt(0)
                pollAddr = head.get.rs1; pollExp = head.get.rs2
                timeoutCnt = tReg0
            }
            if (pollIssue && memFire) pollWait = true
            if (pollMatch) { pollBusy = false; pollWait = false }
            if (pollMiss) { pollWait = false; pollTimer = interval0 }
            if (pollAbort) { pollBusy = false; pollWait = false }
            if (pBusy0 && !pWait0 && pTimer0 != 0) pollTimer = pTimer0 - 1
            if (pBusy0 && timeoutEn && tCnt0 != 0) timeoutCnt = tCnt0 - 1
            if (memFire) {
                memInflight += 1
                memReqs = memReqs :+ ((expOp, expAddr, expOperand))
            }
            if (rdDataNext.nonEmpty) memInflight = math.max(0, memInflight - 1)
            if (flushing) {
                pollBusy = false; pollWait = false; pollTimer = BigInt(0); timeoutCnt = BigInt(0)
                devPending = 0
            } else {
                devPending += (if (outFire) fwdQrd else 0)
                if (devRespValid) devPending -= 1
            }
            rdDataNext = None
            devRespNext = None

            if (advance) base += beatLen
            if (done && !inFire) active = false
            if (inFire) {
                pkt = offered.get
                base = 0
                active = true
            }
            if (flushing) { active = false; base = 0 }
            dut.clock.step()
            inFire
        }

        def drain(): Unit = {
            var cycles = 0
            while (active && cycles < 400) { cycle(); cycles += 1 }
            active shouldBe false
        }

        // 随机流量收尾：给在途 POLL_EQ 喂匹配值、给在途设备读喂应答、放宽在途表上限，保证一定收敛。
        def drainRandom(): Unit = {
            var cycles = 0
            while (active && cycles < 800) {
                memInflight = 0
                if (pollWaiting) rdDataNext = Some(pollExpected)
                if (devPending != 0) devRespNext = Some((BigInt(1), false))
                cycle()
                cycles += 1
            }
            active shouldBe false
        }
    }

    private def withQueue(q: Int)(body: Driver => Unit): Unit = {
        val cfg = QueenConfig()
        simulate(new QueenEndpointSync(cfg, q)) { dut => body(new Driver(dut, cfg, q)) }
    }

    behavior of "QueenEndpointSync"

    it should "forward a write slice and stop at the first sync command" in {
        withQueue(Gemm) { d =>
            val cmds = Vector(qwr1(Gemm, 0, 1, pc = 0), qwr1(Gemm, 1, 2, pc = 4),
                signalEvent(Gemm, 3, 0x4, pc = 8), qwr1(Gemm, 2, 3, pc = 12))
            d.cycle(Some(d.offer(cmds.zipWithIndex.map { case (c, i) => i -> c }: _*)))
            d.cycle()
            d.forwarded shouldBe Vector(cmds.take(2))
            d.writes shouldBe empty
            d.drain()
            d.writes shouldBe Vector(Sw(false, 3, false, false, BigInt(0x4)))
            d.forwarded shouldBe Vector(cmds.take(2), cmds.drop(3))
        }
    }

    it should "execute SIGNAL_EVENT and SIGNAL_TIMELINE in program order" in {
        withQueue(Dma) { d =>
            d.cycle(Some(d.offer(0 -> signalEvent(Dma, 5, 0x88),
                1 -> signalTimeline(Dma, 2, 0x1234, inc = true),
                2 -> signalTimeline(Dma, 3, 7))))
            d.drain()
            d.writes shouldBe Vector(Sw(false, 5, false, false, BigInt(0x88)),
                Sw(true, 2, false, false, BigInt(0x1234)),
                Sw(true, 3, false, true, BigInt(7)))
        }
    }

    it should "block the queue on POLL_EQ until the read value matches" in {
        withQueue(Gemm) { d =>
            d.cycle(Some(d.offer(0 -> pollEq(Gemm, 0x1000, 0x5a5a),
                1 -> qwr1(Gemm, 0, 0x11))))
            d.cycle()
            d.cycle()
            d.memReqs shouldBe Vector((0, BigInt(0x1000), BigInt(0)))
            d.rdDataNext = Some(BigInt(1))
            d.cycle()
            d.forwarded shouldBe empty
            // 复位间隔 8：失配后要等满 8 拍才重读。
            for (_ <- 0 until 8) d.cycle()
            d.memReqs.size shouldBe 1
            d.cycle()
            d.memReqs.size shouldBe 2
            d.rdDataNext = Some(BigInt(0x5a5a))
            d.cycle()
            d.drain()
            d.consumed shouldBe Vector(pollEq(Gemm, 0x1000, 0x5a5a))
            d.forwarded.flatten shouldBe Vector(qwr1(Gemm, 0, 0x11))
        }
    }

    it should "program POLL_INTERVAL and POLL_TIMEOUT through this queue's window" in {
        withQueue(Gemm) { d =>
            d.cycle(Some(d.offer(0 -> qwr1(Gemm, 0x300, 3), 1 -> qwr1(Gemm, 0x301, 20))))
            d.drain()
            d.pollInterval shouldBe BigInt(3)
            d.pollTimeoutReg shouldBe BigInt(20)
            d.wrErrs shouldBe 0
            d.forwarded shouldBe empty
            Vector(0x300, 0x301).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(Gemm, a))))
                d.drain()
            }
            d.resps shouldBe Vector((BigInt(3), false), (BigInt(20), false))
        }
    }

    it should "reject the other queue's window and reserved window addresses" in {
        withQueue(Gemm) { d =>
            d.cycle(Some(d.offer(0 -> qwr1(Gemm, 0x310, 5))))
            d.cycle()
            d.wrErrs shouldBe 1
            d.pollInterval shouldBe BigInt(8)
            d.drain()
            // 循环参数段与保留段在 Q-6 落地前一律拒绝，不转发给设备。
            Vector(0x310, 0x320, 0x3ff).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(Gemm, a))))
                d.drain()
            }
            d.resps shouldBe Vector.fill(3)((BigInt(0), true))
            d.forwarded shouldBe empty
        }
    }

    it should "answer a window read only after the device side has drained" in {
        withQueue(Dma) { d =>
            d.cycle(Some(d.offer(0 -> qwr1(Dma, 0x310, 6), 1 -> qrd(Dma, 0x10),
                2 -> qrd(Dma, 0x310))))
            d.cycle()   // 窗口写：POLL_INTERVAL <- 6
            d.cycle()   // 转发设备读 0x10，devPending <- 1
            // 设备读还没应答：窗口读必须等它，否则响应会超车。
            for (_ <- 0 until 4) d.cycle()
            d.resps shouldBe empty
            d.devRespNext = Some((BigInt(0x77), false))
            d.cycle()
            d.drain()
            d.resps shouldBe Vector((BigInt(0x77), false), (BigInt(6), false))
        }
    }

    it should "abort POLL_EQ on timeout but wait for the outstanding READ" in {
        withQueue(Gemm) { d =>
            d.cycle(Some(d.offer(0 -> qwr1(Gemm, 0x301, 4))))
            d.drain()
            d.cycle(Some(d.offer(0 -> pollEq(Gemm, 0x1000, 0x5a5a),
                1 -> signalEvent(Gemm, 1, 0x1))))
            d.cycle()
            d.cycle()
            d.memReqs.size shouldBe 1
            for (_ <- 0 until 3) d.cycle()
            d.timeouts shouldBe 0
            // 计数到 0 但 READ 还没回：不得放行，否则陈旧响应会配到下一条 POLL_EQ。
            d.cycle()
            d.timeouts shouldBe 0
            d.writes shouldBe empty
            d.rdDataNext = Some(BigInt(1))
            d.cycle()
            d.timeouts shouldBe 1
            d.drain()
            d.writes shouldBe Vector(Sw(false, 1, false, false, BigInt(1)))
        }
    }

    it should "abort immediately when the timeout expires with no READ outstanding" in {
        withQueue(Gemm) { d =>
            d.cycle(Some(d.offer(0 -> qwr1(Gemm, 0x301, 6))))
            d.drain()
            d.cycle(Some(d.offer(0 -> pollEq(Gemm, 0x1000, 0x5a5a))))
            d.cycle()
            d.cycle()
            d.rdDataNext = Some(BigInt(1))
            d.cycle()
            d.memReqs.size shouldBe 1
            for (_ <- 0 until 4) d.cycle()
            d.timeouts shouldBe 0
            d.cycle()
            d.timeouts shouldBe 1
            // 超时后不得再发 READ。
            d.memReqs.size shouldBe 1
            d.drain()
        }
    }

    it should "poll forever when POLL_TIMEOUT is zero" in {
        withQueue(Dma) { d =>
            d.cycle(Some(d.offer(0 -> pollEq(Dma, 0x1000, 0x5a5a))))
            d.cycle()
            d.cycle()
            for (_ <- 0 until 30) d.cycle()
            d.timeouts shouldBe 0
            d.memReqs.size shouldBe 1
            d.rdDataNext = Some(BigInt(0x5a5a))
            d.cycle()
            d.drain()
            d.consumed.size shouldBe 1
        }
    }

    it should "issue ATOMIC_RMW without blocking the queue" in {
        withQueue(Gemm) { d =>
            val cmds = Vector(atomicRmw(Gemm, 0, 0x2000, 1), atomicRmw(Gemm, 1, 0x2004, 2),
                atomicRmw(Gemm, 2, 0x2008, 4), atomicRmw(Gemm, 3, 0x200c, 8))
            d.cycle(Some(d.offer(cmds.zipWithIndex.map { case (c, i) => i -> c }: _*)))
            d.drain()
            d.memReqs shouldBe Vector((1, BigInt(0x2000), BigInt(1)),
                (2, BigInt(0x2004), BigInt(2)), (3, BigInt(0x2008), BigInt(4)),
                (4, BigInt(0x200c), BigInt(8)))
            d.memInflight shouldBe 4
            d.consumed shouldBe cmds
        }
    }

    it should "hold ATOMIC_RMW while the memory master has no room" in {
        withQueue(Gemm) { d =>
            d.memInflight = QueenConfig().memInflightDepth
            d.cycle(Some(d.offer(0 -> atomicRmw(Gemm, 0, 0x2000, 1))))
            for (_ <- 0 until 4) d.cycle()
            d.memReqs shouldBe empty
            d.memInflight = 0
            d.drain()
            d.memReqs.size shouldBe 1
        }
    }

    it should "flag an unaligned polling or atomic address without issuing a request" in {
        withQueue(Dma) { d =>
            d.cycle(Some(d.offer(0 -> pollEq(Dma, 0x1002, 1))))
            d.cycle()
            d.addrErrs shouldBe 1
            d.memReqs shouldBe empty
            d.drain()
            d.cycle(Some(d.offer(0 -> atomicRmw(Dma, 0, 0x2001, 1))))
            d.cycle()
            d.addrErrs shouldBe 2
            d.memReqs shouldBe empty
            d.drain()
        }
    }

    it should "hold a forwarded slice under downstream backpressure" in {
        withQueue(Gemm) { d =>
            d.outReady = false
            d.cycle(Some(d.offer(0 -> qwr1(Gemm, 0, 1), 1 -> run(Gemm, 5))))
            for (_ <- 0 until 4) d.cycle()
            d.forwarded shouldBe empty
            d.outReady = true
            d.drain()
            d.forwarded.flatten shouldBe Vector(qwr1(Gemm, 0, 1), run(Gemm, 5))
        }
    }

    it should "drop the packet and stop polling while flushing" in {
        withQueue(Gemm) { d =>
            d.cycle(Some(d.offer(0 -> pollEq(Gemm, 0x1000, 0x5a5a), 1 -> qwr1(Gemm, 0, 1))))
            d.cycle()
            d.cycle()
            d.memReqs.size shouldBe 1
            d.flushing = true
            d.cycle()
            d.forwarded shouldBe empty
            d.flushing = false
            d.cycle()
            d.drain()
            d.forwarded shouldBe empty
            d.consumed shouldBe empty
        }
    }

    it should "match an ordered software model under random packets" in {
        val cfg = QueenConfig()
        simulate(new QueenEndpointSync(cfg, Gemm)) { dut =>
            val d = new Driver(dut, cfg, Gemm)
            val rng = new Random(97531)
            var pending = Option.empty[Vector[Option[Cmd]]]
            var expected = Vector.empty[Cmd]
            for (_ <- 0 until 400) {
                if (pending.isEmpty && rng.nextInt(3) != 0) {
                    val p = Vector.tabulate(cfg.instructionLanes) { _ =>
                        if (rng.nextInt(4) == 0) None
                        else Some(rng.nextInt(10) match {
                            case 0 => signalEvent(Gemm, rng.nextInt(32), rng.nextInt(1 << 20),
                                rng.nextBoolean())
                            case 1 => signalTimeline(Gemm, rng.nextInt(8), rng.nextInt(1 << 20),
                                rng.nextBoolean())
                            case 2 => qwr1(Gemm, rng.nextInt(4), rng.nextInt(1 << 20))
                            case 3 => qwr1(Gemm, 0x300 + rng.nextInt(4), rng.nextInt(16))
                            case 4 => qrd(Gemm, 0x300 + rng.nextInt(4), rng.nextInt(32))
                            case 5 => qrd(Gemm, rng.nextInt(0x40), rng.nextInt(32))
                            case 6 => run(Gemm, rng.nextInt(1 << 20))
                            case 7 => pollEq(Gemm, 0x1000 + 4 * rng.nextInt(8),
                                BigInt(rng.nextInt(4)))
                            case 8 => atomicRmw(Gemm, rng.nextInt(4), 0x2000 + 4 * rng.nextInt(8),
                                BigInt(rng.nextInt(256)))
                            case _ => fence(Gemm)
                        })
                    }
                    if (p.exists(_.nonEmpty)) {
                        pending = Some(p)
                        expected = expected ++ p.flatten
                    }
                }
                if (rng.nextInt(4) == 0) d.devRespNext = Some((BigInt(rng.nextInt(1 << 20)),
                    rng.nextBoolean()))
                if (rng.nextInt(4) == 0) d.rdDataNext = Some(BigInt(rng.nextInt(4)))
                d.memInflight = 0
                if (d.cycle(pending)) pending = None
            }
            var guard = 0
            while (pending.nonEmpty && guard < 800) {
                d.memInflight = 0
                if (d.pollWaiting) d.rdDataNext = Some(d.pollExpected)
                if (d.devOutstanding != 0) d.devRespNext = Some((BigInt(1), false))
                if (d.cycle(pending)) pending = None
                guard += 1
            }
            pending shouldBe empty
            d.drainRandom()
            d.retired shouldBe expected
        }
    }
}

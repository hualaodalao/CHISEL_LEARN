import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.util.Random

class QueenSchedCtrlSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val Sched = 3

    private case class Cmd(inst: BigInt, rs1: BigInt = 0, rs2: BigInt = 0, pc: BigInt = 0) {
        def funct3: Int = ((inst >> 12) & 7).toInt
        def cmd: Int = ((inst >> 26) & 15).toInt
        def aux: Int = ((inst >> 7) & 31).toInt
        def rs1Idx: Int = ((inst >> 15) & 31).toInt
        def set: Boolean = ((inst >> 25) & 1) == 1
        def addr: Int = ((inst >> 20) & 1023).toInt
        def regBase: Int = ((((inst >> 11) & 1) << 5) | ((inst >> 25) & 31)).toInt
        def isWr: Boolean = funct3 == 0 || funct3 == 1
        def isW2: Boolean = funct3 == 0
    }

    private def signalEvent(group: Int, mask: BigInt, set: Boolean = true, pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(4) << 26) | (BigInt(if (set) 1 else 0) << 25) |
            (BigInt(1) << 15) | (BigInt(group) << 7) | (BigInt(3) << 12) | 0x0b, mask, 0, pc)

    private def signalTimeline(id: Int, value: BigInt, inc: Boolean = false, pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(3) << 26) | (BigInt(if (inc) 0 else 1) << 15) |
            (BigInt(id) << 7) | (BigInt(3) << 12) | 0x0b, value, 0, pc)

    private def traceTag(value: BigInt, pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(5) << 26) | (BigInt(1) << 15) |
            (BigInt(3) << 12) | 0x0b, value, 0, pc)

    private def flushCmd(pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(10) << 26) | (BigInt(3) << 12) | 0x0b, 0, 0, pc)

    private def qwr1(addr: Int, data: BigInt, pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(addr) << 20) | (BigInt(1) << 15) |
            (BigInt(1) << 12) | 0x0b, data, 0, pc)

    private def qwr2(base: Int, data0: BigInt, data1: BigInt, pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(base & 31) << 25) | (BigInt(2) << 20) |
            (BigInt(1) << 15) | (BigInt((base >> 5) & 1) << 11) | 0x0b, data0, data1, pc)

    private def qrd(addr: Int, rd: Int = 1, pc: BigInt = 0) =
        Cmd((BigInt(Sched) << 30) | (BigInt(addr) << 20) | (BigInt(2) << 12) |
            (BigInt(rd) << 7) | 0x0b, 0, 0, pc)

    private case class Sw(isTimeline: Boolean, index: Int, clr: Boolean, assign: Boolean,
                          data: BigInt)

    private class Driver(dut: QueenSchedCtrl, cfg: QueenConfig) {
        private val lanes = cfg.instructionLanes
        private var active = false
        private var pkt = Vector.fill[Option[Cmd]](lanes)(None)
        private var base = 0
        var writes = Vector.empty[Sw]
        var consumed = Vector.empty[Cmd]
        var resps = Vector.empty[(BigInt, Boolean)]
        var wrErrs = Vector.empty[Vector[Int]]
        var clears = 0
        var respReady = true
        var events = Vector.fill(cfg.eventGroupCount)(BigInt(0))
        var timelines = Vector.fill(cfg.timelineCount)(BigInt(0))
        var faultValid = false
        var faultKind = 0
        var faultEndpoint = 0
        var faultCode = 0
        var flushTrigs = 0
        var qBaseReg = Vector(BigInt(0), BigInt(0))
        var qCapReg = Vector(BigInt(0), BigInt(0))
        var qWptr = Vector(BigInt(0), BigInt(0))
        var qRptr = Vector(BigInt(0), BigInt(0))
        var qState = Vector(BigInt(0), BigInt(0))
        var qPackTimeout = BigInt(8)
        var pollIntervalReg = Vector(BigInt(8), BigInt(8))
        var pollTimeoutReg = Vector(BigInt(0), BigInt(0))
        var loopState = BigInt(0)
        var loopLeft = Vector(BigInt(0), BigInt(0))
        var aborts = Vector(0, 0)
        private val capMask = (BigInt(1) << log2Ceil(cfg.cmdRingDepth + 1)) - 1

        dut.io.in.valid.poke(false.B)
        dut.io.in.bits.foreach { l =>
            l.valid.poke(false.B); l.bits.inst.poke(0.U)
            l.bits.rs1.poke(0.U); l.bits.rs2.poke(0.U)
        }
        dut.io.resp.ready.poke(true.B)
        dut.io.events.foreach(_.poke(0.U))
        dut.io.timelines.foreach(_.poke(0.U))
        dut.io.faultValid.poke(false.B)
        dut.io.faultKind.poke(0.U)
        dut.io.faultEndpoint.poke(0.U)
        dut.io.faultCode.poke(0.U)
        dut.io.loopState.poke(0.U)
        dut.io.loopLeft.foreach(_.poke(0.U))
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def offer(commands: (Int, Cmd)*): Vector[Option[Cmd]] =
            commands.foldLeft(Vector.fill[Option[Cmd]](lanes)(None)) {
                case (v, (i, c)) => v.updated(i, Some(c))
            }

        private def isPollAddr(addr: Int): Boolean = addr >= 2 && addr <= 5
        private def isPollIntervalAddr(addr: Int): Boolean = addr == 2 || addr == 4

        private def readValue(addr: Int): (BigInt, Boolean) =
            if (addr >= 0x40 && addr <= 0x5f) (events(addr - 0x40), false)
            else if (addr >= 0x60 && addr <= 0x67) (timelines(addr - 0x60), false)
            else if (addr == 0x68) (BigInt(if (faultValid) 1 else 0), false)
            else if (addr == 0x69) (BigInt(faultKind), false)
            else if (addr == 0x6a) (BigInt(faultEndpoint), false)
            else if (addr == 0x6b) (BigInt(faultCode), false)
            else if (isPollAddr(addr))
                (if ((addr & 1) == 1) pollTimeoutReg((addr >> 2) & 1)
                else pollIntervalReg((addr >> 2) & 1), false)
            else if (addr == 0x70 || addr == 0x71) (qBaseReg(addr & 1), false)
            else if (addr == 0x72 || addr == 0x73) (qCapReg(addr & 1), false)
            else if (addr == 0x74 || addr == 0x75) (qWptr(addr & 1), false)
            else if (addr == 0x76 || addr == 0x77) (qRptr(addr & 1), false)
            else if (addr == 0x78) (qState(0), false)
            else if (addr == 0x79) (qPackTimeout, false)
            else if (addr == 0x7a) (loopState, false)
            else if (addr == 0x7b || addr == 0x7c) (loopLeft(if ((addr & 1) == 1) 0 else 1), false)
            else (BigInt(0), true)

        // QWR2 的 regBase 只有 6 位，够不到 0x70 以上的队列寄存器，所以队列配置只能由 QWR1 写。
        private def wrLegal(addr: Int, w1: Boolean): Boolean =
            addr == 0 || addr == 1 || isPollAddr(addr) ||
                (w1 && ((addr >= 0x70 && addr <= 0x73) || addr == 0x79 || addr == 0x7d))

        private var cycleNo = 0

        def cycle(offered: Option[Vector[Option[Cmd]]] = None): Boolean = {
            cycleNo += 1
            dut.io.in.valid.poke(offered.nonEmpty.B)
            for (i <- 0 until lanes) {
                val l = dut.io.in.bits(i)
                val c = offered.flatMap(_(i))
                l.valid.poke(c.nonEmpty.B)
                l.bits.inst.poke(c.map(_.inst).getOrElse(BigInt(0)).U)
                l.bits.rs1.poke(c.map(_.rs1).getOrElse(BigInt(0)).U)
                l.bits.rs2.poke(c.map(_.rs2).getOrElse(BigInt(0)).U)
            }
            dut.io.resp.ready.poke(respReady.B)
            for (g <- 0 until cfg.eventGroupCount) dut.io.events(g).poke(events(g).U)
            for (t <- 0 until cfg.timelineCount) dut.io.timelines(t).poke(timelines(t).U)
            dut.io.faultValid.poke(faultValid.B)
            dut.io.faultKind.poke(faultKind.U)
            dut.io.faultEndpoint.poke(faultEndpoint.U)
            dut.io.faultCode.poke(faultCode.U)
            for (q <- 0 until 2) {
                dut.io.qWptr(q).poke(qWptr(q).U)
                dut.io.qRptr(q).poke(qRptr(q).U)
                dut.io.qState(q).poke(qState(q).U)
            }
            dut.io.loopState.poke(loopState.U)
            for (q <- 0 until 2) dut.io.loopLeft(q).poke(loopLeft(q).U)
            dut.io.qPackTimeout.expect(qPackTimeout.U)
            for (q <- 0 until 2) {
                dut.io.pollInterval(q).expect(pollIntervalReg(q).U)
                dut.io.pollTimeout(q).expect(pollTimeoutReg(q).U)
            }

            val done = active && base >= lanes
            val inReady = !active || done
            dut.io.in.ready.expect(inReady.B)
            dut.io.idle.expect((!active).B)
            val inFire = offered.nonEmpty && inReady

            val inRange = active && base < lanes
            val cand = Vector.tabulate(lanes) { j =>
                if (inRange && base + j < lanes) pkt(base + j) else None
            }
            val candOther = cand.map(c => c.nonEmpty && !c.get.isWr)
            val hasOther = candOther.exists(identity)
            val firstValidIdx = cand.indexWhere(_.nonEmpty)
            val firstOtherIdx = candOther.indexWhere(identity)
            val alone = hasOther && firstValidIdx == firstOtherIdx
            val room = lanes - base
            val fwdLen = if (hasOther) firstOtherIdx else room
            val beatLen = if (alone) firstOtherIdx + 1 else fwdLen
            val wrSel = Vector.tabulate(lanes)(j => !alone && cand(j).nonEmpty && j < fwdLen)

            val expErr = Vector.tabulate(lanes) { j =>
                if (!wrSel(j)) false else {
                    val c = cand(j).get
                    val a0 = if (c.isW2) c.regBase else c.addr
                    val a1 = c.regBase + 1
                    !wrLegal(a0, !c.isW2) || isPollIntervalAddr(a0) && c.rs1 == 0 ||
                        (c.isW2 && (!wrLegal(a1, false) || isPollIntervalAddr(a1) && c.rs2 == 0))
                }
            }
            def hits(c: Cmd, target: Int): Boolean = {
                val a0 = if (c.isW2) c.regBase else c.addr
                a0 == target || (c.isW2 && c.regBase + 1 == target)
            }
            val expClear = wrSel.zipWithIndex.exists { case (s, j) => s && hits(cand(j).get, 0) }
            val expRecover = wrSel.zipWithIndex.exists { case (s, j) => s && hits(cand(j).get, 1) }
            val expAbort = Vector.tabulate(2) { q =>
                wrSel.zipWithIndex.exists { case (s, j) =>
                    s && !cand(j).get.isW2 && cand(j).get.addr == 0x7d &&
                        ((cand(j).get.rs1 >> q) & 1) == 1
                }
            }
            for (q <- 0 until 2) {
                dut.io.loopAbort(q).expect(expAbort(q).B)
                if (expAbort(q)) aborts = aborts.updated(q, aborts(q) + 1)
            }
            for (j <- 0 until lanes) {
                if (wrSel(j)) {
                    val c = cand(j).get
                    val a0 = if (c.isW2) c.regBase else c.addr
                    val a1 = c.regBase + 1
                    if (!c.isW2 && a0 == 0x70) qBaseReg = qBaseReg.updated(0, c.rs1)
                    if (!c.isW2 && a0 == 0x71) qBaseReg = qBaseReg.updated(1, c.rs1)
                    if (!c.isW2 && a0 == 0x72) qCapReg = qCapReg.updated(0, c.rs1 & capMask)
                    if (!c.isW2 && a0 == 0x73) qCapReg = qCapReg.updated(1, c.rs1 & capMask)
                    if (!c.isW2 && a0 == 0x79) qPackTimeout = c.rs1 & 0xff
                    if (isPollAddr(a0) && !(isPollIntervalAddr(a0) && c.rs1 == 0)) {
                        val q = (a0 >> 2) & 1
                        if ((a0 & 1) == 1) pollTimeoutReg = pollTimeoutReg.updated(q, c.rs1)
                        else pollIntervalReg = pollIntervalReg.updated(q, c.rs1)
                    }
                    if (c.isW2 && isPollAddr(a1) && !(isPollIntervalAddr(a1) && c.rs2 == 0)) {
                        val q = (a1 >> 2) & 1
                        if ((a1 & 1) == 1) pollTimeoutReg = pollTimeoutReg.updated(q, c.rs2)
                        else pollIntervalReg = pollIntervalReg.updated(q, c.rs2)
                    }
                }
            }
            for (j <- 0 until lanes) {
                withClue(s"cycle=$cycleNo lane=$j wrErr ") {
                    dut.io.wrErr(j).expect(expErr(j).B)
                }
            }
            dut.io.faultClear.expect(expClear.B)
            if (expClear) clears += 1
            val errLanes = expErr.zipWithIndex.filter(_._1).map(_._2)
            if (errLanes.nonEmpty) wrErrs = wrErrs :+ errLanes
            if (inRange) consumed = consumed ++ cand.zipWithIndex.filter { case (_, j) => wrSel(j) }.map(_._1.get)

            val head = if (alone) Some(cand(firstOtherIdx).get) else None
            val isQrd = head.exists(_.funct3 == 2)
            val supported = head.exists(c =>
                c.funct3 == 2 || (c.funct3 == 3 && Set(3, 4, 5, 10).contains(c.cmd)))
            val exec = alone && supported
            val respFire = exec && isQrd && respReady

            val expSw = exec && head.exists(c => c.funct3 == 3 && (c.cmd == 3 || c.cmd == 4))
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

            dut.io.resp.valid.expect((exec && isQrd).B)
            head.foreach { c =>
                if (exec && isQrd) {
                    val (data, err) = readValue(c.addr)
                    val act = (dut.io.resp.bits.data.peek().litValue,
                        dut.io.resp.bits.err.peek().litToBoolean)
                    withClue(s"cycle=$cycleNo addr=${c.addr} ") { act shouldBe ((data, err)) }
                    if (respFire) resps = resps :+ ((data, err))
                }
            }
            val isFlush = head.exists(c => c.funct3 == 3 && c.cmd == 10)
            val expFlush = expRecover || (exec && isFlush)
            dut.io.flushTrig.expect(expFlush.B)
            if (expFlush) flushTrigs += 1

            val aloneDone = if (isQrd) respFire else exec
            val advance = inRange && (!alone || aloneDone)
            if (advance && alone) consumed = consumed :+ head.get

            if (advance) base += beatLen
            if (done && !inFire) active = false
            if (inFire) {
                pkt = offered.get
                base = 0
                active = true
            }
            dut.clock.step()
            inFire
        }

        def drain(): Unit = {
            var cycles = 0
            while (active && cycles < 400) { cycle(); cycles += 1 }
            active shouldBe false
        }
    }

    behavior of "QueenSchedCtrl"

    it should "turn SIGNAL_EVENT into a set or clear write" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> signalEvent(5, 0x88), 1 -> signalEvent(6, 0x0f, set = false))))
            d.drain()
            d.writes shouldBe Vector(Sw(false, 5, false, false, BigInt(0x88)),
                Sw(false, 6, true, false, BigInt(0x0f)))
        }
    }

    it should "decide timeline increment by the rs1 register index, not its value" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            // x0 索引 + 非零读回值仍须自增；非 x0 索引 + 零值仍须赋值。
            d.cycle(Some(d.offer(0 -> signalTimeline(2, 0x1234, inc = true),
                1 -> signalTimeline(3, 0))))
            d.drain()
            d.writes shouldBe Vector(Sw(true, 2, false, false, BigInt(0x1234)),
                Sw(true, 3, false, true, BigInt(0)))
        }
    }

    it should "consume TRACE_TAG without issuing a sync write" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> traceTag(0x99), 1 -> signalEvent(1, 0x1))))
            d.drain()
            d.writes shouldBe Vector(Sw(false, 1, false, false, BigInt(1)))
            d.consumed.size shouldBe 2
        }
    }

    it should "execute a four-lane packet one command per cycle in lane order" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            val cmds = Vector(signalEvent(0, 1), signalTimeline(1, 5), traceTag(7),
                signalEvent(2, 3, set = false))
            d.cycle(Some(d.offer(cmds.zipWithIndex.map { case (c, i) => i -> c }: _*)))
            d.drain()
            d.consumed shouldBe cmds
            d.writes.size shouldBe 3
        }
    }

    it should "execute a contiguous write slice in parallel in one cycle" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            val cmds = Vector(qwr1(0, 1, pc = 0), qwr1(0, 2, pc = 4), qwr1(0, 3, pc = 8),
                signalEvent(1, 0x1, pc = 12))
            d.cycle(Some(d.offer(cmds.zipWithIndex.map { case (c, i) => i -> c }: _*)))
            d.cycle()
            d.consumed shouldBe cmds.take(3)
            d.clears shouldBe 1
            d.drain()
            d.consumed shouldBe cmds
        }
    }

    it should "clear the fault on 0x00, trigger recover on 0x01 and reject reserved writes" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> qwr1(0x00, 0), 1 -> qwr1(0x01, 0), 2 -> qwr1(0x40, 0))))
            d.cycle()
            d.wrErrs shouldBe Vector(Vector(2))
            d.clears shouldBe 1
            d.flushTrigs shouldBe 1
            // poll 配置落在 QWR2 的 6 位范围内：一条 QWR2 同拍写 0x02/0x03。
            d.cycle(Some(d.offer(0 -> qwr2(2, 4, 9))))
            d.cycle()
            d.wrErrs shouldBe Vector(Vector(2))
            d.pollIntervalReg shouldBe Vector(BigInt(4), BigInt(8))
            d.pollTimeoutReg shouldBe Vector(BigInt(9), BigInt(0))
            // 间隔写 0 判非法并保留原值。
            d.cycle(Some(d.offer(0 -> qwr1(0x02, 0))))
            d.cycle()
            d.wrErrs shouldBe Vector(Vector(2), Vector(0))
            d.pollIntervalReg shouldBe Vector(BigInt(4), BigInt(8))
            d.drain()
        }
    }

    it should "program poll interval and timeout for both queues and read them back" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> qwr1(0x04, 16), 1 -> qwr1(0x05, 32))))
            d.cycle()
            d.wrErrs shouldBe empty
            d.drain()
            d.pollIntervalReg shouldBe Vector(BigInt(8), BigInt(16))
            d.pollTimeoutReg shouldBe Vector(BigInt(0), BigInt(32))
            Vector(0x02, 0x03, 0x04, 0x05).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(a))))
                d.drain()
            }
            d.resps shouldBe Vector((BigInt(8), false), (BigInt(0), false),
                (BigInt(16), false), (BigInt(32), false))
        }
    }

    it should "expose the loop state, remaining iterations and abort trigger" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.loopState = BigInt(0x2d)
            d.loopLeft = Vector(BigInt(7), BigInt(3))
            Vector(0x7a, 0x7b, 0x7c).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(a))))
                d.drain()
            }
            d.resps shouldBe Vector((BigInt(0x2d), false), (BigInt(7), false),
                (BigInt(3), false))
            d.cycle(Some(d.offer(0 -> qwr1(0x7d, 0x2))))
            d.cycle()
            d.wrErrs shouldBe empty
            d.aborts shouldBe Vector(0, 1)
            d.drain()
            // 0x7D 是只写寄存器，读回必须报 err。
            d.cycle(Some(d.offer(0 -> qrd(0x7d))))
            d.drain()
            d.resps.last shouldBe (BigInt(0), true)
        }
    }

    it should "read events, timelines and fault fields through QRD" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.events = Vector.tabulate(32)(g => BigInt(g * 3 + 1))
            d.timelines = Vector.tabulate(8)(t => BigInt(t * 7 + 2))
            d.faultValid = true
            d.faultKind = 2
            d.faultEndpoint = 3
            d.faultCode = 5
            val addrs = Vector(0x40, 0x5f, 0x60, 0x67, 0x68, 0x69, 0x6a, 0x6b)
            addrs.foreach { a => d.cycle(Some(d.offer(0 -> qrd(a)))); d.drain() }
            d.resps shouldBe Vector(
                (BigInt(1), false), (BigInt(94), false), (BigInt(2), false), (BigInt(51), false),
                (BigInt(1), false), (BigInt(2), false), (BigInt(3), false), (BigInt(5), false))
        }
    }

    it should "return err for a read outside the mapped window" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            Vector(0x00, 0x06, 0x3f, 0x6c, 0x6d, 0x7d, 0x80, 0x3ff).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(a))))
                d.drain()
            }
            d.resps shouldBe Vector.fill(8)((BigInt(0), true))
        }
    }

    it should "hold a QRD until the response channel accepts it" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.respReady = false
            d.cycle(Some(d.offer(0 -> qrd(0x40), 1 -> signalEvent(1, 0x1))))
            for (_ <- 0 until 4) d.cycle()
            d.resps shouldBe empty
            d.writes shouldBe empty
            d.respReady = true
            d.drain()
            d.resps.size shouldBe 1
            d.writes.size shouldBe 1
        }
    }

    it should "not let a QRD bypass an earlier SIGNAL in the same packet" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> signalEvent(2, 0x4), 1 -> qrd(0x42))))
            d.cycle()
            d.writes shouldBe Vector(Sw(false, 2, false, false, BigInt(0x4)))
            d.resps shouldBe empty
            d.drain()
            d.resps.size shouldBe 1
        }
    }

    it should "raise flushTrig for QCTRL FLUSH and for a write to RECOVER" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> flushCmd())))
            d.cycle()
            d.flushTrigs shouldBe 1
            d.drain()
            d.cycle(Some(d.offer(0 -> qwr1(0x01, 0))))
            d.cycle()
            d.flushTrigs shouldBe 2
            d.drain()
        }
    }

    it should "program the queue base and capacity through QWR1 and read them back" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> qwr1(0x70, 0x10000), 1 -> qwr1(0x71, 0x20000),
                2 -> qwr1(0x72, 8), 3 -> qwr1(0x73, 4))))
            d.cycle()
            d.wrErrs shouldBe empty
            d.drain()
            d.qBaseReg shouldBe Vector(BigInt(0x10000), BigInt(0x20000))
            d.qCapReg shouldBe Vector(BigInt(8), BigInt(4))
            Vector(0x70, 0x71, 0x72, 0x73).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(a))))
                d.drain()
            }
            d.resps shouldBe Vector((BigInt(0x10000), false), (BigInt(0x20000), false),
                (BigInt(8), false), (BigInt(4), false))
        }
    }

    it should "reject a QWR2 that tries to reach the queue registers" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> qwr2(0x30, 0x1111, 0x2222))))
            d.cycle()
            d.wrErrs shouldBe Vector(Vector(0))
            d.qBaseReg shouldBe Vector(BigInt(0), BigInt(0))
            d.qCapReg shouldBe Vector(BigInt(0), BigInt(0))
            d.drain()
        }
    }

    it should "report the queue pointers and state the decoder drives" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.qWptr = Vector(BigInt(3), BigInt(5))
            d.qRptr = Vector(BigInt(1), BigInt(2))
            d.qState = Vector(BigInt(4), BigInt(2))
            Vector(0x74, 0x75, 0x76, 0x77, 0x78).foreach { a =>
                d.cycle(Some(d.offer(0 -> qrd(a))))
                d.drain()
            }
            d.resps shouldBe Vector((BigInt(3), false), (BigInt(5), false),
                (BigInt(1), false), (BigInt(2), false), (BigInt(4), false))
        }
    }

    it should "expose the shared pack timeout at 0x79 and keep it QWR1-only" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(Some(d.offer(0 -> qrd(0x79))))
            d.drain()
            d.resps shouldBe Vector((BigInt(8), false))
            d.cycle(Some(d.offer(0 -> qwr1(0x79, 0x123))))
            d.drain()
            d.wrErrs shouldBe empty
            d.cycle(Some(d.offer(0 -> qrd(0x79))))
            d.drain()
            d.resps.last shouldBe (BigInt(0x23), false)
            // QWR2 的 regBase 够不到 0x79，写它必须报 wrErr 且不改动寄存器。
            d.cycle(Some(d.offer(0 -> qwr2(0x30, 0x55, 0x66))))
            d.drain()
            d.wrErrs shouldBe Vector(Vector(0))
            d.qPackTimeout shouldBe BigInt(0x23)
        }
    }

    it should "match an ordered software model under random packets" in {
        val cfg = QueenConfig()
        simulate(new QueenSchedCtrl(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            val rng = new Random(4242)
            var pending = Option.empty[Vector[Option[Cmd]]]
            var expected = Vector.empty[Cmd]
            for (_ <- 0 until 400) {
                if (pending.isEmpty && rng.nextInt(3) != 0) {
                    val p = Vector.tabulate(cfg.instructionLanes) { _ =>
                        if (rng.nextInt(4) == 0) None
                        else Some(rng.nextInt(6) match {
                            case 0 => signalEvent(rng.nextInt(32), rng.nextInt(1 << 20),
                                rng.nextBoolean())
                            case 1 => signalTimeline(rng.nextInt(8), rng.nextInt(1 << 20),
                                rng.nextBoolean())
                            case 2 => traceTag(rng.nextInt(1 << 20))
                            case 3 => qwr1(Vector(0, 1, 2, 3, 0x70, 0x71, 0x72, 0x73, 0x79)(
                                rng.nextInt(9)), rng.nextInt(1 << 20))
                            case 4 => qwr2(rng.nextInt(3), rng.nextInt(1 << 20), rng.nextInt(1 << 20))
                            case _ => qrd(Vector(0x00, 0x40, 0x5f, 0x60, 0x68, 0x6c, 0x78, 0x79,
                                0x7a, 0x7f)(rng.nextInt(10)), rng.nextInt(32))
                        })
                    }
                    if (p.exists(_.nonEmpty)) {
                        pending = Some(p)
                        expected = expected ++ p.flatten
                    }
                }
                d.events = Vector.tabulate(32)(_ => BigInt(rng.nextInt(1 << 20)))
                d.timelines = Vector.tabulate(8)(_ => BigInt(rng.nextInt(1 << 20)))
                d.faultValid = rng.nextBoolean()
                d.faultKind = rng.nextInt(4)
                d.faultEndpoint = rng.nextInt(4)
                d.faultCode = rng.nextInt(256)
                d.loopState = BigInt(rng.nextInt(64))
                d.loopLeft = Vector(BigInt(rng.nextInt(1 << 20)), BigInt(rng.nextInt(1 << 20)))
                if (d.cycle(pending)) pending = None
            }
            while (pending.nonEmpty) { if (d.cycle(pending)) pending = None }
            d.drain()
            d.consumed shouldBe expected
        }
    }
}

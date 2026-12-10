import chisel3._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable
import scala.util.Random

class QueenDsaDecoderSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private case class Command(inst: BigInt, rs1: BigInt = 0, rs2: BigInt = 0,
                               rs1Valid: Boolean = false, rs2Valid: Boolean = false,
                               pc: BigInt = 0, source: Int = 0) {
        def endpoint: Int = ((inst >> 30) & 3).toInt
        def payload: (BigInt, BigInt, BigInt) =
            (inst, if (rs1Valid) rs1 else BigInt(0), if (rs2Valid) rs2 else BigInt(0))
    }

    private def qwr2(endpoint: Int, regBase: Int, rsv: Int = 0): BigInt =
        (BigInt(endpoint) << 30) | (BigInt(regBase & 31) << 25) | (BigInt(2) << 20) |
            (BigInt(1) << 15) | (BigInt((regBase >> 5) & 1) << 11) | (BigInt(rsv) << 7) | 0x0b

    private def qwr1(endpoint: Int, regAddr: Int, rsv: Int = 0): BigInt =
        (BigInt(endpoint) << 30) | (BigInt(regAddr) << 20) | (BigInt(1) << 15) |
            (BigInt(1) << 12) | (BigInt(rsv) << 7) | 0x0b

    private def qrd(endpoint: Int, regAddr: Int, rd: Int, rsv: Int = 0): BigInt =
        (BigInt(endpoint) << 30) | (BigInt(regAddr) << 20) | (BigInt(rsv) << 15) |
            (BigInt(2) << 12) | (BigInt(rd) << 7) | 0x0b

    private def qctrl(endpoint: Int, cmd: Int, aux: Int = 0, bit25: Int = 0): BigInt =
        (BigInt(endpoint) << 30) | (BigInt(cmd) << 26) | (BigInt(bit25) << 25) |
            (BigInt(3) << 12) | (BigInt(aux) << 7) | 0x0b

    private def write2(endpoint: Int, tag: Int): Command = Command(
        qwr2(endpoint, tag % 63),
        BigInt("12340000", 16) | tag,
        BigInt("fedc0000", 16) | tag,
        rs1Valid = true, rs2Valid = true,
        pc = BigInt("4000", 16) | tag
    )

    private def control(endpoint: Int, cmd: Int, rs1: BigInt = 0, rs2: BigInt = 0,
                        aux: Int = 0, bit25: Int = 0, hasRs1: Boolean = true,
                        hasRs2: Boolean = false): Command = Command(
        (BigInt(endpoint) << 30) | (BigInt(cmd) << 26) | (BigInt(bit25) << 25) |
            (BigInt(if (hasRs2) 2 else 0) << 20) | (BigInt(if (hasRs1) 1 else 0) << 15) |
            (BigInt(3) << 12) | (BigInt(aux) << 7) | 0x0b,
        rs1, rs2, hasRs1, hasRs2
    )

    private def run(endpoint: Int, rs1: Int = 0, swTag: BigInt = 0): Command =
        control(endpoint, 9, rs1 = rs1, rs2 = swTag, hasRs2 = swTag != 0)

    private def isQwr(c: Command): Boolean = {
        val funct3 = ((c.inst >> 12) & 7).toInt
        funct3 == 0 || funct3 == 1
    }

    private def illegalCause(c: Command, gOpen: Boolean, dOpen: Boolean): Int = {
        val inst = c.inst
        val funct3 = ((inst >> 12) & 7).toInt
        val endpoint = c.endpoint
        val cmd = ((inst >> 26) & 15).toInt
        val aux = ((inst >> 7) & 31).toInt
        val bit25 = ((inst >> 25) & 1).toInt
        val isCtrl = funct3 == 3
        val schedOnly = Set(10).contains(cmd)
        val gemmDmaOnly = Set(0, 6, 8, 9).contains(cmd)
        val noSched = Set(1, 2).contains(cmd)
        val auxZero = Set(0, 5, 6, 9, 10).contains(cmd)
        val auxHiZero = Set(2, 3).contains(cmd)
        val bit25Zero = cmd != 4
        val regBase = (((inst >> 11) & 1) << 5) | ((inst >> 25) & 31)
        if ((inst & 0x7f) != 0x0b) QueenTrapCause.opcode
        else if (funct3 > 3) QueenTrapCause.funct3
        else if (isCtrl && (cmd == 7 || cmd >= 11)) QueenTrapCause.cmd
        else if (endpoint == 2 || (isCtrl && ((schedOnly && endpoint != 3) ||
            (gemmDmaOnly && endpoint != 0 && endpoint != 1) ||
            (noSched && endpoint == 3)))) QueenTrapCause.endpoint
        else if ((funct3 == 0 && ((inst >> 7) & 15) != 0) ||
            (funct3 == 1 && aux != 0) ||
            (funct3 == 2 && ((inst >> 15) & 31) != 0) ||
            (isCtrl && ((auxZero && aux != 0) || (auxHiZero && (aux >> 3) != 0) ||
                (cmd == 8 && (aux >> 2) != 0)))) QueenTrapCause.reserved
        else if (funct3 == 0 && regBase == 63) QueenTrapCause.regBase
        else if (isCtrl && bit25Zero && bit25 == 1) QueenTrapCause.bit25
        else if (isCtrl && cmd == 9 && !(if (endpoint == 0) gOpen else dOpen)) QueenTrapCause.emptyRun
        else QueenTrapCause.none
    }

    /** 队列从口模型：项按 64 字节存放，AW 与 W 配齐后落地并回 B，AR 握手后按拍回 R。
      * 两条队列共用一张内存表，基址不同故互不干扰。 */
    private class AxiSlave(axi: Axi4, cfg: QueenConfig, mem: mutable.Map[BigInt, BigInt]) {
        private val beatBits = cfg.memDataBits
        private val beatMask = (BigInt(1) << beatBits) - 1
        private var awQ = Vector.empty[(BigInt, Int, BigInt)]
        private var wQ = Vector.empty[BigInt]
        private var bQ = Vector.empty[BigInt]
        private var rQ = Vector.empty[(BigInt, BigInt, Boolean)]
        var ready = true
        var aws = Vector.empty[BigInt]
        var ars = Vector.empty[BigInt]

        def busy: Boolean = awQ.nonEmpty || wQ.nonEmpty || bQ.nonEmpty || rQ.nonEmpty

        def init(): Unit = {
            axi.aw.ready.poke(false.B)
            axi.w.ready.poke(false.B)
            axi.ar.ready.poke(false.B)
            axi.b.valid.poke(false.B)
            axi.b.payload.id.foreach(_.poke(0.U))
            axi.b.payload.resp.foreach(_.poke(0.U))
            axi.r.valid.poke(false.B)
            axi.r.payload.id.foreach(_.poke(0.U))
            axi.r.payload.data.poke(0.U)
            axi.r.payload.resp.foreach(_.poke(0.U))
            axi.r.payload.last.foreach(_.poke(false.B))
        }

        def pre(): Unit = {
            axi.aw.ready.poke(ready.B)
            axi.w.ready.poke(ready.B)
            axi.ar.ready.poke(ready.B)
            val b = bQ.headOption
            axi.b.valid.poke(b.nonEmpty.B)
            b.foreach(id => axi.b.payload.id.foreach(_.poke(id.U)))
            val r = rQ.headOption
            axi.r.valid.poke(r.nonEmpty.B)
            r.foreach { case (id, data, last) =>
                axi.r.payload.id.foreach(_.poke(id.U))
                axi.r.payload.data.poke(data.U)
                axi.r.payload.last.foreach(_.poke(last.B))
            }
        }

        def post(): Unit = {
            if (axi.b.valid.peek().litToBoolean && axi.b.ready.peek().litToBoolean) {
                bQ = bQ.drop(1)
            }
            if (axi.r.valid.peek().litToBoolean && axi.r.ready.peek().litToBoolean) {
                rQ = rQ.drop(1)
            }
            if (axi.aw.valid.peek().litToBoolean && axi.aw.ready.peek().litToBoolean) {
                val addr = axi.aw.payload.addr.peek().litValue
                val len = axi.aw.payload.len.get.peek().litValue.toInt
                val id = axi.aw.payload.id.get.peek().litValue
                awQ = awQ :+ ((addr, len, id))
                aws = aws :+ addr
            }
            if (axi.w.valid.peek().litToBoolean && axi.w.ready.peek().litToBoolean) {
                wQ = wQ :+ axi.w.payload.data.peek().litValue
            }
            while (awQ.nonEmpty && wQ.size >= awQ.head._2 + 1) {
                val (addr, len, id) = awQ.head
                val n = len + 1
                mem(addr) = (0 until n).foldLeft(BigInt(0)) { (acc, i) =>
                    acc | ((wQ(i) & beatMask) << (i * beatBits))
                }
                wQ = wQ.drop(n)
                awQ = awQ.drop(1)
                bQ = bQ :+ id
            }
            if (axi.ar.valid.peek().litToBoolean && axi.ar.ready.peek().litToBoolean) {
                val addr = axi.ar.payload.addr.peek().litValue
                val len = axi.ar.payload.len.get.peek().litValue.toInt
                val id = axi.ar.payload.id.get.peek().litValue
                ars = ars :+ addr
                val item = mem.getOrElse(addr, BigInt(0))
                rQ = rQ ++ (0 to len).map { i =>
                    (id, (item >> (i * beatBits)) & beatMask, i == len)
                }
            }
        }
    }

    private class Driver(dut: QueenDsaDecoder, cfg: QueenConfig) {
        private val ports = Vector(dut.io.gemm, dut.io.dma, dut.io.scheduler)
        private val endpoints = Vector(0, 1, 3)
        val base = Vector(BigInt(0x10000), BigInt(0x20000))
        var cap = Vector(cfg.cmdRingDepth, cfg.cmdRingDepth)
        var srcAllow = Vector.fill(cfg.numSources)(BigInt(3))
        val mem = mutable.Map.empty[BigInt, BigInt]
        val slaves = Vector(new AxiSlave(dut.io.gemmAxi, cfg, mem),
            new AxiSlave(dut.io.dmaAxi, cfg, mem))
        private val sched = mutable.Queue.empty[Vector[Option[Command]]]
        private var gemmOpen = false
        private var dmaOpen = false
        private var pending = Vector.fill[Option[Command]](cfg.instructionLanes)(None)
        private var held = Vector.fill(3)(Option.empty[Vector[(Boolean, BigInt, BigInt, BigInt)]])
        val empty: Vector[Option[Command]] = Vector.fill(cfg.instructionLanes)(None)
        var lastOutput = Vector.fill(3)(Vector.empty[(BigInt, BigInt, BigInt)])
        var lastMask = Vector.fill(3)(Vector.fill(cfg.instructionLanes)(false))
        var fired = Vector.fill(3)(Vector.empty[Vector[Option[Command]]])
        var lastPresented = Vector.fill(3)(false)
        var acceptedCount = 0
        var droppedCount = 0
        var outputCount = 0
        var trapCount = 0
        var qrdUsed = 0
        var allocs = Vector.empty[(BigInt, Int, Int)]
        /** 每条队列按程序序应出队的项，以及已经出队到第几项。 */
        var expect = Vector.fill(2)(Vector.empty[Vector[Option[Command]]])
        var deqIdx = Vector(0, 0)

        dut.io.inst.foreach { p =>
            p.valid.poke(false.B); p.bits.inst.poke(0.U); p.bits.pc.poke(0.U)
            p.bits.source.poke(0.U)
        }
        dut.io.regRead.foreach { p => p.valid.poke(false.B); p.bits.poke(0.U) }
        dut.io.qrdUsed.poke(0.U)
        dut.io.flushing.poke(false.B)
        for (i <- 0 until 2) {
            dut.io.qBase(i).poke(base(i).U)
            dut.io.qCap(i).poke(cap(i).U)
        }
        for (s <- 0 until cfg.numSources) dut.io.srcAllow(s).poke(srcAllow(s).U)
        ports.foreach(_.ready.poke(false.B))
        slaves.foreach(_.init())
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def setCap(): Unit = for (i <- 0 until 2) dut.io.qCap(i).poke(cap(i).U)

        private def maskOf(packet: Vector[Option[Command]], e: Int): Vector[Option[Command]] =
            packet.map(_.filter(_.endpoint == endpoints(e)))

        def offer(commands: (Int, Command)*): Vector[Option[Command]] = {
            require(commands.map(_._1).distinct.size == commands.size)
            commands.foldLeft(empty) { case (lanes, (i, command)) => lanes.updated(i, Some(command)) }
        }

        /** 队列项只有遇到 RUN/QRD 边界才会提交并被取指；没有边界的项永远不出队。
          * RUN 必须排在同端点 QWR 之后，否则会因空组被 trap 挡下。 */
        def seal(packet: Vector[Option[Command]], endpoint: Int): Vector[Option[Command]] = {
            val lastQwr = packet.lastIndexWhere(_.exists(c => c.endpoint == endpoint && isQwr(c)))
            require(lastQwr >= 0, "seal: 包里没有同端点 QWR，RUN 会因空组被拒")
            val lane = ((lastQwr + 1) until packet.length).find(packet(_).isEmpty)
            require(lane.isDefined, "seal: QWR 之后没有空 lane 放 RUN")
            packet.updated(lane.get, Some(run(endpoint)))
        }

        private var cycleNo = 0

        def cycle(offered: Vector[Option[Command]] = empty,
                  ready: Vector[Boolean] = Vector(false, false, false)): Vector[Boolean] = {
            cycleNo += 1
            for (i <- 0 until cfg.instructionLanes) {
                dut.io.inst(i).valid.poke(offered(i).nonEmpty.B)
                dut.io.inst(i).bits.inst.poke(offered(i).map(_.inst).getOrElse(BigInt(0)).U)
                dut.io.inst(i).bits.pc.poke(offered(i).map(_.pc).getOrElse(BigInt(0)).U)
                dut.io.inst(i).bits.source.poke(offered(i).map(_.source).getOrElse(0).U)
                dut.io.regRead(2 * i).valid.poke(pending(i).exists(_.rs1Valid).B)
                dut.io.regRead(2 * i).bits.poke(pending(i).map(_.rs1).getOrElse(BigInt(0)).U)
                dut.io.regRead(2 * i + 1).valid.poke(pending(i).exists(_.rs2Valid).B)
                dut.io.regRead(2 * i + 1).bits.poke(pending(i).map(_.rs2).getOrElse(BigInt(0)).U)
            }
            for (s <- 0 until cfg.numSources) dut.io.srcAllow(s).poke(srcAllow(s).U)
            for (q <- 0 until 2) dut.io.qCap(q).poke(cap(q).U)
            ports.zip(ready).foreach { case (port, value) => port.ready.poke(value.B) }
            dut.io.qrdUsed.poke(qrdUsed.U)
            slaves.foreach(_.pre())

            for (e <- 0 until 3) {
                val port = ports(e)
                val head = if (e == 2) sched.headOption else expect(e).lift(deqIdx(e))
                val snapshot = port.bits.map { lane =>
                    (lane.valid.peek().litToBoolean, lane.bits.inst.peek().litValue,
                        lane.bits.rs1.peek().litValue, lane.bits.rs2.peek().litValue)
                }.toVector
                val presenting = port.valid.peek().litToBoolean
                lastPresented = lastPresented.updated(e, presenting)
                withClue(s"cycle=$cycleNo port=$e ") {
                    if (presenting) {
                        withClue("队头必须是模型里下一项 ") { head.isDefined shouldBe true }
                        head.get.zip(snapshot).zipWithIndex.foreach { case ((command, lane), i) =>
                            val actual = (lane._2, lane._3, lane._4)
                            withClue(s"lane=$i expected=${command.map(_.payload)} actual=$actual ") {
                                lane._1 shouldBe command.nonEmpty
                                command.foreach(c => actual shouldBe c.payload)
                            }
                        }
                    }
                }
                if (presenting && !ready(e)) {
                    held(e).foreach(previous => snapshot shouldBe previous)
                    held = held.updated(e, Some(snapshot))
                } else {
                    held = held.updated(e, None)
                }
                lastMask = lastMask.updated(e, snapshot.map(_._1))
                lastOutput = lastOutput.updated(e,
                    snapshot.collect { case (true, inst, rs1, rs2) => (inst, rs1, rs2) })
            }

            val fires = Vector(0, 1, 2).map(e => ports(e).valid.peek().litToBoolean && ready(e))

            // Legality and openGroup fold in lane order, exactly like the RTL chain.
            val causes = Array.fill(cfg.instructionLanes)(QueenTrapCause.none)
            val accepted = Array.fill(cfg.instructionLanes)(false)
            val deniedArr = Array.fill(cfg.instructionLanes)(false)
            var gOpen = gemmOpen
            var dOpen = dmaOpen
            var qrdCnt = 0
            val pendingSched = pending.exists(_.exists(_.endpoint == 3))
            val schedNext = sched.size + (if (pendingSched) 1 else 0) - (if (fires(2)) 1 else 0)
            val schedReady = schedNext < 1
            for (i <- 0 until cfg.instructionLanes) {
                offered(i).foreach { c => causes(i) = illegalCause(c, gOpen, dOpen) }
                val blocked = (0 to i).exists(j => offered(j).nonEmpty && causes(j) != 0)
                val isQrd = offered(i).exists(c => ((c.inst >> 12) & 7).toInt == 2)
                val qrdRoom = qrdUsed + qrdCnt + (if (isQrd) 1 else 0) <= cfg.qrdDepth
                val deny = offered(i).exists { c =>
                    val allow = srcAllow.lift(c.source).getOrElse(BigInt(0))
                    c.endpoint match {
                        case 0 => (allow & 1) == 0 || cap(0) == 0
                        case 1 => (allow & 2) == 0 || cap(1) == 0
                        case _ => false
                    }
                }
                deniedArr(i) = deny
                // 队列准入受 itemQ 深度与容量限制，由 DUT 决定；这里只钉住非法/阻塞/QRD 上限。
                val canAccept = offered(i).nonEmpty && !blocked && (!isQrd || qrdRoom) &&
                    (deny || (offered(i).get.endpoint match {
                        case 3 => schedReady
                        case 2 => false
                        case _ => true
                    }))
                val fire = canAccept && dut.io.inst(i).ready.peek().litToBoolean
                withClue(s"cycle=$cycleNo lane=$i cause=${causes(i)} blocked=$blocked deny=$deny ") {
                    if (offered(i).nonEmpty && !canAccept) dut.io.inst(i).ready.expect(false.B)
                    dut.io.qrdAlloc(i).valid.expect((fire && isQrd).B)
                }
                accepted(i) = fire
                if (fire) {
                    val c = offered(i).get
                    val funct3 = ((c.inst >> 12) & 7).toInt
                    val isQwrInst = funct3 == 0 || funct3 == 1
                    val isRun = funct3 == 3 && ((c.inst >> 26) & 15).toInt == 9
                    if (c.endpoint == 0 && !deny) {
                        gOpen = if (isQwrInst) true else if (isRun) false else gOpen
                    }
                    if (c.endpoint == 1 && !deny) {
                        dOpen = if (isQwrInst) true else if (isRun) false else dOpen
                    }
                    if (isQrd) {
                        qrdCnt += 1
                        val exp = (c.pc, ((c.inst >> 7) & 31).toInt,
                            if (c.endpoint == 3) 2 else c.endpoint)
                        val act = (dut.io.qrdAlloc(i).bits.pc.peek().litValue,
                            dut.io.qrdAlloc(i).bits.rdIndex.peek().litValue.toInt,
                            dut.io.qrdAlloc(i).bits.source.peek().litValue.toInt)
                        withClue(s"cycle=$cycleNo lane=$i qrdAlloc ") {
                            act shouldBe exp
                            dut.io.qrdAlloc(i).bits.dummy.expect(deny.B)
                        }
                        allocs = allocs :+ exp
                    }
                }
            }
            gemmOpen = gOpen
            dmaOpen = dOpen
            for (k <- 0 until 2) {
                val exp = (0 until cfg.instructionLanes).exists(i =>
                    accepted(i) && deniedArr(i) && offered(i).exists(_.endpoint == k))
                withClue(s"cycle=$cycleNo srcFault=$k ") { dut.io.srcFault(k).expect(exp.B) }
            }

            val firstIllegal = (0 until cfg.instructionLanes).find(i =>
                offered(i).nonEmpty && causes(i) != 0)
            withClue(s"cycle=$cycleNo trap ") {
                dut.io.trap.valid.expect(firstIllegal.nonEmpty.B)
                firstIllegal.foreach { i =>
                    dut.io.trap.bits.pc.expect(offered(i).get.pc.U)
                    dut.io.trap.bits.inst.expect(offered(i).get.inst.U)
                    dut.io.trap.bits.cause.expect(causes(i).U)
                }
            }
            if (firstIllegal.nonEmpty) trapCount += 1

            for (e <- 0 until 3) {
                if (fires(e)) {
                    val packet = if (e == 2) sched.head else expect(e)(deqIdx(e))
                    fired = fired.updated(e, fired(e) :+ packet)
                    outputCount += packet.flatten.size
                    if (e == 2) sched.dequeue() else deqIdx = deqIdx.updated(e, deqIdx(e) + 1)
                }
            }
            if (pending.exists(_.exists(_.endpoint == 0))) {
                expect = expect.updated(0, expect(0) :+ maskOf(pending, 0))
            }
            if (pending.exists(_.exists(_.endpoint == 1))) {
                expect = expect.updated(1, expect(1) :+ maskOf(pending, 1))
            }
            if (pendingSched) sched.enqueue(maskOf(pending, 2))
            sched.size should be <= 1
            for (e <- 0 until 2) {
                withClue(s"cycle=$cycleNo queue=$e ") {
                    (expect(e).size - deqIdx(e)) should be <= cap(e)
                }
            }
            // 越权 lane 被 accept 但直接丢弃，不进 pending，因而也不会入队。
            droppedCount += (0 until cfg.instructionLanes).count(i => accepted(i) && deniedArr(i))
            pending = offered.zip(accepted).zipWithIndex.map { case ((command, fire), i) =>
                if (fire && !deniedArr(i)) command else None
            }
            acceptedCount += accepted.count(identity)
            slaves.foreach(_.post())
            dut.clock.step()
            accepted.toVector
        }

        private def busy: Boolean = pending.exists(_.nonEmpty) || sched.nonEmpty ||
            (0 until 2).exists(e => deqIdx(e) < expect(e).size) || slaves.exists(_.busy)

        def drain(limit: Int = 1000): Unit = {
            var cycles = 0
            while (busy && cycles < limit) {
                cycle(ready = Vector(true, true, true))
                cycles += 1
            }
            cycles should be < limit
            pending.forall(_.isEmpty) shouldBe true
            sched.isEmpty shouldBe true
            for (e <- 0 until 2) deqIdx(e) shouldBe expect(e).size
            slaves.foreach(s => withClue("从口应已排空 ") { s.busy shouldBe false })
            withClue("idle 应覆盖在途写与在途读 ") {
                dut.io.idle.peek().litToBoolean shouldBe true
            }
            outputCount shouldBe acceptedCount - droppedCount
        }

        /** 队列准入不保证一拍收下，反复提供同一个包直到被接受。 */
        def push(packet: Vector[Option[Command]], ready: Vector[Boolean] = Vector(true, true, true),
                 limit: Int = 400): Vector[Boolean] = {
            var accepted = Vector.fill(cfg.instructionLanes)(false)
            var n = 0
            while (!accepted.exists(identity) && n < limit) {
                accepted = cycle(packet, ready)
                n += 1
            }
            withClue(s"push 超过 $limit 拍仍未被接受 ") {
                accepted.exists(identity) shouldBe true
            }
            accepted
        }

        /** 空转直到端点 e 的出口在本拍 presenting；ready 保持 false，故不消费。 */
        def awaitHead(e: Int, limit: Int = 200): Unit = {
            var n = 0
            cycle()
            while (!lastPresented(e) && n < limit) { cycle(); n += 1 }
            lastPresented(e) shouldBe true
        }
    }

    behavior of "QueenDsaDecoder"

    it should "keep sparse lane masks and input batch boundaries in each queue item" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.push(d.seal(d.offer(0 -> write2(0, 1), 2 -> write2(0, 2)), 0)) shouldBe
                Vector(true, false, true, true)
            d.push(d.seal(d.offer(1 -> write2(0, 3)), 0)) shouldBe
                Vector(false, true, true, false)
            d.drain()
            d.fired(0).map(_.map(_.nonEmpty)) shouldBe Vector(
                Vector(true, false, true, true), Vector(false, true, true, false))
            // 两项各占一个槽位，地址按提交序递增。
            d.slaves(0).aws shouldBe Vector(d.base(0), d.base(0) + 64)
            d.slaves(0).ars shouldBe Vector(d.base(0), d.base(0) + 64)
        }
    }

    it should "pair back-to-back instructions with next-cycle operands on the same lane" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            for ((endpoint, index) <- Vector(0, 1, 3, 0, 1, 3).zipWithIndex) {
                val packet = d.offer(2 -> write2(endpoint, 100 + index))
                if (endpoint == 3) {
                    d.push(packet) shouldBe Vector(false, false, true, false)
                } else {
                    d.push(d.seal(packet, endpoint)) shouldBe Vector(false, false, true, true)
                }
            }
            d.drain()
            d.fired(0).map(_.flatten.size) shouldBe Vector(2, 2)
            d.fired(1).map(_.flatten.size) shouldBe Vector(2, 2)
            d.fired(2).map(_.flatten.size) shouldBe Vector(1, 1)
        }
    }

    it should "enqueue four commands per endpoint and preserve operands and lane order" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            for ((endpoint, tag) <- Vector(0 -> 0, 1 -> 100, 3 -> 200)) {
                val packet = d.offer((0 until 3).map(i => i -> write2(endpoint, tag + i)): _*)
                if (endpoint == 3) {
                    d.push(packet) shouldBe Vector(true, true, true, false)
                } else {
                    d.push(d.seal(packet, endpoint)) shouldBe Vector(true, true, true, true)
                }
            }
            d.drain()
            d.fired.map(_.size) shouldBe Vector(1, 1, 1)
            d.fired(0).head.flatten.size shouldBe 4
            d.fired(1).head.flatten.size shouldBe 4
            d.fired(2).head.flatten.size shouldBe 3
        }
    }

    it should "keep DMA and SCHED flowing while the GEMM queue is full" in {
        val cfg = QueenConfig(cmdRingDepth = 4)
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cap = Vector(2, 2)
            d.setCap()
            var blocked = false
            var n = 0
            while (!blocked && n < 40) {
                val packet = d.offer((0 until 3).map(i => i -> write2(0, n * 4 + i)): _*)
                blocked = !d.cycle(d.seal(packet, 0), Vector(false, false, false))(0)
                n += 1
            }
            blocked shouldBe true
            // GEMM 队列满只钉住自己：DMA 与 SCHED 仍各按自己的容量放行。
            d.cycle(d.offer(0 -> write2(0, 20), 1 -> write2(1, 30), 2 -> run(1),
                3 -> write2(3, 40)), Vector(false, false, false)) shouldBe
                Vector(false, true, true, true)
            d.drain()
            d.fired(1).map(_.flatten.size) shouldBe Vector(2)
        }
    }

    it should "keep GEMM flowing while DMA is backpressured" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            val holdDma = Vector(true, false, false)
            d.push(d.seal(d.offer(0 -> write2(1, 1)), 1), holdDma)
            d.push(d.seal(d.offer(0 -> write2(0, 2)), 0), holdDma)
            d.push(d.seal(d.offer(0 -> write2(1, 3)), 1), holdDma)
            d.push(d.seal(d.offer(0 -> write2(0, 4)), 0), holdDma)
            // DMA 一直不 ready，GEMM 仍须排空自己的队列。
            var n = 0
            while (d.fired(0).isEmpty && n < 200) {
                d.cycle(ready = holdDma)
                n += 1
            }
            d.fired(0).map(_.flatten.size) shouldBe Vector(2)
            d.fired(1) shouldBe empty
            d.drain()
            d.fired(1).map(_.flatten.size) shouldBe Vector(2, 2)
        }
    }

    it should "hold the full output batch stable while new commands arrive" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.push(d.seal(d.offer(0 -> write2(0, 1), 2 -> write2(0, 2)), 0)) shouldBe
                Vector(true, false, true, true)
            d.awaitHead(0)
            d.lastOutput(0).size shouldBe 3
            val heldMask = d.lastMask(0)
            // 出口被钉住时新命令照常入队。
            d.push(d.seal(d.offer(0 -> write2(0, 3)), 0), Vector(false, false, false)) shouldBe
                Vector(true, true, false, false)
            d.cycle()
            d.lastMask(0) shouldBe heldMask
            d.drain()
            d.fired(0).map(_.flatten.size) shouldBe Vector(3, 2)
        }
    }

    it should "package source channels without decoding the instruction's operand requirements" in {
        val cfg = QueenConfig()
        val commands = Vector(
            Command(qwr1(0, 0x321), rs1 = 55, rs1Valid = true),
            Command(qrd(1, 0x123, rd = 5)),
            control(0, 0, hasRs1 = false),
            control(1, 0, rs1 = 3),
            control(1, 1, rs1 = 0x55, aux = 31),
            control(0, 2, rs1 = 1234, aux = 7),
            control(3, 3, aux = 6, hasRs1 = false),
            control(3, 3, rs1 = 2222, aux = 3),
            control(3, 4, rs1 = 0x88, aux = 5, bit25 = 1),
            control(0, 5, rs1 = 0x12345678),
            control(0, 6, rs1 = 0x1000, rs2 = 0x87654321L, hasRs2 = true),
            control(1, 8, rs1 = 0x2000, rs2 = 0x42, aux = 2, hasRs2 = true),
            write2(0, 100).copy(rs1Valid = false, rs2Valid = false),
            control(3, 5, rs1 = 0x99),
            control(1, 2, rs1 = 7, aux = 1)
        )
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            var index = 0
            var cycles = 0
            // Back-to-back SCHED commands need a retry because the scheduler stage holds one entry.
            while (index < commands.length && cycles < 800) {
                val c = commands(index)
                var packet = d.offer(1 -> c)
                // 队列项要带提交边界：lane 0 先放一条 QWR2，lane 3 收一条 RUN。
                if (c.endpoint != 3) {
                    packet = packet.updated(0, Some(write2(c.endpoint, 0x7f)))
                        .updated(3, Some(run(c.endpoint)))
                }
                if (d.cycle(packet, Vector(true, true, true)).exists(identity)) index += 1
                cycles += 1
            }
            index shouldBe commands.length
            d.trapCount shouldBe 0
            d.drain()
        }
    }

    it should "report the earliest illegal lane and hold back every later lane" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cycle(d.offer(0 -> write2(0, 1), 1 -> run(0),
                2 -> Command(0x0c, pc = BigInt("1000", 16)), 3 -> write2(0, 2))) shouldBe
                Vector(true, true, false, false)
            d.cycle(d.offer(0 -> Command(qctrl(3, 0), pc = BigInt("2000", 16)),
                1 -> Command(0x0c, pc = BigInt("3000", 16)))) shouldBe Vector(false, false, false, false)
            d.cycle(d.offer(0 -> write2(0, 3), 1 -> write2(0, 4), 2 -> run(0))) shouldBe
                Vector(true, true, true, false)
            d.trapCount shouldBe 2
            d.drain()
        }
    }

    it should "reject reserved encodings, endpoint violations and empty-group RUN" in {
        val cfg = QueenConfig()
        val illegal = Vector(
            Command(0x0c),
            Command(qwr2(0, 1) | (BigInt(4) << 12)),
            Command(qwr2(0, 63)),
            Command(qwr2(0, 1, rsv = 1)),
            Command(qwr1(0, 5, rsv = 1)),
            Command(qrd(0, 5, rd = 1, rsv = 1)),
            Command(qctrl(0, 7)),
            Command(qctrl(0, 10)),
            Command(qwr1(2, 0)),
            Command(qwr2(2, 0)),
            Command(qrd(2, 0, 1)),
            Command(qctrl(2, 4)),
            Command(qctrl(2, 9)),
            Command(qctrl(3, 0)),
            Command(qctrl(3, 1)),
            Command(qctrl(3, 2)),
            Command(qctrl(3, 6)),
            Command(qctrl(3, 8)),
            Command(qctrl(3, 9)),
            Command(qctrl(0, 5, bit25 = 1)),
            Command(qctrl(3, 3, bit25 = 1)),
            Command(qctrl(3, 8, bit25 = 1)),
            Command(qctrl(0, 0, bit25 = 1)),
            Command(qctrl(0, 1, bit25 = 1)),
            Command(qctrl(1, 2, bit25 = 1)),
            Command(qctrl(3, 6, bit25 = 1)),
            Command(qctrl(0, 9, bit25 = 1)),
            Command(qctrl(0, 0, aux = 1)),
            Command(qctrl(3, 6, aux = 1)),
            Command(qctrl(0, 5, aux = 1)),
            Command(qctrl(0, 2, aux = 8)),
            Command(qctrl(3, 3, aux = 8)),
            Command(qctrl(3, 8, aux = 4)),
            Command(qctrl(0, 9)),
            Command(qctrl(0, 9, aux = 1))
        )
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            illegal.foreach { c =>
                withClue(s"inst=${c.inst.toString(16)} ") {
                    d.cycle(d.offer(0 -> c), Vector(true, true, true)) shouldBe
                        Vector(false, false, false, false)
                }
            }
            d.trapCount shouldBe illegal.size
            d.acceptedCount shouldBe 0
            d.drain()
        }
    }

    it should "track openGroup per endpoint and accept a same-packet QWR then RUN" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            // 空组里的 RUN 仍然非法。
            d.cycle(d.offer(0 -> run(0)), Vector(true, true, true)) shouldBe
                Vector(false, false, false, false)
            d.push(d.offer(0 -> write2(0, 1), 1 -> run(0))) shouldBe
                Vector(true, true, false, false)
            d.push(d.offer(0 -> write2(0, 2), 1 -> run(0, rs1 = 0x12))) shouldBe
                Vector(true, true, false, false)
            // 上一条 RUN 关掉了 GEMM 的组。
            d.cycle(d.offer(0 -> run(0)), Vector(true, true, true)) shouldBe
                Vector(false, false, false, false)
            // GEMM 关组不影响 DMA 的组。
            d.cycle(d.offer(0 -> run(1)), Vector(true, true, true)) shouldBe
                Vector(false, false, false, false)
            d.push(d.offer(0 -> write2(1, 3), 1 -> run(1, rs1 = 0x34))) shouldBe
                Vector(true, true, false, false)
            d.push(d.offer(0 -> write2(0, 4), 1 -> run(0, rs1 = 0x56))) shouldBe
                Vector(true, true, false, false)
            // 非法 lane 挡住后面的 QWR，RUN 看到的仍是空组。
            d.cycle(d.offer(0 -> Command(0x0c), 1 -> write2(0, 5), 2 -> run(0)),
                Vector(true, true, true)) shouldBe Vector(false, false, false, false)
            d.drain()
        }
    }

    for ((lanes, depth) <- Vector(4 -> 2, 4 -> 3, 4 -> 8, 1 -> 2)) {
        it should s"match an ordered memory queue model with $lanes lanes and cap $depth" in {
            val cfg = QueenConfig(instructionLanes = lanes, cmdRingDepth = depth)
            simulate(new QueenDsaDecoder(cfg)) { dut =>
                val d = new Driver(dut, cfg)
                d.cap = Vector(depth, depth)
                d.setCap()
                val rng = new Random(100 + depth + lanes)
                var tag = 1000
                for (_ <- 0 until 300) {
                    val endpoint = Vector(0, 1, 3)(rng.nextInt(3))
                    tag += 1
                    val packet = if (lanes == 1) {
                        // 单 lane 装不下 QWR+RUN，用 QRD 充当提交边界。
                        d.offer(0 -> Command(qrd(endpoint, 0x40, rd = 1)))
                    } else {
                        val body = (0 until lanes - 1).map { i =>
                            if (i == 0 || rng.nextInt(4) != 0) Some(write2(endpoint, tag + i))
                            else Option.empty[Command]
                        }.toVector :+ Option.empty[Command]
                        // lane 0 必是 QWR2，故末尾的 RUN 一定看到已打开的组。
                        body.updated(lanes - 1,
                            Some(if (endpoint == 3) write2(3, tag) else run(endpoint)))
                    }
                    var n = 0
                    while (!d.cycle(packet, Vector.fill(3)(rng.nextBoolean()))
                        .exists(identity) && n < 400) n += 1
                }
                d.drain()
                for (e <- 0 until 2) {
                    d.slaves(e).aws.foreach { addr =>
                        withClue(s"queue=$e addr=${addr.toString(16)} ") {
                            ((addr - d.base(e)) % 64) shouldBe BigInt(0)
                            ((addr - d.base(e)) / 64).toInt should be < depth
                        }
                    }
                }
            }
        }
    }

    it should "reject a command queue shallower than two slots" in {
        an[IllegalArgumentException] should be thrownBy QueenConfig(cmdRingDepth = 1)
        an[IllegalArgumentException] should be thrownBy QueenConfig(cmdRingDepth = 0)
    }

    private def readCmd(endpoint: Int, addr: Int, rd: Int, pc: BigInt) =
        Command(qrd(endpoint, addr, rd), pc = pc)

    it should "allocate QRD entries in lane order and map SCHED to source 2" in {
        val cfg = QueenConfig(qrdDepth = 2)
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            val reads = Vector(readCmd(3, 0x40, 1, 0x100), readCmd(0, 0x10, 2, 0x104),
                readCmd(1, 0x20, 3, 0x108), readCmd(3, 0x6c, 4, 0x10c))
            d.cycle(d.offer(reads.zipWithIndex.map { case (c, i) => i -> c }: _*),
                Vector(true, true, true)) shouldBe Vector(true, true, false, false)
            // SCHED 暂存正被上一拍的 SCHED 读占用，故第三条要再等一拍。
            d.cycle(d.offer(2 -> reads(2)), Vector(true, true, true)) shouldBe
                Vector(false, false, true, false)
            d.cycle(d.offer(3 -> reads(3)), Vector(true, true, true)) shouldBe
                Vector(false, false, false, true)
            d.allocs shouldBe Vector((BigInt(0x100), 1, 2), (BigInt(0x104), 2, 0),
                (BigInt(0x108), 3, 1), (BigInt(0x10c), 4, 2))
            d.drain()
        }
    }

    it should "hold back only the QRD lanes when the in-flight table is full" in {
        val cfg = QueenConfig(qrdDepth = 2)
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.qrdUsed = 2
            d.cycle(d.offer(0 -> readCmd(0, 0x10, 1, 0x200), 1 -> write2(1, 7), 2 -> run(1)),
                Vector(true, true, true)) shouldBe Vector(false, true, true, false)
            d.allocs shouldBe empty
            d.qrdUsed = 1
            d.cycle(d.offer(0 -> readCmd(0, 0x10, 1, 0x200)), Vector(true, true, true)) shouldBe
                Vector(true, false, false, false)
            d.allocs shouldBe Vector((BigInt(0x200), 1, 0))
            d.drain()
        }
    }

    it should "reject a QRD table shallower than one entry" in {
        an[IllegalArgumentException] should be thrownBy QueenConfig(qrdDepth = 0)
    }

    it should "drop lanes whose source mask forbids the endpoint and raise srcFault" in {
        val cfg = QueenConfig(numSources = 2)
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.srcAllow = Vector(BigInt(1), BigInt(2))
            // 来源 0 只许 GEMM，来源 1 只许 DMA；越权 lane 照常 accept 但不入队。
            d.cycle(d.offer(0 -> write2(0, 1), 1 -> write2(1, 2),
                2 -> write2(0, 3).copy(source = 1), 3 -> run(0)),
                Vector(true, true, true)) shouldBe Vector(true, true, true, true)
            d.droppedCount shouldBe 2
            d.drain()
            d.fired(0).map(_.flatten.size) shouldBe Vector(2)
            d.fired(1) shouldBe empty
        }
    }

    it should "treat a zero-capacity queue as a source violation" in {
        val cfg = QueenConfig()
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.cap = Vector(0, cfg.cmdRingDepth)
            d.cycle(d.offer(0 -> write2(0, 1), 1 -> write2(1, 2), 2 -> run(1)),
                Vector(true, true, true)) shouldBe Vector(true, true, true, false)
            d.droppedCount shouldBe 1
            // 被丢弃的 QWR 没有开组，同端点的 RUN 只能按空组被拦下。
            d.cycle(d.offer(0 -> run(0)), Vector(true, true, true)) shouldBe
                Vector(false, false, false, false)
            d.trapCount shouldBe 1
            d.drain()
            d.fired(0) shouldBe empty
            d.fired(1).map(_.flatten.size) shouldBe Vector(2)
        }
    }

    it should "answer a denied QRD with a dummy allocation" in {
        val cfg = QueenConfig(numSources = 2)
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            d.srcAllow = Vector(BigInt(2), BigInt(2))
            d.cycle(d.offer(0 -> readCmd(0, 0x10, 3, 0x300).copy(source = 1)),
                Vector(true, true, true)) shouldBe Vector(true, false, false, false)
            d.allocs shouldBe Vector((BigInt(0x300), 3, 0))
            d.droppedCount shouldBe 1
            // 被丢弃的 lane 仍占着 pending 一拍，多走一拍才看得到 idle。
            d.cycle(d.empty, Vector(true, true, true))
            d.drain()
            d.fired(0) shouldBe empty
        }
    }

    it should "deny a source id outside the configured source count" in {
        val cfg = QueenConfig(numSources = 3)
        simulate(new QueenDsaDecoder(cfg)) { dut =>
            val d = new Driver(dut, cfg)
            // 3 个来源只需 2 位编号，source=3 越界，按全 0 掩码处理。
            d.cycle(d.offer(0 -> write2(0, 1).copy(source = 3),
                1 -> write2(0, 2).copy(source = 2), 2 -> run(0).copy(source = 2)),
                Vector(true, true, true)) shouldBe Vector(true, true, true, false)
            d.droppedCount shouldBe 1
            d.drain()
            d.fired(0).map(_.flatten.size) shouldBe Vector(2)
        }
    }
}

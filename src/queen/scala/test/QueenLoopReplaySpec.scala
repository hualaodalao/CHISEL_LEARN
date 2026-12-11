import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class QueenLoopReplaySpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val Gemm = 0
    private val Dma = 1
    private val GemmBase = 0x300
    private val DmaBase = 0x340

    private case class Cmd(inst: BigInt, rs1: BigInt = 0, rs2: BigInt = 0) {
        def funct3: Int = ((inst >> 12) & 7).toInt
        def cmd: Int = ((inst >> 26) & 15).toInt
        def addr: Int = ((inst >> 20) & 1023).toInt
    }

    private def qwr1(ep: Int, addr: Int, data: BigInt) =
        Cmd((BigInt(ep) << 30) | (BigInt(addr) << 20) | (BigInt(1) << 15) |
            (BigInt(1) << 12) | 0x0b, data, 0)

    private def qrd(ep: Int, addr: Int, rd: Int = 1) =
        Cmd((BigInt(ep) << 30) | (BigInt(addr) << 20) | (BigInt(2) << 12) |
            (BigInt(rd) << 7) | 0x0b, 0, 0)

    private def qctrl(ep: Int, cmd: Int, aux: Int = 0, rs1: BigInt = 0, rs2: BigInt = 0,
                      set: Boolean = false) =
        Cmd((BigInt(ep) << 30) | (BigInt(cmd) << 26) | (BigInt(if (set) 1 else 0) << 25) |
            (BigInt(1) << 15) | (BigInt(aux) << 7) | (BigInt(3) << 12) | 0x0b, rs1, rs2)

    private class Driver(dut: QueenLoopReplay, cfg: QueenConfig) {
        private val lanes = cfg.instructionLanes
        var beats = Vector.empty[Vector[Cmd]]
        var resps = Vector.empty[(BigInt, Boolean)]
        var syncResps = Vector.empty[(BigInt, Boolean)]
        var syncFeed = Vector.empty[(BigInt, Boolean)]
        private var outstanding = 0
        var wrErrs = 0
        var loopErrs = Vector.empty[Int]
        var devPending = false
        var abort = false
        var flushing = false
        var outReady = true
        var respReady = true
        private var cycleNo = 0

        dut.io.in.valid.poke(false.B)
        dut.io.in.bits.foreach { l =>
            l.valid.poke(false.B); l.bits.inst.poke(0.U)
            l.bits.rs1.poke(0.U); l.bits.rs2.poke(0.U)
        }
        dut.io.syncResp.valid.poke(false.B)
        dut.io.syncResp.bits.data.poke(0.U)
        dut.io.syncResp.bits.err.poke(false.B)
        dut.io.resp.ready.poke(true.B)
        dut.io.out.ready.poke(true.B)
        dut.io.devPending.poke(false.B)
        dut.io.abort.poke(false.B)
        dut.io.flushing.poke(false.B)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def offer(commands: (Int, Cmd)*): Vector[Option[Cmd]] =
            commands.foldLeft(Vector.fill[Option[Cmd]](lanes)(None)) {
                case (v, (i, c)) => v.updated(i, Some(c))
            }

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
            dut.io.devPending.poke(devPending.B)
            dut.io.abort.poke(abort.B)
            dut.io.flushing.poke(flushing.B)
            dut.io.out.ready.poke(outReady.B)
            dut.io.resp.ready.poke(respReady.B)

            val inFire = offered.nonEmpty && !flushing && dut.io.in.ready.peek().litToBoolean

            val outValid = dut.io.out.valid.peek().litToBoolean
            if (outValid && outReady) {
                val beat = (0 until lanes).flatMap { j =>
                    if (dut.io.out.bits(j).valid.peek().litToBoolean)
                        Some(Cmd(dut.io.out.bits(j).bits.inst.peek().litValue,
                            dut.io.out.bits(j).bits.rs1.peek().litValue,
                            dut.io.out.bits(j).bits.rs2.peek().litValue))
                    else None
                }
                if (beat.nonEmpty) {
                    beats = beats :+ beat.toVector
                    outstanding += beat.count(_.funct3 == 2)
                }
            }

            // 设备只对已经下发的读回应答，否则会把在途计数冲成回绕值。
            val syncReady = dut.io.syncResp.ready.peek().litToBoolean
            val feed = if (syncReady && outstanding > 0 && syncFeed.nonEmpty) Some(syncFeed.head)
                else None
            dut.io.syncResp.valid.poke(feed.nonEmpty.B)
            feed.foreach { case (d, e) =>
                dut.io.syncResp.bits.data.poke(d.U)
                dut.io.syncResp.bits.err.poke(e.B)
                syncResps = syncResps :+ ((d, e))
                syncFeed = syncFeed.tail
                outstanding -= 1
            }

            if (dut.io.resp.valid.peek().litToBoolean && respReady) {
                resps = resps :+ ((dut.io.resp.bits.data.peek().litValue,
                    dut.io.resp.bits.err.peek().litToBoolean))
            }
            if (dut.io.wrErr.peek().litToBoolean) wrErrs += 1
            if (dut.io.loopErr.peek().litToBoolean) {
                loopErrs = loopErrs :+ dut.io.loopErrCode.peek().litValue.toInt
            }

            dut.clock.step()
            inFire
        }

        def send(commands: (Int, Cmd)*): Unit = {
            val packet = offer(commands: _*)
            var n = 0
            while (!cycle(Some(packet)) && n < 200) n += 1
            n should be < 200
        }

        def settle(max: Int = 200): Unit = {
            var n = 0
            while (!dut.io.idle.peek().litToBoolean && n < max) { cycle(); n += 1 }
            withClue(s"cycle=$cycleNo idle ") {
                dut.io.idle.peek().litToBoolean shouldBe true
            }
        }

        def active: Boolean = dut.io.active.peek().litToBoolean
        def iterLeft: BigInt = dut.io.iterLeft.peek().litValue
        def state: BigInt = dut.io.state.peek().litValue
    }

    private def withQueue(q: Int, cfg: QueenConfig = QueenConfig())(body: Driver => Unit): Unit =
        simulate(new QueenLoopReplay(cfg, q)) { dut => body(new Driver(dut, cfg)) }

    behavior of "QueenLoopReplay"

    it should "answer own-block reads locally and reject the other block and reserved offsets" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 5))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x03, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x40))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x09, 3))
            d.settle()
            d.wrErrs shouldBe 0
            d.loopErrs shouldBe empty
            d.beats shouldBe empty
            Vector(GemmBase + 0x00, GemmBase + 0x02, GemmBase + 0x03, GemmBase + 0x08,
                GemmBase + 0x09).foreach { a =>
                d.send(0 -> qrd(Gemm, a))
                d.settle()
            }
            d.resps shouldBe Vector((BigInt(5), false), (BigInt(2), false), (BigInt(1), false),
                (BigInt(0x40), false), (BigInt(3), false))
            // 另一条队列的块、保留段、只写寄存器：读回 err，不转发给设备。
            Vector(DmaBase + 0x00, GemmBase + 0x05, 0x380, GemmBase + 0x01).foreach { a =>
                d.send(0 -> qrd(Gemm, a))
                d.settle()
            }
            d.resps.takeRight(4) shouldBe Vector.fill(4)((BigInt(0), true))
            d.beats shouldBe empty
            d.wrErrs shouldBe 0
        }
    }

    it should "flag a write to the other block as wrErr and illegal offsets as loopErr" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, DmaBase + 0x00, 5))
            d.send(0 -> qwr1(Gemm, 0x380, 5))
            d.settle()
            d.wrErrs shouldBe 2
            d.loopErrs shouldBe empty
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 0))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x04, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x20, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x300))
            d.settle()
            d.loopErrs shouldBe Vector(0, 2, 2, 1)
            d.wrErrs shouldBe 2
            // 步进项未配置就 LOOP_START 判 3。
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x01, 1))
            d.settle()
            d.loopErrs.last shouldBe 3
            d.active shouldBe false
            d.beats shouldBe empty
        }
    }

    it should "reject a raw slot that is not a QCTRL of this queue" in {
        withQueue(Dma) { d =>
            d.send(0 -> qwr1(Dma, DmaBase + 0x28, qctrl(Dma, 0).inst))
            d.send(0 -> qwr1(Dma, DmaBase + 0x2b, qctrl(Gemm, 1).inst))
            d.send(0 -> qwr1(Dma, DmaBase + 0x2e, qctrl(Dma, 10).inst))
            d.send(0 -> qwr1(Dma, DmaBase + 0x31, qwr1(Dma, 0, 1).inst))
            d.send(0 -> qwr1(Dma, DmaBase + 0x31, qctrl(Dma, 9, 1).inst))
            d.settle()
            d.loopErrs shouldBe Vector(4, 4, 4)
            d.send(0 -> qrd(Dma, DmaBase + 0x31))
            d.settle()
            d.resps.last shouldBe (qctrl(Dma, 9, 1).inst, false)
        }
    }

    it should "run the read-modify-write loop over the configured step entries" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x03, 0))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x40))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x09, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x0a, 0x44))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x0b, 10))
            d.settle()
            d.loopErrs shouldBe empty
            d.syncFeed = Vector((BigInt(0x100), false), (BigInt(0x200), false),
                (BigInt(0x300), false), (BigInt(0x400), false))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x01, 1))
            d.settle()
            d.loopErrs shouldBe empty
            d.syncResps.size shouldBe 4
            val flat = d.beats.flatten
            flat.size shouldBe 8
            flat.take(2).foreach(c => c.funct3 shouldBe 2)
            flat.take(2).map(_.addr) shouldBe Vector(0x40, 0x44)
            flat.slice(2, 4).foreach(c => c.funct3 shouldBe 1)
            flat.slice(2, 4).map(_.rs1) shouldBe Vector(BigInt(0x101), BigInt(0x20a))
            flat.slice(4, 6).map(_.addr) shouldBe Vector(0x40, 0x44)
            flat.slice(6, 8).map(_.rs1) shouldBe Vector(BigInt(0x301), BigInt(0x40a))
            d.iterLeft shouldBe BigInt(0)
            d.state shouldBe BigInt(0)
        }
    }

    it should "inject the raw slots in register order once per iteration" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x03, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x40))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x09, 0))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x28, qctrl(Gemm, 9, 1).inst))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x29, 0x1111))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x2a, 0x2222))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x2b, qctrl(Gemm, 0).inst))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x2c, 0x3333))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x2d, 0x4444))
            d.settle()
            d.loopErrs shouldBe empty
            d.syncFeed = Vector((BigInt(0x100), false), (BigInt(0x200), false))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x01, 1))
            d.settle()
            val flat = d.beats.flatten
            flat.size shouldBe 8
            flat.take(2).map(_.funct3) shouldBe Vector(2, 1)
            flat.slice(2, 4).map(_.inst) shouldBe
                Vector(qctrl(Gemm, 9, 1).inst, qctrl(Gemm, 0).inst)
            flat.slice(2, 4).map(_.rs1) shouldBe Vector(BigInt(0x1111), BigInt(0x3333))
            flat.slice(2, 4).map(_.rs2) shouldBe Vector(BigInt(0x2222), BigInt(0x4444))
            flat.slice(6, 8).map(_.inst) shouldBe
                Vector(qctrl(Gemm, 9, 1).inst, qctrl(Gemm, 0).inst)
        }
    }

    it should "refuse LOOP_START until the device side has drained and keep order" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x40))
            d.settle()
            d.devPending = true
            d.send(0 -> qwr1(Gemm, GemmBase + 0x01, 1))
            for (_ <- 0 until 4) d.cycle()
            d.active shouldBe false
            d.beats shouldBe empty
            d.devPending = false
            d.syncFeed = Vector((BigInt(0x100), false))
            d.settle()
            d.active shouldBe false
            d.beats.flatten.size shouldBe 2
        }
    }

    it should "abort on a read-back error and wait for the outstanding reads" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 2))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x40))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x0a, 0x44))
            d.settle()
            d.syncFeed = Vector((BigInt(0x100), true), (BigInt(0x200), false))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x01, 1))
            d.settle()
            d.loopErrs shouldBe Vector(6)
            // 读回出错后不再注入写相，但在途读必须排空才把响应归属还给指令流。
            d.beats.flatten.map(_.funct3) shouldBe Vector(2, 2)
            d.syncResps.size shouldBe 2
            d.active shouldBe false
            d.state shouldBe BigInt(0x4)
        }
    }

    it should "keep the loop block configuration across a flush" in {
        withQueue(Gemm) { d =>
            d.send(0 -> qwr1(Gemm, GemmBase + 0x00, 3))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x02, 1))
            d.send(0 -> qwr1(Gemm, GemmBase + 0x08, 0x40))
            d.settle()
            d.flushing = true
            d.cycle()
            d.flushing = false
            d.settle()
            Vector(GemmBase + 0x00, GemmBase + 0x02, GemmBase + 0x08).foreach { a =>
                d.send(0 -> qrd(Gemm, a))
                d.settle()
            }
            d.resps shouldBe Vector((BigInt(3), false), (BigInt(1), false),
                (BigInt(0x40), false))
        }
    }
}

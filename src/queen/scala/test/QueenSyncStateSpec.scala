import chisel3._
import chisel3.util._
import chisel3.simulator.HasSimulator
import chisel3.simulator.scalatest._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.util.Random

class QueenSyncStateSpec extends AnyFlatSpec with Matchers with ChiselSim {
    implicit val plainVerilator: HasSimulator = HasSimulator.simulators.verilator(
        verilatorSettings = svsim.verilator.Backend.CompilationSettings.default
    )

    private val cfg = QueenConfig()
    private val Mask32 = BigInt("ffffffff", 16)

    private case class Hw(group: Int = 0, mask: BigInt = 0, timeline: Int = 0,
                          isTimeline: Boolean = false, enable: Boolean = true)
    private case class Sw(isTimeline: Boolean = false, index: Int = 0, clr: Boolean = false,
                          assign: Boolean = false, data: BigInt = 0)

    private def s32(v: BigInt): BigInt = {
        val m = v & Mask32
        if (m >= (BigInt(1) << 31)) m - (BigInt(1) << 32) else m
    }

    private class Driver(dut: QueenSyncState) {
        private val events = Array.fill(cfg.eventGroupCount)(BigInt(0))
        private val timelines = Array.fill(cfg.timelineCount)(BigInt(0))
        var timelineErrs = Vector.empty[Int]

        private def pokeHw(port: Valid[QueenDsaCompletion], c: Option[Hw]): Unit = {
            port.valid.poke(c.nonEmpty.B)
            port.bits.swTag.poke(0.U); port.bits.hwTag.poke(0.U)
            port.bits.error.poke(false.B); port.bits.code.poke(0.U)
            port.bits.hwSignal.enable.poke(c.exists(_.enable).B)
            port.bits.hwSignal.isTimeline.poke(c.exists(_.isTimeline).B)
            port.bits.hwSignal.group.poke(c.map(_.group).getOrElse(0).U)
            port.bits.hwSignal.mask.poke(c.map(_.mask).getOrElse(BigInt(0)).U)
            port.bits.hwSignal.timeline.poke(c.map(_.timeline).getOrElse(0).U)
        }

        dut.io.completion.foreach(pokeHw(_, None))
        dut.io.sw.foreach { s =>
            s.valid.poke(false.B)
            s.isTimeline.poke(false.B)
            s.index.poke(0.U)
            s.clr.poke(false.B)
            s.assign.poke(false.B)
            s.data.poke(0.U)
        }
        dut.io.remote.valid.poke(false.B)
        dut.io.remote.bits.group.poke(0.U)
        dut.io.remote.bits.mask.poke(0.U)
        dut.io.clear.poke(false.B)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        def cycle(gemm: Option[Hw] = None, dma: Option[Hw] = None,
                  sw: Vector[Option[Sw]] = Vector.fill(3)(None),
                  vpu: Option[Hw] = None, remote: Option[(Int, BigInt)] = None,
                  clear: Boolean = false): Unit = {
            pokeHw(dut.io.completion(0), gemm)
            pokeHw(dut.io.completion(1), dma)
            pokeHw(dut.io.completion(2), vpu)
            for (i <- 0 until 3) {
                val s = dut.io.sw(i)
                val c = sw(i)
                s.valid.poke(c.nonEmpty.B)
                s.isTimeline.poke(c.exists(_.isTimeline).B)
                s.index.poke(c.map(_.index).getOrElse(0).U)
                s.clr.poke(c.exists(_.clr).B)
                s.assign.poke(c.exists(_.assign).B)
                s.data.poke(c.map(_.data).getOrElse(BigInt(0)).U)
            }
            dut.io.remote.valid.poke(remote.nonEmpty.B)
            dut.io.remote.bits.group.poke(remote.map(_._1).getOrElse(0).U)
            dut.io.remote.bits.mask.poke(remote.map(_._2).getOrElse(BigInt(0)).U)
            dut.io.clear.poke(clear.B)

            for (g <- 0 until cfg.eventGroupCount) dut.io.events(g).expect(events(g).U)
            for (t <- 0 until cfg.timelineCount) dut.io.timelines(t).expect(timelines(t).U)

            val hw = Seq(gemm, dma, vpu).flatten.filter(_.enable)
            val swSrc = sw.flatten

            val errs = Vector.newBuilder[Int]
            for (t <- 0 until cfg.timelineCount) {
                val hwInc = hw.count(c => c.isTimeline && c.timeline == t)
                val assigns = swSrc.filter(s => s.isTimeline && s.assign && (s.index & 7) == t)
                val incs = swSrc.count(s => s.isTimeline && !s.assign && (s.index & 7) == t)
                val rollback = assigns.exists(s => s32(s.data - timelines(t)) < 0)
                if (rollback || assigns.size > 1) errs += t
                timelines(t) =
                    if (assigns.size == 1 && !rollback) assigns.head.data & Mask32
                    else (timelines(t) + hwInc + incs) & Mask32
            }
            val errVec = errs.result()
            dut.io.timelineErr.expect(errVec.nonEmpty.B)
            dut.io.timelineErrId.expect(errVec.headOption.getOrElse(0).U)
            timelineErrs = timelineErrs ++ errVec

            for (g <- 0 until cfg.eventGroupCount) {
                val hwSet = hw.filter(c => !c.isTimeline && c.group == g)
                    .foldLeft(BigInt(0))(_ | _.mask)
                val hits = swSrc.filter(s => !s.isTimeline && s.index == g)
                val swSet = hits.filter(!_.clr).foldLeft(BigInt(0))(_ | _.data)
                val swClr = hits.filter(_.clr).foldLeft(BigInt(0))(_ | _.data)
                val remoteSet = remote.filter(_._1 == g).map(_._2).getOrElse(BigInt(0))
                events(g) = ((events(g) & ~swClr) | hwSet | swSet | remoteSet) & Mask32
            }
            if (clear) {
                for (g <- 0 until cfg.eventGroupCount) events(g) = BigInt(0)
                for (t <- 0 until cfg.timelineCount) timelines(t) = BigInt(0)
            }
            dut.clock.step()
        }

        def event(g: Int): BigInt = dut.io.events(g).peek().litValue
        def timeline(t: Int): BigInt = dut.io.timelines(t).peek().litValue
    }

    behavior of "QueenSyncState"

    it should "merge two same-cycle event completions within and across groups" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(gemm = Some(Hw(group = 5, mask = 0x0f)), dma = Some(Hw(group = 5, mask = 0xf0)))
            d.event(5) shouldBe BigInt(0xff)
            d.cycle(gemm = Some(Hw(group = 1, mask = 0x1)), dma = Some(Hw(group = 2, mask = 0x2)))
            d.event(1) shouldBe BigInt(1)
            d.event(2) shouldBe BigInt(2)
        }
    }

    it should "absorb a VPU completion alongside GEMM and DMA in one cycle" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(gemm = Some(Hw(group = 7, mask = 0x01)),
                dma = Some(Hw(group = 7, mask = 0x02)),
                vpu = Some(Hw(group = 7, mask = 0x04)))
            d.event(7) shouldBe BigInt(0x07)
            d.cycle(gemm = Some(Hw(isTimeline = true, timeline = 3)),
                dma = Some(Hw(isTimeline = true, timeline = 3)),
                vpu = Some(Hw(isTimeline = true, timeline = 3)))
            d.timeline(3) shouldBe BigInt(3)
        }
    }

    it should "keep set priority when software clear and hardware set hit one cycle" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(Some(Sw(index = 5, data = 0xff)), None, None))
            d.event(5) shouldBe BigInt(0xff)
            // 置位优先是逐位的：bit0..3 同拍被清又被置 ⟹ 保留；bit4..7 只被清 ⟹ 归零。
            d.cycle(gemm = Some(Hw(group = 5, mask = 0x0f)),
                sw = Vector(Some(Sw(index = 5, clr = true, data = 0xff)), None, None))
            d.event(5) shouldBe BigInt(0x0f)
            d.cycle(sw = Vector(Some(Sw(index = 5, clr = true, data = 0xff)), None, None))
            d.event(5) shouldBe BigInt(0)
        }
    }

    it should "keep a remote set against a same-cycle software clear and hardware set" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(Some(Sw(index = 9, data = 0xff)), None, None))
            d.event(9) shouldBe BigInt(0xff)
            // 远端只置位：与本地清零同拍时逐位取「置位优先」，与硬件置位按位或。
            d.cycle(gemm = Some(Hw(group = 9, mask = 0x0f)),
                sw = Vector(Some(Sw(index = 9, clr = true, data = 0xff)), None, None),
                remote = Some((9, BigInt(0x30))))
            d.event(9) shouldBe BigInt(0x3f)
            // 远端写 0 不改变任何位。
            d.cycle(remote = Some((9, BigInt(0))))
            d.event(9) shouldBe BigInt(0x3f)
            // 其它组不受影响。
            d.cycle(remote = Some((10, BigInt(0x1))))
            d.event(9) shouldBe BigInt(0x3f)
            d.event(10) shouldBe BigInt(1)
        }
    }

    it should "clear every group on flush even while a remote set arrives" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(remote = Some((3, BigInt(0x5))))
            d.event(3) shouldBe BigInt(5)
            d.cycle(remote = Some((3, BigInt(0x2))), clear = true)
            d.event(3) shouldBe BigInt(0)
        }
    }

    it should "add software and both hardware increments in one cycle" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(gemm = Some(Hw(isTimeline = true, timeline = 2)),
                dma = Some(Hw(isTimeline = true, timeline = 2)),
                sw = Vector(Some(Sw(isTimeline = true, index = 2)), None, None))
            d.timeline(2) shouldBe BigInt(3)
        }
    }

    it should "let an explicit assign win over a same-cycle hardware increment" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(Some(Sw(isTimeline = true, index = 1, assign = true, data = 10)),
                None, None))
            d.cycle(gemm = Some(Hw(isTimeline = true, timeline = 1)),
                sw = Vector(Some(Sw(isTimeline = true, index = 1, assign = true, data = 20)),
                    None, None))
            d.timeline(1) shouldBe BigInt(20)
        }
    }

    it should "suppress a rolling-back assign but still apply hardware increments" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(Some(Sw(isTimeline = true, index = 3, assign = true, data = 100)),
                None, None))
            d.cycle(gemm = Some(Hw(isTimeline = true, timeline = 3)),
                sw = Vector(Some(Sw(isTimeline = true, index = 3, assign = true, data = 50)),
                    None, None))
            d.timeline(3) shouldBe BigInt(101)
            d.timelineErrs shouldBe Vector(3)
            // 回绕后向前写是合法的：判据是 signed 距离而非无符号大小。
            d.cycle(sw = Vector(Some(Sw(isTimeline = true, index = 3, assign = true,
                data = BigInt("7ffffff0", 16))), None, None))
            d.cycle(sw = Vector(Some(Sw(isTimeline = true, index = 3, assign = true,
                data = BigInt("ffffff00", 16))), None, None))
            d.timeline(3) shouldBe BigInt("ffffff00", 16)
            d.cycle(sw = Vector(Some(Sw(isTimeline = true, index = 3, assign = true, data = 5)),
                None, None))
            d.timeline(3) shouldBe BigInt(5)
            d.timelineErrs.size shouldBe 1
        }
    }

    it should "ignore disabled signals and zero masks" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(gemm = Some(Hw(group = 7, mask = 0xff, enable = false)),
                dma = Some(Hw(isTimeline = true, timeline = 4, enable = false)))
            d.event(7) shouldBe BigInt(0)
            d.timeline(4) shouldBe BigInt(0)
            d.cycle(gemm = Some(Hw(group = 7, mask = 0)))
            d.event(7) shouldBe BigInt(0)
        }
    }

    it should "keep every endpoint's event write when three sources hit in one cycle" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(
                Some(Sw(index = 4, data = 0x01)),
                Some(Sw(index = 4, data = 0x02)),
                Some(Sw(index = 5, data = 0x04))))
            d.event(4) shouldBe BigInt(0x03)
            d.event(5) shouldBe BigInt(0x04)
            // 同组一个置位一个清零：逐位取置位优先，不丢任何一路。
            d.cycle(sw = Vector(
                Some(Sw(index = 4, clr = true, data = 0x01)),
                Some(Sw(index = 4, data = 0x10)),
                None))
            d.event(4) shouldBe BigInt(0x12)
        }
    }

    it should "add three endpoint increments on one timeline" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(
                Some(Sw(isTimeline = true, index = 6)),
                Some(Sw(isTimeline = true, index = 6)),
                Some(Sw(isTimeline = true, index = 6))))
            d.timeline(6) shouldBe BigInt(3)
            d.timelineErrs shouldBe empty
        }
    }

    it should "suppress two same-cycle explicit assigns to one timeline" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            d.cycle(sw = Vector(Some(Sw(isTimeline = true, index = 2, assign = true, data = 9)),
                None, None))
            d.timeline(2) shouldBe BigInt(9)
            d.cycle(gemm = Some(Hw(isTimeline = true, timeline = 2)),
                sw = Vector(
                    Some(Sw(isTimeline = true, index = 2, assign = true, data = 20)),
                    Some(Sw(isTimeline = true, index = 2, assign = true, data = 30)),
                    Some(Sw(isTimeline = true, index = 3, assign = true, data = 40))))
            // 冲突只抑制显式赋值（不静默取一条），硬件自增照常累加，与回退抑制同口径。
            d.timeline(2) shouldBe BigInt(10)
            d.timeline(3) shouldBe BigInt(40)
            d.timelineErrs shouldBe Vector(2)
        }
    }

    it should "match a software model under random five-source traffic" in {
        simulate(new QueenSyncState(cfg)) { dut =>
            val d = new Driver(dut)
            val rng = new Random(20261118)
            for (_ <- 0 until 500) {
                def hw: Option[Hw] =
                    if (rng.nextInt(3) == 0) None
                    else Some(Hw(group = rng.nextInt(32), mask = rng.nextInt(1 << 20),
                        timeline = rng.nextInt(8), isTimeline = rng.nextBoolean(),
                        enable = rng.nextInt(4) != 0))
                def swSrc: Option[Sw] =
                    if (rng.nextInt(3) == 0) None
                    else if (rng.nextBoolean())
                        Some(Sw(index = rng.nextInt(32), clr = rng.nextBoolean(),
                            data = rng.nextInt(1 << 20)))
                    else Some(Sw(isTimeline = true, index = rng.nextInt(8),
                        assign = rng.nextBoolean(), data = rng.nextInt(1 << 20)))
                val remote =
                    if (rng.nextInt(3) == 0) None
                    else Some((rng.nextInt(32), BigInt(rng.nextInt(1 << 20))))
                d.cycle(hw, hw, Vector(swSrc, swSrc, swSrc), hw, remote)
            }
            d.timelineErrs.nonEmpty shouldBe true
        }
    }
}

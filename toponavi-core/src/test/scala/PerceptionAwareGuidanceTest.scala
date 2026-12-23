import data.*
import enums.AttributeValue.StringValue
import enums.RouteEdgeCategory.{Climbing, Portal, Transport, Walking}
import enums.TPCCRelationship.{FRONT, LEFT, RIGHT}
import guidance.*
import guidance.GuidanceRemark.{AmbiguousTurn, AtomicPathExceedsVisionCutoff}
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import scala.jdk.CollectionConverters.*

@RunWith(classOf[JUnitRunner])
class PerceptionAwareGuidanceTest extends AnyFlatSpec with Matchers {
  private val floor = NavigationGraph("F")
  private val opaque = EdgeGuidanceMetadata(transparent = false)

  private def node(id: String, graph: NavigationGraph = floor): GlobalNode =
    GlobalNode(graph, TopoNode(id, Map("description" -> StringValue(s"At $id"))))

  private def walk(from: String, to: String, cost: Double = 1): RouteEdge =
    RouteEdge(node(from), node(to), cost, Walking, "Walk")

  private def line(ids: String, cap: Option[Double] = None): LinearSegment =
    LinearSegment("F", ids.map(_.toString).toList, cap)

  private def route(ids: String): Vector[RouteEdge] =
    ids.sliding(2).map(pair => walk(pair.head.toString, pair.last.toString)).toVector

  private def build(edges: Seq[RouteEdge], lines: Seq[LinearSegment] = Nil, hints: Seq[TurnHint] = Nil): NavigationGuidance = {
    val guidance = NavigationGuidanceBuilder.build(edges, GuidanceIndex.build(lines, hints))
    val flattened = guidance.legs.flatMap(_.edges)
    flattened.size shouldBe edges.size
    flattened.zip(edges).foreach { case (actual, selected) => actual should be theSameInstanceAs selected }
    guidance
  }

  private def walks(guidance: NavigationGuidance): Vector[WalkLeg] =
    guidance.legs.collect { case walk: WalkLeg => walk }

  private type Record = java.util.Map[String, Object]
  private def records(step: Record, key: String): Vector[Record] =
    step.get(key).asInstanceOf[java.util.List[Record]].asScala.toVector

  "Indexed guidance" should "produce identical boundaries in both outputs, preserving turns and indivisible edges" in {
    val edges = Vector(walk("A", "B", 3), walk("B", "C", 4), walk("C", "D", 6),
      walk("D", "E", 2).copy(guidance = opaque), walk("E", "F", 12), walk("F", "G"))
    val guidance = build(edges, List(line("ABCDEFG", Some(10))), List(TurnHint("F", "B", "A", true, "C", LEFT)))
    val legs = walks(guidance)
    legs.map(_.edges.size) shouldBe Vector(1, 2, 1, 1, 1)
    legs.flatMap(_.turnAtStart) shouldBe Vector(ResolvedTurn(LEFT, "B"))
    legs.flatMap(_.remarks) shouldBe Vector(AtomicPathExceedsVisionCutoff(12, 10))
    GuidanceTextRenderer.render(guidance, 28) shouldBe
      """5-step route · 28s (~0 min)
        |
        |Step 1 | Follow the corridor | F | 3s
        |  A → B
        |
        |Step 2 | [Turn LEFT] Follow the corridor | F | 10s
        |  B → C → D
        |
        |Step 3 | Follow the corridor | F | 2s
        |  D → E
        |
        |Step 4 | Follow the corridor | F | 12s
        |  E → F
        |
        |Step 5 | Follow the corridor | F | 1s
        |  F → G""".stripMargin

    val steps = GuidanceStepProjector.project(guidance).asScala
    steps.map(_.get("step")) shouldBe Vector(1, 2, 3, 4, 5)
    steps.map(_.get("costSeconds")) shouldBe Vector(3.0, 10.0, 2.0, 12.0, 1.0)
    steps.map(_.get("type")).distinct shouldBe Vector("WalkStraight")
    steps.map(s => records(s, "waypoints").map(_.get("nodeId")).mkString) shouldBe Vector("AB", "BCD", "DE", "EF", "FG")
    steps.filter(_.containsKey("turnAtNode")) shouldBe Vector(steps(1))
    steps(1).get("turnDirection") shouldBe "LEFT"
    steps(1).get("turnAtNode") shouldBe "B"
    steps.filter(_.containsKey("remarks")) shouldBe Vector(steps(3))
    records(steps(3), "remarks") shouldBe Vector(Map(
      "code" -> "ATOMIC_PATH_EXCEEDS_VISION_CUTOFF", "atomicCostSeconds" -> 12.0, "limitSeconds" -> 10.0
    ).asJava)
  }

  it should "apply strict shared caps independently of corridor identity and restart at the first excluded edge" in {
    val main = line("ABCDE", Some(20)).copy(name = Some(LinearPathName("Hall")))
    val shared = line("XBCY", Some(10))
    val junction = line("UBV", Some(1))
    for (order <- List(main, shared, junction).permutations) {
      val edges = route("ABCDE").map(_.copy(cost = 5))
      val legs = walks(build(edges, order))
      legs.map(_.costSeconds) shouldBe Vector(10, 10)
      legs.map(_.matchingCorridors.map(_.name)) shouldBe Vector.fill(2)(Set(main.name))
      val lowered = walks(build(edges.updated(0, edges.head.copy(cost = 6)), order))
      lowered.map(_.costSeconds) shouldBe Vector(6, 10, 5)
      val fresh = edges.take(2) ++ edges.drop(2).map(_.copy(cost = 6))
      walks(build(fresh, order)).map(_.costSeconds) shouldBe Vector(10, 12)
      val restarted = walks(build(route("ABCY").map(_.copy(cost = 4)), order))
      restarted.map(_.edges.size) shouldBe Vector(2, 1)
      restarted.last.matchingCorridors.map(_.name) shouldBe Set(None)
      val onlyShared = walks(build(edges.slice(1, 2), order)).head
      onlyShared.matchingCorridors.map(_.name) shouldBe Set(main.name, None)
    }
  }

  it should "keep one continuous occurrence across the entire leg and keep names out of matching and output" in {
    val name = Some(LinearPathName("Gallery"))
    val lines = List(line("ABC"), line("BCD")).map(_.copy(name = name))
    val edges = route("ABCD")
    val split = build(edges, lines)
    walks(split).map(_.edges.size) shouldBe Vector(2, 1)
    val renamed = build(edges, lines.map(_.copy(name = None)))
    walks(renamed).map(_.matchingCorridors.map(_.id)) shouldBe walks(split).map(_.matchingCorridors.map(_.id))
    GuidanceStepProjector.project(renamed) shouldBe GuidanceStepProjector.project(split)
    GuidanceTextRenderer.render(renamed, 3) shouldBe GuidanceTextRenderer.render(split, 3)

    val repeated = route("ABCBABC")
    walks(build(repeated, List(line("ABC")))).map(_.edges.size) shouldBe Vector(2, 2, 2)
    walks(build(repeated, List(line("ABCBABC")))).map(_.edges.size) shouldBe Vector(6)
    walks(build(route("DCBA"), List(line("ABCD")))).map(_.edges.size) shouldBe Vector(3)
  }

  it should "treat shortcuts and undeclared intermediate nodes as ordinary walking" in {
    val guidance = build(route("ACDEF"), List(line("ABCD"), line("DFG")))
    walks(guidance).map(_.edges.size) shouldBe Vector(1, 1, 2)
    walks(guidance).map(_.matchingCorridors.size) shouldBe Vector(0, 1, 0)
    walks(build(route("ABCDE"), List(line("ACE")))).map(_.edges.size) shouldBe Vector(4)
  }

  it should "use exact traversal costs, excluding dwell, and isolate even an opaque or oversized neighbor of a zero" in {
    val dwell = walk("A", "B", 24).copy(nodeDwellSeconds = 20)
    val oversized = walk("D", "E", 30.25).copy(nodeDwellSeconds = 20)
    val edges = Vector(dwell, walk("B", "C", 6), walk("C", "D", 0), oversized, walk("E", "F", 0),
      walk("F", "G", 0).copy(guidance = opaque), walk("G", "H", 0))
    val legs = walks(build(edges, List(line("ABCDEFGH", Some(10)))))
    legs.map(_.costSeconds) shouldBe Vector(30, 30.25, 0, 0, 0)
    legs.map(_.edges.size) shouldBe Vector(3, 1, 1, 1, 1)
    legs.flatMap(_.remarks) shouldBe Vector(AtomicPathExceedsVisionCutoff(10.25, 10))
  }

  it should "fit a decimal cutoff exactly while respecting a strictly higher traversal cost" in {
    val edges = Vector(walk("A", "B", 20.1).copy(nodeDwellSeconds = 20), walk("B", "C", 0.2))
    val limit = List(line("ABC", Some(0.3)))
    walks(build(edges, limit)).map(_.edges.size) shouldBe Vector(2)
    val above = Math.nextUp(0.3)
    val oversized = walks(build(List(walk("A", "B", above)), limit))
    oversized.flatMap(_.remarks) shouldBe Vector(AtomicPathExceedsVisionCutoff(above, 0.3))
  }

  it should "resolve a turn on either side of an isolated edge without a corridor, including FRONT" in {
    val edges = Vector(walk("A", "B"), walk("B", "C").copy(guidance = opaque), walk("C", "D"), walk("D", "E"))
    val hints = List(TurnHint("F", "A", "Z", true, "B", RIGHT), TurnHint("F", "B", "A", true, "C", FRONT),
      TurnHint("F", "C", "B", false, "D", RIGHT), TurnHint("F", "D", "X", true, "E", LEFT))
    val guidance = build(edges, hints = hints)
    val steps = GuidanceStepProjector.project(guidance).asScala
    steps.map(_.get("type")) shouldBe Vector.fill(3)("Walk")
    steps.map(s => Option(s.get("turnDirection"))) shouldBe Vector(None, Some("FRONT"), Some("LEFT"))
    steps.map(_.get("turnAtNode")) shouldBe Vector(null, "B", "C")
    walks(build(route("ABC"), hints = hints)).map(_.edges.size) shouldBe Vector(1, 1)
  }

  it should "orient the Trent turn from the actual approach and match only the declared outgoing edge" in {
    val anchor = "room_119_out"
    val ref = "room_120_out"
    val target = "toilet_2_out"
    val hall = LinearSegment("F", List("room_117_out", "room_118_out", anchor, ref), Some(1))
    val arrow = TurnHint("F", anchor, ref, false, target, LEFT)
    def turns(from: String, to: String) = {
      val route = Vector(walk(from, anchor), walk(anchor, to))
      walks(build(route, List(hall), List(arrow))).flatMap(_.turnAtStart)
    }
    turns("room_118_out", target) shouldBe Vector(ResolvedTurn(LEFT, anchor))
    turns(ref, target) shouldBe Vector(ResolvedTurn(RIGHT, anchor))
    turns("room_118_out", "room_119") shouldBe empty
    turns("room_119", target) shouldBe empty

    val edges = Vector(walk("room_117_out", "room_118_out"), walk("room_118_out", anchor), walk(anchor, target))
    val rearRef = arrow.copy(referenceNode = "room_117_out", invertFacing = true)
    val legs = walks(build(edges, List(hall), List(arrow, rearRef)))
    legs.size shouldBe 3
    legs.last.turnAtStart shouldBe Some(ResolvedTurn(LEFT, anchor))
    legs.last.remarks shouldBe empty
  }

  it should "retain a mandatory cut on conflicting directions and report both exceptions on an opaque edge" in {
    val hint = TurnHint("F", "B", "A", true, "C", LEFT)
    val conflict = List(hint, hint.copy(direction = RIGHT))
    for (hints <- conflict.permutations) {
      val legs = walks(build(route("ABCD"), hints = hints))
      legs.map(_.edges.size) shouldBe Vector(1, 2)
      legs.flatMap(_.remarks) shouldBe Vector(AmbiguousTurn)
      legs.flatMap(_.turnAtStart) shouldBe empty
    }
    val repeated = List(line("XABXC"))
    val arrow = hint.copy(referenceNode = "X")
    val edges = Vector(walk("A", "B"), walk("B", "C", 3).copy(guidance = opaque))
    val guidance = build(edges, repeated :+ line("BCD", Some(2)), List(arrow))
    val step = GuidanceStepProjector.project(guidance).get(1)
    step.containsKey("turnDirection") shouldBe false
    step.containsKey("turnAtNode") shouldBe false
    records(step, "remarks").map(_.get("code")) shouldBe Vector("AMBIGUOUS_TURN", "ATOMIC_PATH_EXCEEDS_VISION_CUTOFF")
  }

  it should "place the reference relative to the visited anchor when the anchor occurs twice" in {
    val hall = line("ABXCBY")
    val hint = TurnHint("F", "B", "X", false, "Z", LEFT)
    val first = walks(build(route("ABZ"), List(hall), List(hint)))
    val second = walks(build(route("CBZ"), List(hall), List(hint)))
    first.last.turnAtStart shouldBe Some(ResolvedTurn(LEFT, "B"))
    second.last.turnAtStart shouldBe Some(ResolvedTurn(RIGHT, "B"))
  }

  it should "never invent a destination at a cut through internal nodes" in {
    val x = "n_" + "a" * 32
    val y = "n_" + "b" * 32
    val edges = Vector(walk("A", "B"), walk("B", x, 2), walk(x, y, 3).copy(guidance = opaque), walk(y, "C"))
    val guidance = build(edges)
    val text = GuidanceTextRenderer.render(guidance, 7)
    text should not include "n_"
    text should include("Continue for 3s via B")
    val steps = GuidanceStepProjector.project(guidance).asScala
    steps.map(_.get("to")) shouldBe Vector("Continue for 3s", "Continue for 3s", "C (At C)")
    steps.map(_.get("from")) shouldBe Vector("A (At A)", "Current position", "Current position")
    records(steps.head, "waypoints").map(_.get("isIntermediate")) shouldBe Vector(false, true)
    records(steps(1), "waypoints") shouldBe empty
    steps(1).get("namedWaypoints") shouldBe List.empty.asJava
  }

  it should "reset orientation across discontinuities, graph changes and every non-walking traversal" in {
    val upstairs = NavigationGraph("Upper")
    val first = walk("A", "B")
    val last = walk("B", "C")
    val hint = TurnHint("F", "B", "A", true, "C", LEFT)
    for (category <- List(Transport, Climbing, Portal)) {
      val ride = RouteEdge(node("B"), node("B"), 5, category, "Ride")
      val guidance = build(Vector(first, ride, last), hints = List(hint))
      guidance.legs(1) shouldBe NonWalkingLeg(ride)
      walks(guidance).flatMap(_.turnAtStart) shouldBe empty
    }
    val other = last.copy(source = node("B", upstairs), target = node("C", upstairs))
    val separated = build(Vector(first, other, walk("X", "Y"), last), hints = List(hint, hint.copy(graphId = "Upper")))
    walks(separated).map(_.edges.size) shouldBe Vector.fill(4)(1)
    walks(separated).flatMap(_.turnAtStart) shouldBe empty

    val crossing = last.copy(target = node("C", upstairs))
    val crossed = build(Vector(first, crossing), List(line("ABC")), List(hint))
    walks(crossed).map(_.matchingCorridors.size) shouldBe Vector(1, 0)
    walks(crossed).flatMap(_.turnAtStart) shouldBe empty
  }

  it should "handle an empty plan without fabricating a step" in {
    val guidance = build(Nil)
    GuidanceTextRenderer.render(guidance, 0) shouldBe "No movement required."
    GuidanceStepProjector.project(guidance).isEmpty shouldBe true
  }
}

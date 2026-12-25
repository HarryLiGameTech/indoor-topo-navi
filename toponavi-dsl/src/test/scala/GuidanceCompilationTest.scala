import api.TopoNaviService
import compiler.{CompilationResult, CompilationWarning, TopoScriptCompiler}
import enums.AttributeValue.{DoubleValue, StringValue}
import enums.RoutePlanningPreferences.{MinimizeCustomData, MinimizeTime}
import enums.TPCCRelationship.LEFT
import guidance.{GuidanceRemark, ResolvedTurn, WalkLeg}
import navigation.{CustomRouteCost, CustomRouteObjective}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

class GuidanceCompilationTest extends AnyFunSuite with Matchers {
  private def project(body: String): Map[String, String] = Map(
    "configuration" -> "building-includes { submap Floor }",
    "Floor" -> s"""topo-map Floor() {
                  |  let params = {area = 1}
                  |  topo-node A
                  |  topo-node B
                  |  topo-node C
                  |  topo-node D
                  |  topo-node X
                  |  topo-node Y
                  |  $body
                  |}""".stripMargin
  )

  private def compile(files: Map[String, String], directory: Boolean): CompilationResult = {
    val compiler = new TopoScriptCompiler()
    if (!directory) compiler.compileProject(files.asJava)
    else {
      val root = Files.createTempDirectory("guidance-")
      try {
        files.foreach { case (name, source) => Files.writeString(root.resolve(name), source) }
        compiler.compile(root.toString)
      } finally {
        files.keys.foreach(name => Files.deleteIfExists(root.resolve(name)))
        Files.deleteIfExists(root)
      }
    }
  }

  for (directory <- List(false, true)) {
    for (coords <- List(false, true)) {
      test(s"reuse guidance on derived maps with directory=$directory and coordinate estimation=$coords") {
        val source = project("""
          |let span = 4
          |atomic-path [A <-> B] {cost = 2}
          |atomic-path [B <-> C] {cost = 3}
          |atomic-path [C <-> D] {cost = 6, transparent = false}
          |atomic-path [B -> X] {cost = 2}
          |linear-path [A, B, C, D] {vision_cutoff = span + 1}
          |directional-arrow [B <- A] X LEFT
          |""".stripMargin)("Floor")
        val files = Map(
          "configuration" -> "building-includes {\n submap Upper using Floor\n submap Lower using Floor\n}",
          "root" -> s"""root Building() {
                       |  def coord_estimation_data = {enabled = $coords, sensitivity = 3.0, startNode = "A", startMap = "Upper"}
                       |}""".stripMargin,
          "Floor" -> source
        )
        val result = compile(files, directory)
        result.metadata.contains("coordEstimated") shouldBe coords
        result.warnings shouldBe Vector("Upper", "Lower").map(graph =>
          CompilationWarning.OversizedPath(graph, "C", "D", 6, 5))
        for (graph <- List("Upper", "Lower")) {
          val index = result.guidanceIndex
          index.visionCutoffSeconds(graph, "D", "C") shouldBe Some(5.0)
          val plan = TopoNaviService.findRoutePlan(result, s"$graph::A", s"$graph::D", MinimizeTime)
          plan.guidanceIndex should be theSameInstanceAs index
          plan.linearSegments.find(_.graphId == graph).get.visionCutoffSeconds shouldBe Some(5.0)
          plan.turnHints.exists(h => h.graphId == graph && h.toNode == "X") shouldBe true
          plan.guidance.legs.map(_.costSeconds) shouldBe Vector(5, 6)
          plan.guidance.legs.collect { case leg: WalkLeg => leg.remarks }.flatten shouldBe
            Vector(GuidanceRemark.AtomicPathExceedsVisionCutoff(6, 5))
          val reverse = TopoNaviService.findRoutePlan(result, s"$graph::D", s"$graph::A", MinimizeTime)
          reverse.routeEdges.map(_.guidance.transparent) shouldBe List(false, true, true)
          reverse.guidance.legs.map(_.costSeconds) shouldBe Vector(6, 5)
          val turn = TopoNaviService.findRoutePlan(result, s"$graph::A", s"$graph::X", MinimizeTime)
          turn.guidance.legs.collect { case leg: WalkLeg => leg.turnAtStart }.flatten shouldBe
            Vector(ResolvedTurn(LEFT, "B"))
        }
      }
    }

    test(s"validate cutoff types and preserve the record-free minimum length with directory=$directory") {
      for (bad <- List("0", "0.0", "-1", "false", "\"5\"")) {
        val error = intercept[RuntimeException] {
          compile(project(s"linear-path [A, B, C] {vision_cutoff = $bad}"), directory)
        }
        error.getMessage should include("vision_cutoff")
      }
      val short = intercept[RuntimeException](compile(project("linear-path [A, B]"), directory))
      short.getMessage should include("at least 3 nodes")
      val plain = compile(project("linear-path [A, B, C]"), directory)
      plain.guidanceIndex.visionCutoffSeconds("Floor", "B", "C") shouldBe None
      plain.warnings shouldBe empty
    }
  }

  test("reject non-finite cutoff parameters passed directly to the compiler") {
    val files = project("linear-path [A, B, C] {vision_cutoff = limit}") + ("root" -> "root Building(limit: Float) {}")
    for (bad <- List(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity)) {
      val error = intercept[RuntimeException] {
        TopoNaviService.compile(files.asJava, Map[String, AnyRef]("limit" -> Double.box(bad)).asJava)
      }
      error.getMessage should include("vision_cutoff")
    }
  }

  test("Trent Floor1 resolves the turn at room 119 for the actual approach and exit in both modes") {
    val floor = Path.of("examples", "trent", "Floor1")
    val source = if (Files.isRegularFile(floor)) floor else Path.of("..").resolve(floor)
    val result = TopoNaviService.compile(Map(
      "configuration" -> "building-includes { submap Floor1 }",
      "Floor1" -> Files.readString(source)
    ).asJava)
    for (transportFirst <- List(false, true)) {
      def turns(from: String, to: String) = {
        val plan = TopoNaviService.findRoutePlan(result, s"Floor1::$from", s"Floor1::$to", MinimizeTime,
          Set.empty[String], transportFirst)
        plan.guidance.legs.flatMap(_.edges) shouldBe plan.routeEdges.toVector
        plan.toStructuredSteps.asScala.collect {
          case step if step.containsKey("turnDirection") => step.get("turnAtNode") -> step.get("turnDirection")
        }.toList
      }
      turns("room_118_out", "toilet_2_out") shouldBe List("room_119_out" -> "LEFT")
      turns("room_120_out", "toilet_2_out") shouldBe List("room_119_out" -> "RIGHT")
      turns("room_118_out", "room_119") shouldBe empty
    }
  }

  test("decimal node dwell cannot create a runtime excess absent at compilation") {
    val source = project("""
      |atomic-path [A -> B] {cost = 0.1}
      |atomic-path [B -> C] {cost = 0}
      |linear-path [A, B, C] {vision_cutoff = 0.1}
      |""".stripMargin)
    val files = source.updated("Floor", source("Floor").replace("topo-node B", "topo-node B {minDwellSeconds = 0.2}"))
    val result = TopoNaviService.compile(files.asJava)
    result.warnings shouldBe empty
    val plan = TopoNaviService.findRoutePlan(result, "Floor::A", "Floor::C", MinimizeTime)
    plan.totalCost shouldBe (0.3 +- 1e-12)
    plan.toStructuredSteps.size shouldBe 1
    plan.toStructuredSteps.get(0).containsKey("remarks") shouldBe false
  }

  test("warnings follow evaluated paths, count each bidirectional declaration once and use the strict shared cap") {
    val files = project("""
      |atomic-path [A -> B] {cost = 5}
      |atomic-path [B <-> C] {cost = 6} requires Access
      |atomic-path [C -> B] {cost = 7} requires Access
      |atomic-path [C -> D] {cost = 20}
      |linear-path [A, B, B, C, D] {vision_cutoff = 20}
      |linear-path [X, B, C, Y] {vision_cutoff = 5.5}
      |""".stripMargin) + ("root" -> "root Building(allowed: Bool) { constraint Access { require allowed } }")
    def result(allowed: Boolean) =
      TopoNaviService.compile(files.asJava, Map[String, AnyRef]("allowed" -> Boolean.box(allowed)).asJava)
    val duplicate = CompilationWarning.AdjacentDuplicate("Floor", "B")
    result(false).warnings shouldBe Vector(duplicate)
    val open = result(true)
    open.warnings shouldBe Vector(duplicate, CompilationWarning.OversizedPath("Floor", "B", "C", 6, 5.5),
      CompilationWarning.OversizedPath("Floor", "C", "B", 7, 5.5))
    val route = TopoNaviService.findRoutePlan(open, "Floor::A", "Floor::D", MinimizeTime)
    route.totalCost shouldBe 31.0
    route.guidance.legs.collect { case leg: WalkLeg => leg.remarks }.flatten shouldBe
      Vector(GuidanceRemark.AtomicPathExceedsVisionCutoff(6, 5.5))
  }

  test("Boolean visibility stays on the selected parallel path in both search modes") {
    for (east <- List(true, false); west <- List(true, false)) {
      val result = TopoNaviService.compile(project(s"""
        |atomic-path [A <-> B] {cost = 5, via = "West", transparent = $west}
        |atomic-path [A <-> B] {cost = 5, via = "East", transparent = $east}
        |atomic-path [B <-> C] {cost = 2}
        |""".stripMargin).asJava)
      result.graphs("Floor").adjacencyList.exists(_.attributes.contains("transparent")) shouldBe false
      for (transportFirst <- List(false, true); (from, to) <- List(("A", "C"), ("C", "A"))) {
        val plan = TopoNaviService.findRoutePlan(result, s"Floor::$from", s"Floor::$to", MinimizeTime,
          Set.empty[String], transportFirst)
        val selected = plan.routeEdges.find(_.attributes.contains("via")).get
        selected.attributes("via") shouldBe StringValue("East")
        selected.guidance.transparent shouldBe east
        plan.totalCost shouldBe 7.0
        plan.toStructuredSteps.size shouldBe (if (east) 1 else 2)
      }
    }
  }

  test("visibility alone cannot reorder otherwise identical parallel edges") {
    for (first <- List(true, false)) {
      val result = TopoNaviService.compile(project(s"""
        |atomic-path [A -> B] {cost = 2, transparent = $first}
        |atomic-path [A -> B] {cost = 2, transparent = ${!first}}
        |atomic-path [A -> C] {cost = 5}
        |atomic-path [A -> D] {cost = 6}
        |atomic-path [A -> X] {cost = 7}
        |""".stripMargin).asJava)
      for (mode <- List(true, false)) {
        val plan = TopoNaviService.findRoutePlan(result, "Floor::A", "Floor::B", MinimizeTime, Set.empty[String], mode)
        plan.routeEdges.head.guidance.transparent shouldBe first
      }
    }
  }

  test("a numeric transparent field remains available to custom objectives") {
    val result = TopoNaviService.compile(project("""
      |atomic-path [A -> B] {cost = 1, transparent = 0.8}
      |atomic-path [A -> B] {cost = 5, transparent = 0.2}
      |atomic-path [B -> C] {cost = 2}
      |""".stripMargin).asJava)
    val objective = CustomRouteObjective(CustomRouteCost.EdgeAttribute("transparent"))
    for (mode <- List(false, true)) {
      val plan = TopoNaviService.findRoutePlan(result, "Floor::A", "Floor::C", MinimizeCustomData,
        Set.empty[String], mode, false, None, Some(objective))
      plan.routeEdges.head.attributes("transparent") shouldBe DoubleValue(0.2)
      objective.cost.total(plan) shouldBe 0.2
      plan.totalCost shouldBe 7.0
      plan.toStructuredSteps.size shouldBe 1
    }
  }
}

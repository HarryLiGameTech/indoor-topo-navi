import api.TopoNaviService
import compiler.{CompilationResult, TopoScriptCompiler}
import compiler.CompilationWarning.ElevatorEligibilityUnverified
import corelang.Value
import enums.TransportServicePermission.{ArriveOnly, DepartOnly, FullyGranted, NoAccess}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.jdk.CollectionConverters.*

class NativeElevatorConstraintsTest extends AnyFunSuite with Matchers {
  private val ratings = "capacity = 13, duty = 1600, carAmount = 4"
  private val dimensions = "length = 2.5, width = 1.8, height = 2.4, doorWidth = 1.1, doorHeight = 2"
  private val specs = s"$ratings, $dimensions"
  private val load = Map[String, AnyRef]("persons" -> Long.box(13), "aggregatedWeight" -> Double.box(1600))

  private def item(l: Double, w: Double, h: Double): Map[String, AnyRef] =
    load ++ Map("itemLength" -> Double.box(l), "itemWidth" -> Double.box(w), "itemHeight" -> Double.box(h))

  private def files(fields: String = specs, atLower: String = "", atUpper: String = "", extra: String = "") =
    Map(
      "configuration" -> "building-includes {\n submap Lower\n submap Upper\n vehicle A\n}",
      "Lower" -> "topo-map Lower() {\n let params = {}\n topo-node hall\n}",
      "Upper" -> "topo-map Upper() {\n let params = {}\n topo-node hall\n}",
      "A" -> s"""transport A is Elevator {
        |  let params = {$fields}
        |  constraint Granted { require true }
        |  constraint Denied { require false }
        |  $extra
        |  station L at Lower::hall {location = 0, departureRate = 0.1} $atLower
        |  station H at Upper::hall {location = 5, departureRate = 0.1} $atUpper
        |}""".stripMargin
    )

  private def compile(params: Map[String, AnyRef], project: Map[String, String] = files()) =
    TopoNaviService.compile(project.asJava, params.asJava)

  private def rides(result: CompilationResult) = for {
    (source, targets) <- result.transportGraph.adjacencyList.toList
    (target, cost) <- targets.toList if source.ownerLine == target.ownerLine
  } yield (source.identifier, target.identifier, cost)

  private def permissions(result: CompilationResult) =
    result.transportGraph.nodes.map(n => n.identifier -> n.permission).toMap

  test("single-car limits are inclusive, independent and applied to the graph before routing") {
    for (people <- List(0L, 10L, 13L, 14L); kg <- List(0.0, 1200.0, 1600.0, 1600.01)) {
      val result = compile(Map("persons" -> Long.box(people), "aggregatedWeight" -> Double.box(kg)))
      val allowed = people <= 13 && kg <= 1600
      result.warnings shouldBe empty
      permissions(result).values.toSet shouldBe Set(if (allowed) FullyGranted else NoAccess)
      rides(result).size shouldBe (if (allowed) 2 else 0)
    }
    val overweight = compile(Map("aggregatedWeight" -> Int.box(1601)))
    rides(overweight) shouldBe empty
    overweight.warnings shouldBe Vector(ElevatorEligibilityUnverified("A", "passenger_capacity", List("persons"), Nil))
    rides(compile(Map("persons" -> Int.box(14)))) shouldBe empty
  }

  test("missing fields never use bank defaults, while invalid specs fail even without cargo") {
    val missing = files("")
    val unknown = compile(Map.empty, missing)
    unknown.warnings shouldBe Vector(
      ElevatorEligibilityUnverified("A", "passenger_capacity", List("persons"), List("capacity")),
      ElevatorEligibilityUnverified("A", "carrying_load", List("aggregatedWeight"), List("duty")))
    val heavy = load.updated("persons", Long.box(14))
    rides(compile(heavy, missing)).size shouldBe 2
    rides(compile(heavy, files("capacity = 13, duty = 1000"))) shouldBe empty
    for (bad <- List("capacity = 0", "capacity = 1.5", "duty = 2147483648", "duty = -1",
      "length = 0", "width = -1.0", "height = true", "doorWidth = 0.0", "doorHeight = \"2\"")) {
      val failure = intercept[IllegalArgumentException](compile(Map.empty, files(bad)))
      failure.getMessage should include("Elevator 'A' params." + bad.takeWhile(_ != ' '))
    }
  }

  test("cargo needs one shared upright orientation through the doorway and cabin") {
    val rotated = compile(item(0.8, 1.8, 2.0))
    rotated.warnings shouldBe empty
    rides(rotated).size shouldBe 2
    rides(compile(item(2.5, 1.1, 2.0))).size shouldBe 2
    rides(compile(item(1.8, 0.8, 2.1))) shouldBe empty
    rides(compile(item(1.8, 0.8, 2.1), files(specs.replace("doorHeight = 2", "doorHeight = 3").replace("2.4", "2")))) shouldBe empty
    rides(compile(item(1.8, 0.8, 2), files(specs.replace("length = 2.5", "length = 1")))) shouldBe empty
    rides(compile(item(2.6, 0.7, 2))) shouldBe empty
    rides(compile(item(1.2, 1.2, 2))) shouldBe empty
  }

  test("partial checks preserve possible orientations and still exclude definite violations") {
    val partial = compile(item(1.8, 0.8, 2) - "itemHeight")
    rides(partial).size shouldBe 2
    partial.warnings shouldBe Vector(ElevatorEligibilityUnverified("A", "cargo_dimensions", List("itemHeight"), Nil))
    val door = compile(item(1.8, 0.8, 2), files(specs.replace("doorWidth = 1.1, ", "")))
    door.warnings shouldBe Vector(ElevatorEligibilityUnverified("A", "cargo_dimensions", Nil, List("doorWidth")))
    rides(door).size shouldBe 2
    rides(compile(load.updated("itemWidth", Int.box(2)), files("doorWidth = 1"))).size shouldBe 2
    rides(compile(load.updated("itemHeight", Int.box(3)), files("doorHeight = 2"))) shouldBe empty
    rides(compile(item(2, 1.2, 1) - "itemHeight", files("doorWidth = 1"))) shouldBe empty
    val huge = load.updated("itemHeight", Long.box(9007199254740993L))
    rides(compile(huge, files("height = 9007199254740992.0"))) shouldBe empty
  }

  test("native bindings match named requirements and compose with mapper restrictions") {
    for (people <- List(13, 14); staff <- List("Granted", "Denied")) {
      val policy = "ride-from L to H requires Granted"
      val reference = files(specs, s"requires <$staff && Fits>", "requires Fits",
        "constraint Fits { require if party > params.capacity then false else true }\n" + policy)
      val explicit = compile(Map("party" -> Int.box(people)), reference)
      val implicitResult = compile(load.updated("persons", Int.box(people)), files(specs, s"requires $staff", "", policy))
      implicitResult.transportDeclarations shouldBe explicit.transportDeclarations
      permissions(implicitResult) shouldBe permissions(explicit)
      rides(implicitResult).sorted shouldBe rides(explicit).sorted
    }
    val directional = files(specs, "requires Denied on Depart", "requires Denied on Arrive")
    permissions(compile(load, directional)) shouldBe Map("A@Lower" -> ArriveOnly, "A@Upper" -> DepartOnly)
    val party = load.updated("persons", Int.box(14))
    permissions(compile(party, directional)).values.toSet shouldBe Set(NoAccess)
    rides(compile(load, files(atLower = "out-of-order"))) shouldBe empty
    rides(compile(load, files(extra = "ride-from any to any requires Denied"))) shouldBe empty
    rides(compile(party, files(atLower = "subject-to Denied"))) shouldBe empty
    intercept[RuntimeException](compile(party, files(atLower = "requires Missing on Depart")))
      .getMessage should include("Missing")
  }

  test("only supplied canonical values count, even with shadowing, computed params and explicit root types") {
    val project = files("capacity = 6 + 7, duty = 1600", extra = "let persons = 1")
      .updated("root", "root Test(aggregatedWeight: Int) {\n let persons = 2\n}")
    val inputs = Map[String, AnyRef]("aggregatedWeight" -> Long.box(100))
    rides(compile(inputs.updated("persons", Int.box(14)), project)) shouldBe empty
    compile(inputs, project).warnings shouldBe Vector(ElevatorEligibilityUnverified("A", "passenger_capacity", List("persons"), Nil))
    intercept[IllegalArgumentException](compile(load, project))
    intercept[IllegalArgumentException](compile(Map.empty, project))
    intercept[IllegalArgumentException](compile(load, files().updated("root", "root Bad(persons: Float) {}")))
    val floatProject = files().updated("root", "root Test(aggregatedWeight: Float) {\n constraint OK { require aggregatedWeight < 20.0 }\n}")
    rides(compile(Map("aggregatedWeight" -> Int.box(10)), floatProject)).size shouldBe 2
  }

  test("Java input validation also runs without an elevator") {
    val noVehicle = Map("configuration" -> "building-includes {}")
    for ((key, value) <- List[(String, AnyRef)]("persons" -> Double.box(1.5), "persons" -> Long.box(-1),
      "itemWidth" -> Int.box(0), "itemLength" -> Double.box(Double.NaN), "itemHeight" -> "1",
      "aggregatedWeight" -> Double.box(-1), "aggregatedWeight" -> Double.box(Double.PositiveInfinity),
      "persons" -> null)) {
      intercept[IllegalArgumentException](compile(Map(key -> value), noVehicle)).getMessage should include(key)
    }
  }

  test("each unverified check lists every ride on the same line once, even across a forced stop") {
    val project = files(extra = "ride-from L to H requires Denied")
    val withStop = project ++ Map(
      "configuration" -> project("configuration").replace(" vehicle A", " submap Mid\n vehicle A"),
      "Mid" -> project("Upper").replace("Upper", "Mid"),
      "A" -> project("A").replace("station H", "station M at Mid::hall {location = 2, departureRate = 0.1}\n station H"))
    val result = compile(Map.empty, withStop)
    val plan = TopoNaviService.findRoutePlan(result, "Lower::hall", "Upper::hall", "MinimizeTime")
    val warnings = TopoNaviService.routeWarnings(result, plan).asScala
    warnings.map(_.get("check")).toList shouldBe List("passenger_capacity", "carrying_load")
    warnings.foreach(_.get("stepNumbers") shouldBe List(1, 2).asJava)
    plan.toStructuredSteps.size shouldBe 2
  }

  test("a transfer reports both lines by first use, independent of declaration order") {
    val base = files()
    val project = base ++ Map(
      "configuration" -> base("configuration").replace("vehicle A", "submap Mid\n vehicle A\n vehicle B"),
      "Mid" -> base("Upper").replace("Upper", "Mid"),
      "A" -> base("A").replace("Lower::", "Mid::"),
      "B" -> base("A").replace("transport A", "transport B").replace("Upper::", "Mid::"))
    val result = compile(load - "persons", project)
    val plan = TopoNaviService.findRoutePlan(result, "Lower::hall", "Upper::hall", "MinimizeTime")
    val warnings = TopoNaviService.routeWarnings(result, plan).asScala
    warnings.map(_.get("transport")).toList shouldBe List("B", "A")
    warnings.map(_.get("stepNumbers")).toList shouldBe List(List(1).asJava, List(2).asJava)
  }

  test("concurrent compilations isolate omitted, passing and excessive passenger counts") {
    val project = files()
    val workers = Executors.newFixedThreadPool(4)
    try {
      val calls = for (n <- List.fill(8)(List(None, Some(13), Some(14))).flatten) yield {
        workers.submit(new Callable[Unit] {
          def call(): Unit = {
            val params = (load - "persons") ++ n.map(count => "persons" -> Int.box(count))
            val result = compile(params, project)
            rides(result).size shouldBe (if (n.exists(_ > 13)) 0 else 2)
            result.warnings.size shouldBe (if (n.isEmpty) 1 else 0)
          }
        })
      }
      calls.foreach(_.get(20, TimeUnit.SECONDS))
    } finally workers.shutdownNow()
  }

  test("directory and in-memory entry points agree across compilations without leaking warnings") {
    val dir = Files.createTempDirectory("native-elevator")
    val project = files()
    val compiler = new TopoScriptCompiler()
    try {
      project.foreach { case (key, source) => Files.writeString(dir.resolve(key), source) }
      for (n <- List(14L, 13L)) {
        val directory = compiler.compile(dir.toString, Map("persons" -> Value.IntVal(n)))
        val memory = compile(Map("persons" -> Long.box(n)))
        rides(directory).sorted shouldBe rides(memory).sorted
        directory.warnings shouldBe memory.warnings
        directory.warnings.size shouldBe 1
      }
      intercept[IllegalArgumentException](compiler.compile(dir.toString, Map("itemHeight" -> Value.FloatVal(Double.NaN))))
      compiler.compile(dir.toString, Map("persons" -> Value.IntVal(0), "aggregatedWeight" -> Value.IntVal(0)))
        .warnings shouldBe empty
    } finally {
      project.keys.foreach(key => Files.deleteIfExists(dir.resolve(key)))
      Files.deleteIfExists(dir)
    }
  }
}

import data.*
import enums.AttributeValue.{ListValue, StringValue}
import enums.RouteEdgeCategory.{Transport, Walking}
import enums.TPCCRelationship.LEFT
import guidance.{GuidanceIndex, NavigationGuidanceBuilder, Occurrence}
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import scala.jdk.CollectionConverters.*

@RunWith(classOf[JUnitRunner])
class NavigationGuidanceTest extends AnyFlatSpec with Matchers {
  private val lower = NavigationGraph("Lower")
  private val upper = NavigationGraph("Upper")

  private def node(id: String, graph: NavigationGraph = lower): GlobalNode =
    GlobalNode(graph, TopoNode(id, Map("description" -> StringValue(s"At $id"))))

  private def walk(from: GlobalNode, to: GlobalNode, cost: Double = 1): RouteEdge =
    RouteEdge(from, to, cost, Walking, "Walk")

  private def route(edges: RouteEdge*): NavigationOutputPath =
    NavigationOutputPath(edges.head.source :: edges.map(_.target).toList, edges.toList)

  "Navigation guidance" should "preserve the empty route" in {
    val plan = NavigationOutputPath(List(node("A")), Nil)
    plan.prettyPrint shouldBe "No movement required."
    plan.toStructuredSteps.isEmpty shouldBe true
  }

  it should "segment lazily once for both projections and return fresh step maps" in {
    var lookups = 0
    val segments = List(LinearSegment("Lower", List("A", "B", "C")))
    val index = GuidanceIndex.build(segments)
    val counted = new GuidanceIndex {
      export index.{linearSegments, turnHints, corridor, turns, visionCutoffSeconds}
      override def occurrences(graph: String, from: String, to: String): Vector[Occurrence] = {
        lookups += 1
        index.occurrences(graph, from, to)
      }
    }
    val plan = route(walk(node("A"), node("B"))).withGuidance(counted)
    plan.totalCost shouldBe 1.0
    lookups shouldBe 0
    plan.prettyPrint should include("Follow the corridor")
    lookups shouldBe 1
    val step = plan.toStructuredSteps.get(0)
    step.put("type", "mutated by caller")
    plan.toStructuredSteps.get(0).get("type") shouldBe "WalkStraight"
    lookups shouldBe 1

    plan.guidance shouldBe NavigationGuidanceBuilder.build(plan.routeEdges, segments, Nil)
    val plain = plan.copy(linearSegments = Nil)
    plain.toStructuredSteps.get(0).get("type") shouldBe "Walk"
    plan.guidance.legs.flatMap(_.edges) shouldBe plan.routeEdges.toVector
  }

  it should "keep the endpoint labels, waypoint positions and per-traversal disclosures" in {
    val first = walk(node("A"), node("B"), 2.25).copy(
      attributes = Map(
        "tags" -> ListValue(List(StringValue("indoor"), StringValue("door"))),
        "requiredActions" -> ListValue(List(StringValue("tap")))
      ),
      uncertainAccess = Some(UncertainAccess(List(UncertaintyReason("Card"))))
    )
    val second = walk(node("B"), node("C"), 3.5).copy(
      attributes = Map(
        "tags" -> ListValue(List(StringValue("door"))),
        "action_required" -> ListValue(List(StringValue("tap"), StringValue("push")))
      ),
      uncertainAccess = Some(UncertainAccess(List(UncertaintyReason("Card", Some("Staff only")))))
    )
    val plan = route(first, second)
    plan.prettyPrint shouldBe "1-step route · 5s (~0 min)\n\nStep 1 | Walk | Lower | 5s\n  A → B → C"

    val steps = plan.toStructuredSteps.asScala
    steps.size shouldBe 1
    val step = steps.head
    step.keySet.asScala.toList shouldBe List("step", "type", "graph", "from", "to", "namedWaypoints",
      "waypoints", "costSeconds", "tags", "requiredActions", "requiredActionEvents", "uncertainAccess")
    step.get("from") shouldBe "A (At A)"
    step.get("to") shouldBe "C (At C)"
    step.get("namedWaypoints") shouldBe List("A (At A)", "B (At B)", "C (At C)").asJava
    val waypoints = step.get("waypoints").asInstanceOf[java.util.List[java.util.Map[String, Object]]].asScala
    waypoints.map(_.get("isIntermediate")).toList shouldBe List(false, true, false)
    step.get("costSeconds") shouldBe Double.box(5.75)
    step.get("tags") shouldBe List("door", "indoor").asJava
    step.get("requiredActions") shouldBe List("tap", "push").asJava
    step.get("requiredActionEvents") shouldBe List(
      Map("action" -> "tap", "graph" -> "Lower", "from" -> "A", "to" -> "B").asJava,
      Map("action" -> "tap", "graph" -> "Lower", "from" -> "B", "to" -> "C").asJava,
      Map("action" -> "push", "graph" -> "Lower", "from" -> "B", "to" -> "C").asJava
    ).asJava
    step.get("uncertainAccess") shouldBe Map(
      "uncertaintyReasons" -> List(Map("type" -> "Card", "reason" -> "Staff only").asJava).asJava,
      "message" -> "This segment may require additional access and may not always be available."
    ).asJava
  }

  it should "resolve the turn from the incoming direction and resume walking after a ride" in {
    val lift = RouteEdge(node("E"), node("F", upper), 62, Transport, "Take Lift")
    val plan = route(walk(node("A"), node("B")), walk(node("B"), node("D")), walk(node("D"), node("E")),
      lift, walk(node("F", upper), node("G", upper))).copy(
      linearSegments = List(LinearSegment("Lower", List("A", "B", "C")), LinearSegment("Lower", List("B", "D", "E"))),
      turnHints = List(TurnHint("Lower", "B", "C", false, "D", LEFT))
    )
    plan.prettyPrint shouldBe
      """4-step route · 66s (~1 min)
        |
        |Step 1 | Follow the corridor | Lower | 1s
        |  A → B
        |
        |Step 2 | [Turn LEFT] Follow the corridor | Lower | 2s
        |  B → D → E
        |
        |Step 3 | Take Lift | 62s
        |
        |Step 4 | Walk | Upper | 1s
        |  F → G""".stripMargin

    val steps = plan.toStructuredSteps.asScala
    steps.map(_.get("step")).toList shouldBe List(1, 2, 3, 4)
    steps.map(_.get("type")).toList shouldBe List("WalkStraight", "WalkStraight", "Transport", "Walk")
    steps.map(_.get("costSeconds")).toList shouldBe List(1.0, 2.0, 62.0, 1.0)
    steps.filter(_.containsKey("turnDirection")).toList shouldBe List(steps(1))
    steps(1).get("turnDirection") shouldBe "LEFT"
    steps(1).get("turnAtNode") shouldBe "B"
    steps(2).get("description") shouldBe "Take Lift"
    steps(2).get("fromGraph") shouldBe "Lower"
    steps(2).get("toGraph") shouldBe "Upper"
    steps(3).get("graph") shouldBe "Upper"

    val reverse = route(walk(node("C"), node("B")), walk(node("B"), node("D")))
      .copy(linearSegments = plan.linearSegments, turnHints = plan.turnHints)
    reverse.prettyPrint should include("[Turn RIGHT]")
    reverse.toStructuredSteps.get(1).get("turnDirection") shouldBe "RIGHT"
  }

  it should "match only consecutive edges and include turns on both kinds of walk" in {
    val plan = route(walk(node("A"), node("C")), walk(node("C"), node("D")), walk(node("D"), node("E"))).copy(
      linearSegments = List(LinearSegment("Lower", List("A", "B", "C", "D"))),
      turnHints = List(TurnHint("Lower", "C", "A", true, "D", LEFT), TurnHint("Lower", "D", "C", true, "E", LEFT))
    )
    val steps = plan.toStructuredSteps.asScala
    steps.map(_.get("type")).toList shouldBe List("Walk", "WalkStraight", "Walk")
    steps.flatMap(step => Option(step.get("turnAtNode"))).toList shouldBe List("C", "D")
    plan.prettyPrint.linesIterator.count(_.contains("[Turn LEFT]")) shouldBe 2
  }

  it should "filter generated waypoints before abbreviating long walks and hide internal endpoints" in {
    val internal = node("n_" + "a" * 32)
    val nodes = List(node("A"), internal, node("B"), node("C"), node("D"), node("E"), node("F"), node("G"))
    val plan = route(nodes.zip(nodes.tail).map((a, b) => walk(a, b))*)
    plan.prettyPrint should endWith("A → B ··· (+4 more) ··· G")
    plan.toStructuredSteps.get(0).get("waypoints").asInstanceOf[java.util.List[?]].size shouldBe 7

    val other = node("n_" + "b" * 32)
    val hidden = route(walk(internal, other))
    hidden.prettyPrint should endWith("Continue for 1s")
    hidden.prettyPrint should not include "n_"
    hidden.toStructuredSteps.get(0).get("namedWaypoints") shouldBe List.empty.asJava
  }
}

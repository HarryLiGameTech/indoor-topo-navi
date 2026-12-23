import data.*
import enums.AttributeValue.{DoubleValue, IntValue, ListValue, StringValue}
import enums.PathType
import enums.RoutePlanningPreferences.{MinimizeCustomData, MinimizeTime}
import enums.VisitingMode.Normal
import guidance.{EdgeGuidanceMetadata, GuidanceIndex, GuidanceStepProjector, NavigationGuidanceBuilder}
import navigation.{CustomRouteCost, CustomRouteObjective, RoutePlanner}
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import scala.jdk.CollectionConverters.*

@RunWith(classOf[JUnitRunner])
class EdgeGuidanceMetadataTest extends AnyFlatSpec with Matchers {
  private val entry = TopoNode("A")
  private val door = TopoNode("B", Map("minDwellSeconds" -> IntValue(7)))
  private val exit = TopoNode("C")
  private val east = AtomicPath(entry, door, Map("via" -> StringValue("East")), Map(Normal -> 5.0), PathType.General)
  private val west = east.copy(attributes = Map("via" -> StringValue("West")))
  private val opaque = EdgeGuidanceMetadata(transparent = false)
  private val access = Some(UncertainAccess(List(UncertaintyReason("Card", Some("Staff access")))))

  for (transportFirst <- List(false, true)) {
    def planner(edges: AtomicPath*): RoutePlanner = {
      val floor = NavigationGraph("Floor", List(entry, door, exit), edges.toList)
      RoutePlanner(Map("Floor" -> floor), TransportGraph(Nil), List("Floor"), transportFirst)
    }

    "Edge guidance" should s"leave equal-cost parallel edge selection unchanged with transportFirst=$transportFirst" in {
      for (eastGuidance <- List(EdgeGuidanceMetadata(), opaque); westGuidance <- List(EdgeGuidanceMetadata(), opaque)) {
        val route = planner(west.copy(guidance = westGuidance), east.copy(guidance = eastGuidance))
          .navigate("Floor", "Floor", "A", "B", Normal, MinimizeTime).toOption.get
        val selected = route.routeEdges.head
        selected.attributes shouldBe east.attributes
        selected.guidance shouldBe eastGuidance
        route.totalCost shouldBe 5.0
        CustomRouteCost.EdgeAttribute("transparent", missingValue = 9).cost(selected) shouldBe 9.0
      }
    }

    it should s"follow the selected passage when access or tag preferences change with transportFirst=$transportFirst" in {
      val gated = east.copy(
        uncertainAccess = access,
        attributes = east.attributes ++ Map(
          "tags" -> ListValue(List(StringValue("indoor"))),
          "requiredActions" -> ListValue(List(StringValue("badge")))
        )
      )
      val open = west.copy(attributes = west.attributes ++ Map(
        "tags" -> ListValue(List(StringValue("outdoor"))),
        "requiredActions" -> ListValue(List(StringValue("push")))
      ))
      for (eastTransparent <- List(true, false)) {
        val eastDoor = gated.copy(guidance = EdgeGuidanceMetadata(transparent = eastTransparent))
        val westDoor = open.copy(guidance = EdgeGuidanceMetadata(transparent = !eastTransparent))
        val search = planner(westDoor, eastDoor)
        def check(expected: AtomicPath, allow: Boolean, avoid: Option[String] = None): Unit = {
          val route = search.navigate("Floor", "Floor", "A", "B", Normal, MinimizeTime,
            allowUncertainAccess = allow, minimizeTag = avoid).toOption.get
          route.totalCost shouldBe 5.0
          route.uncertainAccess shouldBe expected.uncertainAccess
          route.routeEdges.head.attributes shouldBe expected.attributes
          route.routeEdges.head.guidance shouldBe expected.guidance
        }
        check(westDoor, allow = false)
        check(eastDoor, allow = true)
        check(westDoor, allow = true, avoid = Some("indoor"))
      }
    }

    it should s"partition only the winning parallel edges and their disclosures with transportFirst=$transportFirst" in {
      val first = east.copy(uncertainAccess = access, attributes = east.attributes ++ Map(
        "tags" -> ListValue(List(StringValue("indoor"))),
        "requiredActions" -> ListValue(List(StringValue("badge")))
      ))
      val second = AtomicPath(door, exit, Map("requiredActions" -> ListValue(List(StringValue("push")))),
        Map(Normal -> 1.0), PathType.General)
      val index = GuidanceIndex.build(List(LinearSegment("Floor", List("A", "B", "C"), Some(6))))
      for (transparent <- List(true, false)) {
        val selected = first.copy(guidance = EdgeGuidanceMetadata(transparent))
        val other = first.copy(attributes = first.attributes ++ west.attributes, guidance = EdgeGuidanceMetadata(!transparent))
        val plan = planner(other, selected, second).navigate("Floor", "Floor", "A", "C", Normal,
          MinimizeTime, allowUncertainAccess = true).toOption.get
        val guidance = NavigationGuidanceBuilder.build(plan.routeEdges, index)
        val steps = GuidanceStepProjector.project(guidance).asScala
        plan.routeEdges.head.attributes shouldBe selected.attributes
        guidance.legs.flatMap(_.edges) shouldBe plan.routeEdges
        plan.totalCost shouldBe 13.0
        plan.uncertainAccess shouldBe access
        steps.map(_.get("costSeconds")) shouldBe (if (transparent) List(13.0) else List(12.0, 1.0))
        steps.filter(_.containsKey("uncertainAccess")) shouldBe List(steps.head)
        steps.head.get("tags") shouldBe List("indoor").asJava
        steps.drop(1).foreach(_.get("tags") shouldBe List.empty.asJava)
        steps.flatMap(_.get("requiredActionEvents").asInstanceOf[java.util.List[?]].asScala) shouldBe List(
          Map("action" -> "badge", "graph" -> "Floor", "from" -> "A", "to" -> "B").asJava,
          Map("action" -> "push", "graph" -> "Floor", "from" -> "B", "to" -> "C").asJava)
        steps.exists(_.containsKey("remarks")) shouldBe false
        plan.toStructuredSteps.size shouldBe 1
      }
    }

    it should s"preserve dwell, access, actions and costs through reconstruction with transportFirst=$transportFirst" in {
      val first = east.copy(
        guidance = opaque,
        uncertainAccess = access,
        attributes = Map(
          "tags" -> ListValue(List(StringValue("indoor"))),
          "requiredActions" -> ListValue(List(StringValue("tap"))),
          "transparent" -> DoubleValue(0.8)
        )
      )
      val second = AtomicPath(door, exit, Map(Normal -> 1.0), PathType.General)
      val search = planner(first, second)
      search.navigate("Floor", "Floor", "A", "C", Normal, MinimizeTime).isLeft shouldBe true
      val objective = CustomRouteObjective(CustomRouteCost.EdgeAttribute("transparent"))
      val route = search.navigate("Floor", "Floor", "A", "C", Normal, MinimizeCustomData,
        allowUncertainAccess = true, customObjective = Some(objective)).toOption.get
      route.routeEdges.map(_.guidance.transparent) shouldBe List(false, true)
      route.routeEdges.head.nodeDwellSeconds shouldBe 7.0
      route.totalCost shouldBe 13.0
      objective.cost.total(route) shouldBe 0.8
      route.uncertainAccess shouldBe access
      route.routeEdges.head.traversalMetadata shouldBe RouteTraversalMetadata(Set("indoor"), List("tap"))
      // Phase 1 segmentation is not enabled by the data model alone.
      route.toStructuredSteps.size shouldBe 1
    }
  }
}

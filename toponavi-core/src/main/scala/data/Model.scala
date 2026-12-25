package data

import enums.*
import enums.VisitingMode.Normal
import guidance.{EdgeGuidanceMetadata, GuidanceIndex, GuidanceStepProjector, GuidanceTextRenderer, NavigationGuidance, NavigationGuidanceBuilder}

import scala.collection.mutable

case class TopoNodeAttribute(
  attribute: Map[String, AttributeValue]
)

case class TopoNode(
  identifier: String,
  attributes: Map[String, AttributeValue] = Map.empty,
  estimatedCoord: Option[TpccCoord] = None
){
  def minimumDwellSeconds: Double = {
    val value = attributes.get("minDwellSeconds") match {
      case None => 0.0
      case Some(AttributeValue.IntValue(seconds)) => seconds.toDouble
      case Some(AttributeValue.DoubleValue(seconds)) => seconds
      case _ => throw new IllegalArgumentException("minDwellSeconds must be numeric")
    }
    require(value.isFinite && value >= 0.0, "minDwellSeconds must be finite and non-negative")
    value
  }

  override def toString: String = identifier
}

case class GlobalNode(
  owningGraph: NavigationGraph,
  localNode: TopoNode
) {
  override def toString: String = s"(${owningGraph.identifier}: ${localNode.identifier})"
}

object GlobalNode {
  def fromTopoNode(graph: NavigationGraph, node: TopoNode): GlobalNode = {
    GlobalNode(graph, node)
  }
}

case class AtomicPath(
  source: TopoNode,
  target: TopoNode,
  attributes: Map[String, AttributeValue],
  costs: Map[VisitingMode, Double],
  pathType: PathType, // TODO: modify to "modifiers"
  uncertainAccess: Option[UncertainAccess] = None,
  guidance: EdgeGuidanceMetadata = EdgeGuidanceMetadata()
) {
  def hasFailedUncertainAccess: Boolean =
    uncertainAccess.exists(_.constraintFailed)

  override def toString: String = s"${source} -> ${target}"
}

case class UncertaintyReason(
  conditionType: String,
  reason: Option[String] = None,
  conditionSatisfied: Boolean = false
)

case class UncertainAccess(
  uncertaintyReasons: List[UncertaintyReason]
) {
  def constraintFailed: Boolean =
    uncertaintyReasons.exists(!_.conditionSatisfied)

  def failedOnly: Option[UncertainAccess] = {
    val failed = uncertaintyReasons.filterNot(_.conditionSatisfied)
    Option.when(failed.nonEmpty)(UncertainAccess(failed))
  }
}

object UncertainAccess {
  def combine(accesses: Iterable[Option[UncertainAccess]]): Option[UncertainAccess] = {
    val byType = mutable.LinkedHashMap.empty[String, Option[String]]
    accesses.flatten.flatMap(_.failedOnly).flatMap(_.uncertaintyReasons).foreach { entry =>
      val bestReason = byType.get(entry.conditionType).flatten.orElse(entry.reason)
      byType.update(entry.conditionType, bestReason)
    }
    Option.when(byType.nonEmpty)(UncertainAccess(
      byType.map { case (conditionType, reason) => UncertaintyReason(conditionType, reason) }.toList
    ))
  }
}

case class StationUncertainAccess(
  departure: Option[UncertainAccess] = None,
  arrival: Option[UncertainAccess] = None
)

case class RouteEdge(
  source: GlobalNode,
  target: GlobalNode,
  cost: Double,
  category: RouteEdgeCategory,
  movementDescription: String,
  attributes: Map[String, AttributeValue] = Map.empty,
  uncertainAccess: Option[UncertainAccess] = None,
  transport: Option[TransportTraversal] = None,
  nodeDwellSeconds: Double = 0.0,
  guidance: EdgeGuidanceMetadata = EdgeGuidanceMetadata(),
  // A rounded sum cannot recover the original traversal time at a strict visibility boundary.
  costBeforeDwell: Option[Double] = None
) {
  def physicalDemandScore: Double = transport match {
    case Some(traversal) => traversal.physicalDemandScore(cost - nodeDwellSeconds) + nodeDwellSeconds
    case None if category == RouteEdgeCategory.Walking || category == RouteEdgeCategory.Portal => cost
    case None => throw new IllegalStateException("Transport route edges require traversal metadata for physical-demand scoring")
  }

  def hasFailedUncertainAccess: Boolean =
    uncertainAccess.exists(_.constraintFailed)

  def traversalMetadata: RouteTraversalMetadata =
    RouteTraversalMetadata.from(attributes)
}

case class RouteTraversalMetadata(
  tags: Set[String] = Set.empty,
  requiredActions: List[String] = List.empty
)

object RouteTraversalMetadata {
  private val RequiredActionKeys: List[String] =
    List("requiredActions", "required_actions", "action_required")

  def from(attributes: Map[String, AttributeValue]): RouteTraversalMetadata =
    RouteTraversalMetadata(
      tags = tagsFrom(attributes),
      requiredActions = RequiredActionKeys.flatMap(key => stringList(attributes, key)).distinct
    )

  def tagsFrom(attributes: Map[String, AttributeValue]): Set[String] =
    stringList(attributes, "tags").toSet

  private def stringList(attributes: Map[String, AttributeValue], key: String): List[String] =
    attributes.get(key) match {
      case None => List.empty
      case Some(AttributeValue.ListValue(values)) =>
        values.map {
          case AttributeValue.StringValue(value) => value
          case other => throw IllegalArgumentException(
            s"RouteEdge attribute '$key' must contain only strings, found: $other")
        }
      case Some(other) => throw IllegalArgumentException(
        s"RouteEdge attribute '$key' must be a list of strings, found: $other")
    }
}

object RouteEdge {
  def fromAtomicPath(
    owningGraph: NavigationGraph,
    atomicPath: AtomicPath,
    visitingMode: VisitingMode
  ): RouteEdge = {
    val sourceGlobalNode = GlobalNode.fromTopoNode(owningGraph, atomicPath.source)
    val targetGlobalNode = GlobalNode.fromTopoNode(owningGraph, atomicPath.target)
    RouteEdge(
      source = sourceGlobalNode,
      target = targetGlobalNode,
      cost = atomicPath.costs(visitingMode),
      category = RouteEdgeCategory.Walking,
      movementDescription = s"Move from ${atomicPath.source.identifier} to ${atomicPath.target.identifier} via ${atomicPath.pathType}",
      attributes = atomicPath.attributes,
      uncertainAccess = atomicPath.uncertainAccess,
      guidance = atomicPath.guidance
    )
  }
}

// Companion object for alternative constructors
object AtomicPath {
  // Alternative constructor without attributes
  def apply(source: TopoNode, target: TopoNode, costs: Map[VisitingMode, Double], pathType: PathType): AtomicPath = {
    new AtomicPath(source, target, Map.empty, costs, pathType)
  }
}

trait NavigatablePath {
  def routeNodes: List[_]
  def routeEdges: List[_]
  def totalCost: Double
}

case class IntraMapPath(
  routeNodes: List[TopoNode],
  routeEdges: List[AtomicPath]
) extends NavigatablePath {

  def totalCost(visitingMode: VisitingMode): Double = {
    routeEdges.map(_.costs(visitingMode)).sum
  }

  override def totalCost: Double = totalCost(Normal)
}

case class TransportationPath(
  routeNodes: List[StationNode],
  routeEdges: List[TransportEdge]
) extends NavigatablePath {
  def totalCost: Double = {
    routeEdges.map(_.cost).sum
  }

  def transferCount: Int = TransportTraversal.countChanges(routeEdges.collect {
    case edge if edge.source.ownerLine == edge.target.ownerLine => edge.source.ownerLine.identifier
  })

  def physicalDemandScore: Double = routeEdges.map { edge =>
    if (edge.source.ownerLine == edge.target.ownerLine)
      TransportTraversal.between(edge.source.ownerLine, edge.source.ownerGraph, edge.target.ownerGraph)
        .physicalDemandScore(edge.cost)
    else
      edge.cost // Walking transfer between different transport lines on the same floor
  }.sum
}

case class NavigationOutputPath(
  routeNodes: List[GlobalNode],
  routeEdges: List[RouteEdge],
  linearSegments: List[LinearSegment] = List.empty,
  turnHints: List[TurnHint] = List.empty,
  private val compiledGuidance: Option[GuidanceIndex] = None
) extends NavigatablePath {

  def totalCost: Double = routeEdges.map(_.cost).sum

  def uncertainAccess: Option[UncertainAccess] =
    UncertainAccess.combine(routeEdges.map(_.uncertainAccess))

  def uncertainAccessSegmentCount: Int = routeEdges.count(_.hasFailedUncertainAccess)

  def transportSegmentCount: Int =
    routeEdges.count(_.category != RouteEdgeCategory.Walking)

  def transferCount: Int =
    TransportTraversal.countChanges(routeEdges.flatMap(_.transport.map(_.lineIdentifier)))

  def physicalDemandScore: Double = routeEdges.map(_.physicalDemandScore).sum

  def withGuidance(index: GuidanceIndex): NavigationOutputPath =
    copy(linearSegments = index.linearSegments, turnHints = index.turnHints, compiledGuidance = Some(index))

  // A direct caller can replace the annotations via copy. Only reuse their original index.
  lazy val guidanceIndex: GuidanceIndex = compiledGuidance
    .filter(i => (i.linearSegments eq linearSegments) && (i.turnHints eq turnHints))
    .getOrElse(GuidanceIndex.build(linearSegments, turnHints))

  // Risk comparison can inspect several plans. Segment only the one requested for presentation.
  lazy val guidance: NavigationGuidance = NavigationGuidanceBuilder.build(routeEdges, guidanceIndex)

  def prettyPrint: String = GuidanceTextRenderer.render(guidance, totalCost)

  def toStructuredSteps: java.util.List[java.util.Map[String, Object]] =
    GuidanceStepProjector.project(guidance)
}

case class TpccCoord(
  x: Int,
  y: Int
)

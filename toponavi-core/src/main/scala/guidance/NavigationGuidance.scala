package guidance

import data.{GlobalNode, LinearSegment, RouteEdge, RouteNodeInfoProjection}
import enums.TPCCRelationship

/** A partition of the selected route, shared by all output formats. */
final case class NavigationGuidance(legs: Vector[GuidanceLeg])

sealed trait GuidanceLeg {
  def edges: Vector[RouteEdge]
  def costSeconds: Double

  private[guidance] lazy val waypoints: Vector[GlobalNode] =
    (edges.head.source +: edges.map(_.target))
      .filterNot(node => RouteNodeInfoProjection.isInternalNode(node.localNode.identifier))
}

final case class ResolvedTurn(direction: TPCCRelationship, atNode: String)

enum GuidanceRemark {
  case AmbiguousTurn
  case AtomicPathExceedsVisionCutoff(atomicCostSeconds: Double, limitSeconds: Double)
}

// The segment and legacy labels keep the three-argument builder compatible until the DSL switch.
final case class WalkLeg(
  edges: Vector[RouteEdge],
  segment: Option[LinearSegment] = None,
  turnAtStart: Option[ResolvedTurn] = None,
  matchingCorridors: Set[CorridorRef] = Set.empty,
  remarks: Vector[GuidanceRemark] = Vector.empty,
  private[guidance] val legacyLabels: Boolean = true
) extends GuidanceLeg {
  require(edges.nonEmpty, "A walking leg needs at least one edge")

  def graphId: String = edges.head.source.owningGraph.identifier
  def followsCorridor: Boolean = segment.nonEmpty || matchingCorridors.nonEmpty
  override lazy val costSeconds: Double = edges.iterator.map(_.cost).sum

  private[guidance] def hiddenStart: Boolean =
    !legacyLabels && RouteNodeInfoProjection.isInternalNode(edges.head.source.localNode.identifier)
  private[guidance] def hiddenEnd: Boolean =
    !legacyLabels && RouteNodeInfoProjection.isInternalNode(edges.last.target.localNode.identifier)
}

object WalkLeg {
  // Preserve exact decimal boundaries when removing dwell and accumulating traversal time.
  private[guidance] def traversalSeconds(edge: RouteEdge): BigDecimal =
    BigDecimal.decimal(edge.cost) - BigDecimal.decimal(edge.nodeDwellSeconds)
}

final case class NonWalkingLeg(edge: RouteEdge) extends GuidanceLeg {
  override val edges: Vector[RouteEdge] = Vector(edge)
  override def costSeconds: Double = edge.cost
}

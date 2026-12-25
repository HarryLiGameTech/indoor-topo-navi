package guidance

import data.{GlobalNode, RouteEdge, RouteNodeInfoProjection}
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

final case class WalkLeg(
  edges: Vector[RouteEdge],
  matchingCorridors: Set[CorridorRef] = Set.empty,
  turnAtStart: Option[ResolvedTurn] = None,
  remarks: Vector[GuidanceRemark] = Vector.empty
) extends GuidanceLeg {
  require(edges.nonEmpty, "A walking leg needs at least one edge")

  def graphId: String = edges.head.source.owningGraph.identifier
  def followsCorridor: Boolean = matchingCorridors.nonEmpty
  override lazy val costSeconds: Double = edges.iterator.map(_.cost).sum

  private[guidance] def hiddenStart: Boolean =
    RouteNodeInfoProjection.isInternalNode(edges.head.source.localNode.identifier)
  private[guidance] def hiddenEnd: Boolean =
    RouteNodeInfoProjection.isInternalNode(edges.last.target.localNode.identifier)
}

object WalkLeg {
  // Older direct callers may provide only the total and dwell.
  private[guidance] def traversalSeconds(edge: RouteEdge): BigDecimal =
    edge.costBeforeDwell match {
      case Some(seconds) => BigDecimal.decimal(seconds)
      case None => BigDecimal.decimal(edge.cost) - BigDecimal.decimal(edge.nodeDwellSeconds)
    }
}

final case class NonWalkingLeg(edge: RouteEdge) extends GuidanceLeg {
  override val edges: Vector[RouteEdge] = Vector(edge)
  override def costSeconds: Double = edge.cost
}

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

final case class WalkLeg(
  edges: Vector[RouteEdge],
  segment: Option[LinearSegment],
  turnAtStart: Option[ResolvedTurn] = None
) extends GuidanceLeg {
  require(edges.nonEmpty, "A walking leg needs at least one edge")

  def graphId: String = edges.head.source.owningGraph.identifier
  override lazy val costSeconds: Double = edges.iterator.map(_.cost).sum
}

final case class NonWalkingLeg(edge: RouteEdge) extends GuidanceLeg {
  override val edges: Vector[RouteEdge] = Vector(edge)
  override def costSeconds: Double = edge.cost
}

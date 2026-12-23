package guidance

import data.{LinearSegment, RouteEdge, TurnHint}
import enums.RouteEdgeCategory.Walking

object NavigationGuidanceBuilder {
  /** Segment a selected route using graph-local map annotations. */
  def build(routeEdges: Seq[RouteEdge], index: GuidanceIndex): NavigationGuidance =
    WalkingSegmentation.build(routeEdges, index)

  /** Preserve the original first matching corridor and last hint for each anchor/target pair. */
  def build(
    routeEdges: Seq[RouteEdge],
    linearSegments: List[LinearSegment],
    turnHints: List[TurnHint]
  ): NavigationGuidance = {
    val segmentsByGraph = linearSegments.groupBy(_.graphId)
    val hints = turnHints.iterator.map(h => (h.graphId, h.fromNode, h.toNode) -> h).toMap

    // Legacy turn hints apply only when crossing from one annotated segment to another.
    def resolveTurn(previous: WalkLeg, next: RouteEdge): Option[ResolvedTurn] = {
      val anchor = previous.edges.last.target.localNode.identifier
      for {
        segment <- previous.segment
        hint <- hints.get((previous.graphId, anchor, next.target.localNode.identifier))
      } yield {
        val start = previous.edges.head.source.localNode.identifier
        val forward = segment.nodes.indexOf(anchor) >= segment.nodes.indexOf(start)
        ResolvedTurn(hint.resolvedDirection(forward, segment), hint.fromNode)
      }
    }

    val reversed = routeEdges.foldLeft(List.empty[GuidanceLeg]) { (legs, edge) =>
      if (edge.category != Walking) NonWalkingLeg(edge) :: legs
      else {
        val graph = edge.source.owningGraph.identifier
        val segment = segmentsByGraph.getOrElse(graph, Nil).find(
          _.contains(edge.source.localNode.identifier, edge.target.localNode.identifier)
        )
        legs match {
          case (previous: WalkLeg) :: rest if previous.graphId == graph =>
            if (previous.segment == segment)
              previous.copy(edges = previous.edges :+ edge) :: rest
            else {
              val turn = segment.flatMap(_ => resolveTurn(previous, edge))
              WalkLeg(Vector(edge), segment, turn) :: legs
            }
          case _ => WalkLeg(Vector(edge), segment) :: legs
        }
      }
    }
    NavigationGuidance(reversed.reverseIterator.toVector)
  }
}

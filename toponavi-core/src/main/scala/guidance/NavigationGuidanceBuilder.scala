package guidance

import data.{LinearSegment, RouteEdge, TurnHint}

object NavigationGuidanceBuilder {
  /** Segment a selected route using graph-local map annotations. */
  def build(routeEdges: Seq[RouteEdge], index: GuidanceIndex): NavigationGuidance =
    WalkingSegmentation.build(routeEdges, index)

  /** Direct callers can supply annotations without a compiled map. */
  def build(
    routeEdges: Seq[RouteEdge],
    linearSegments: List[LinearSegment],
    turnHints: List[TurnHint]
  ): NavigationGuidance =
    build(routeEdges, GuidanceIndex.build(linearSegments, turnHints))
}

package guidance

import data.RouteEdge
import enums.RouteEdgeCategory.Walking
import enums.TPCCRelationship
import guidance.GuidanceRemark.{AmbiguousTurn, AtomicPathExceedsVisionCutoff}

/** Orientation follows the actual route, even across a cut in the instructions. */
private[guidance] object WalkingSegmentation {
  def build(edges: Seq[RouteEdge], index: GuidanceIndex): NavigationGuidance = {
    val legs = Vector.newBuilder[GuidanceLeg]
    var incoming = Option.empty[Traversal]
    var open = Option.empty[Walk]

    def flush(): Unit = {
      open.foreach(walk => legs += walk.finish(index))
      open = None
    }

    edges.iterator.foreach { edge =>
      if (edge.category != Walking) {
        flush()
        legs += NonWalkingLeg(edge)
        incoming = None
      } else {
        val current = new Traversal(edge, index)
        val previous = incoming.filter(_.connectsTo(current))
        val turns = previous.fold(Set.empty[TPCCRelationship])(directions(_, current, index))
        val forceStart = previous.isEmpty || turns.nonEmpty || current.isolated
        if (forceStart || !open.exists(_.tryAppend(current))) {
          flush()
          open = Some(new Walk(current, turns))
        }
        if (current.isolated) flush()
        incoming = Some(current)
      }
    }
    flush()
    NavigationGuidance(legs.result())
  }

  private final class Traversal(val edge: RouteEdge, index: GuidanceIndex) {
    val graph: String = edge.source.owningGraph.identifier
    val from: String = edge.source.localNode.identifier
    val to: String = edge.target.localNode.identifier
    private val local = graph == edge.target.owningGraph.identifier
    val positions: Vector[Occurrence] = if (local) index.occurrences(graph, from, to) else Vector.empty
    val cutoff: Double =
      if (local) index.visionCutoffSeconds(graph, from, to).getOrElse(Double.PositiveInfinity)
      else Double.PositiveInfinity
    val seconds: BigDecimal = WalkLeg.traversalSeconds(edge)
    val oversized: Boolean = exceeds(seconds, cutoff)
    val isolated: Boolean = !local || !edge.guidance.transparent || oversized

    def connectsTo(next: Traversal): Boolean =
      local && next.local && graph == next.graph && to == next.from
  }

  private def exceeds(seconds: BigDecimal, cutoff: Double): Boolean =
    cutoff.isFinite && seconds > BigDecimal.decimal(cutoff)

  /** A direct reference is behind the walker. Otherwise only the incoming corridor(s)
    * can establish which side of this particular anchor occurrence the reference lies on.
    */
  private def directions(in: Traversal, out: Traversal, index: GuidanceIndex): Set[TPCCRelationship] =
    index.turns(out.graph, out.from, out.to).iterator.flatMap { hint =>
      if (hint.referenceNode == in.from) Iterator.single(hint.resolvedDirection(refIsAhead = false))
      else in.positions.iterator.flatMap { position =>
        val anchor = position.fromIndex + position.delta
        index.corridor(position.id).positionsOf(hint.referenceNode).iterator.filter(_ != anchor).map { ref =>
          hint.resolvedDirection(refIsAhead = (ref - anchor) * position.delta > 0)
        }
      }
    }.toSet

  /** Grow the longest legal prefix. Every suffix of a valid leg is valid, so taking
    * more edges here cannot increase the number of legs needed for the remainder.
    */
  private final class Walk(first: Traversal, turns: Set[TPCCRelationship]) {
    private val edges = Vector.newBuilder[RouteEdge]
    edges += first.edge
    private var candidates = first.positions
    private var seconds = first.seconds
    private var cutoff = first.cutoff

    def tryAppend(current: Traversal): Boolean = {
      // All covering corridors limit visibility, even those that cannot continue this walk.
      val limit = math.min(cutoff, current.cutoff)
      val total = seconds + current.seconds
      if (exceeds(total, limit) || candidates.isEmpty != current.positions.isEmpty) return false

      val continuing = if (candidates.isEmpty) Vector.empty else {
        val expected = candidates.iterator.map(_.next).toSet
        current.positions.filter(expected)
      }
      if (candidates.nonEmpty && continuing.isEmpty) return false

      edges += current.edge
      candidates = continuing
      seconds = total
      cutoff = limit
      true
    }

    def finish(index: GuidanceIndex): WalkLeg = {
      val turn = Option.when(turns.size == 1)(ResolvedTurn(turns.head, first.from))
      val remarks = Vector.newBuilder[GuidanceRemark]
      if (turns.size > 1) remarks += AmbiguousTurn
      if (first.oversized) remarks += AtomicPathExceedsVisionCutoff(first.seconds.toDouble, first.cutoff)
      WalkLeg(edges.result(), turnAtStart = turn,
        matchingCorridors = candidates.iterator.map(p => index.corridor(p.id).ref).toSet,
        remarks = remarks.result(), legacyLabels = false)
    }
  }
}

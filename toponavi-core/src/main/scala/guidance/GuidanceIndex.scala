package guidance

import data.{LinearSegment, TurnHint}

/** Read-only spatial annotations. A reverse match never grants permission to traverse an edge. */
trait GuidanceIndex extends Serializable {
  /** Reuse the original immutable annotations when attaching this index to a route. */
  def linearSegments: List[LinearSegment]
  def turnHints: List[TurnHint]

  def corridor(id: CorridorId): Corridor
  def occurrences(graph: String, from: String, to: String): Vector[Occurrence]
  def turns(graph: String, anchor: String, target: String): Vector[TurnHint]

  /** Strict physical visibility includes every covering corridor, even one the walker just left.
    * None means the map imposes no limit on this traversal.
    */
  def visionCutoffSeconds(graph: String, from: String, to: String): Option[Double]
}

object GuidanceIndex {
  def build(segments: Seq[LinearSegment], turnHints: Seq[TurnHint] = Nil): GuidanceIndex =
    new IndexedGuidance(segments.toList, turnHints.toList)

  private final case class Passage(occurrences: Vector[Occurrence], cutoff: Option[Double])

  private final class IndexedGuidance(
    val linearSegments: List[LinearSegment], val turnHints: List[TurnHint]
  ) extends GuidanceIndex {
    private val corridors = linearSegments.toVector.groupBy(_.graphId).map { case (graph, local) =>
      graph -> local.zipWithIndex.map { case (line, i) =>
        val ref = CorridorRef(CorridorId(graph, i), line.name)
        // Adjacent duplicates add no traversal. Keep later visits to the same node distinct.
        val nodes = line.nodes.foldLeft(Vector.empty[String]) { (acc, node) =>
          if (acc.lastOption.contains(node)) acc else acc :+ node
        }
        Corridor(ref, nodes, line.visionCutoffSeconds)
      }
    }

    override def corridor(id: CorridorId): Corridor = corridors(id.graphId)(id.localId)

    // Store each pair once, oriented by node ID. Reorient positions for the requested direction.
    private def key(graph: String, from: String, to: String): (String, String, String) =
      if (from < to) (graph, from, to) else (graph, to, from)

    private val passages = corridors.valuesIterator.flatten.flatMap { line =>
      val id = line.ref.id
      (0 until (line.nodes.size - 1)).iterator.map { i =>
        val from = line.nodes(i)
        val to = line.nodes(i + 1)
        val occurrence = Occurrence(id, i, 1)
        key(id.graphId, from, to) -> (if (from < to) occurrence else occurrence.reversed)
      }
    }.toVector.groupMap(_._1)(_._2).map { case (pair, positions) =>
      val cutoff = positions.iterator.flatMap(p => corridor(p.id).visionCutoffSeconds).minOption
      pair -> Passage(positions, cutoff)
    }

    override def occurrences(graph: String, from: String, to: String): Vector[Occurrence] = {
      val positions = passages.get(key(graph, from, to)).fold(Vector.empty[Occurrence])(_.occurrences)
      if (from < to) positions else positions.map(_.reversed)
    }

    override def visionCutoffSeconds(graph: String, from: String, to: String): Option[Double] =
      passages.get(key(graph, from, to)).flatMap(_.cutoff)

    private val hints = turnHints.toVector.groupBy(h => (h.graphId, h.fromNode, h.toNode))

    override def turns(graph: String, anchor: String, target: String): Vector[TurnHint] =
      hints.getOrElse((graph, anchor, target), Vector.empty)
  }
}

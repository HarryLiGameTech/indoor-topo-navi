package compiler

import corelang.Value
import data.{LinearSegment, TurnHint}
import guidance.{EdgeGuidanceMetadata, GuidanceIndex}
import surfacelang.TopoMapValue

sealed trait CompilationWarning extends Serializable {
  def graph: String
  def code: String
  def message: String
}

object CompilationWarning {
  final case class OversizedPath(
    graph: String, from: String, to: String, atomicCostSeconds: Double, limitSeconds: Double
  ) extends CompilationWarning {
    def code: String = "ATOMIC_PATH_EXCEEDS_VISION_CUTOFF"
    def message: String = "Add an intermediate node and split this atomic path."
  }

  final case class AdjacentDuplicate(graph: String, node: String) extends CompilationWarning {
    def code: String = "ADJACENT_DUPLICATE_LINEAR_PATH_NODE"
    def message: String = "Remove the adjacent duplicate node from this linear path."
  }
}

private[compiler] object GuidanceCompiler {
  /** Only Boolean visibility is reserved for guidance. Numeric custom objectives still see their data. */
  def splitVisibility(record: Value.RecordVal): (Value.RecordVal, EdgeGuidanceMetadata) =
    record.fields.get("transparent") match {
      case Some(Value.BoolVal(value)) =>
        (Value.RecordVal(record.fields - "transparent"), EdgeGuidanceMetadata(value))
      case _ => (record, EdgeGuidanceMetadata())
    }

  def index(maps: Map[String, TopoMapValue]): GuidanceIndex = {
    val segments = maps.iterator.flatMap { case (graph, map) =>
      map.lines.iterator.map(line => LinearSegment(graph, line.nodes.map(_.name), line.visionCutoffSeconds))
    }.toList
    val turns = maps.iterator.flatMap { case (graph, map) =>
      map.arrows.iterator.map(arrow => TurnHint(graph, arrow.anchor.name, arrow.reference.name,
        arrow.invertFacing, arrow.target.name, arrow.direction))
    }.toList
    GuidanceIndex.build(segments, turns)
  }

  /** Check evaluated declarations once per configured map, before counting either traversal
    * of a bidirectional path separately. An unused template produces no extra warnings.
    */
  def warnings(
    graphSequence: List[String], maps: Map[String, TopoMapValue], index: GuidanceIndex
  ): Vector[CompilationWarning] = {
    val warnings = Vector.newBuilder[CompilationWarning]
    for (graph <- graphSequence; map <- maps.get(graph)) {
      map.lines.foreach { line =>
        val duplicates = line.nodes.zip(line.nodes.drop(1)).collect {
          case (a, b) if a.name == b.name => a.name
        }
        duplicates.distinct.foreach(node => warnings += CompilationWarning.AdjacentDuplicate(graph, node))
      }
      map.paths.foreach { path =>
        val from = path.from.name
        val to = path.to.name
        index.visionCutoffSeconds(graph, from, to).foreach { limit =>
          if (path.normalCost > limit)
            warnings += CompilationWarning.OversizedPath(graph, from, to, path.normalCost, limit)
        }
      }
    }
    warnings.result()
  }
}

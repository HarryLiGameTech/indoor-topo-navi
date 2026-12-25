import data.*
import enums.RouteEdgeCategory.Walking
import enums.TPCCRelationship.LEFT
import guidance.{EdgeGuidanceMetadata, GuidanceIndex, NavigationGuidanceBuilder}
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatestplus.junit.JUnitRunner

@RunWith(classOf[JUnitRunner])
class GuidancePartitionTest extends AnyFlatSpec {
  private enum Kind(val seconds: Double) {
    case Free extends Kind(0)
    case Normal extends Kind(2)
    case Tight extends Kind(1)
    case Oversized extends Kind(5)
    case Opaque extends Kind(1)
    case Turn extends Kind(1)
  }

  private val floor = NavigationGraph("F")
  private val ids = Vector("A", "B", "C", "D", "E", "F")
  private val nodes = ids.map(id => GlobalNode(floor, TopoNode(id)))

  private def patterns(size: Int): Iterator[Vector[Kind]] =
    if (size == 0) Iterator.single(Vector.empty)
    else patterns(size - 1).flatMap(prefix => Kind.values.iterator.map(prefix :+ _))

  // Check a whole proposed leg directly against the declarations, without the index
  // or the builder's incremental candidate tracking. Every singleton is legal.
  private def legal(kinds: Vector[Kind], lines: List[LinearSegment], start: Int, end: Int): Boolean = {
    if (end == start + 1) return true
    val leg = kinds.slice(start, end)
    if (leg.contains(Kind.Opaque) || leg.tail.contains(Kind.Turn)) return false
    val path = ids.slice(start, end + 1)
    def covers(line: LinearSegment, nodes: Vector[String]): Boolean =
      line.nodes.containsSlice(nodes) || line.nodes.containsSlice(nodes.reverse)

    val touched = lines.filter(line => path.sliding(2).exists(pair => covers(line, pair)))
    val continuous = touched.isEmpty || touched.exists(line => covers(line, path))
    continuous && touched.flatMap(_.visionCutoffSeconds).forall(limit => leg.map(_.seconds).sum <= limit)
  }

  "Indexed guidance" should "match the minimum over every partition of short walking routes" in {
    val layouts = List(
      Nil,
      List(LinearSegment("F", ids.toList, Some(4))),
      List(LinearSegment("F", List("D", "C", "B", "A"), Some(4)),
        LinearSegment("F", List("C", "D", "E"), Some(3)))
    )
    for (size <- 1 to 5; kinds <- patterns(size); layout <- layouts) {
      val edges = kinds.zipWithIndex.map { case (kind, i) =>
        RouteEdge(nodes(i), nodes(i + 1), kind.seconds, Walking, "Walk",
          guidance = EdgeGuidanceMetadata(transparent = kind != Kind.Opaque))
      }
      val lines = layout ++ kinds.indices.collect { case i if kinds(i) == Kind.Tight =>
        LinearSegment("F", List("X", ids(i), ids(i + 1)), Some(2))
      }
      val hints = kinds.indices.collect { case i if i > 0 && kinds(i) == Kind.Turn =>
        TurnHint("F", ids(i), ids(i - 1), true, ids(i + 1), LEFT)
      }
      val valid = Array.tabulate(size, size + 1)((i, j) => j > i && legal(kinds, lines, i, j))
      val minimum = (0 until (1 << (size - 1))).iterator.flatMap { mask =>
        val cuts = (1 until size).filter(i => (mask & (1 << (i - 1))) != 0)
        val ranges = (0 +: cuts).zip(cuts :+ size)
        Option.when(ranges.forall((start, end) => valid(start)(end)))(ranges.size)
      }.min

      val legs = NavigationGuidanceBuilder.build(edges, GuidanceIndex.build(lines, hints)).legs
      val boundaries = legs.scanLeft(0)((count, leg) => count + leg.edges.size)
      withClue(s"Edges $kinds, corridors $lines, boundaries $boundaries: ") {
        assert(legs.size == minimum)
        assert(boundaries.zip(boundaries.tail).forall((start, end) => valid(start)(end)))
        assert(legs.flatMap(_.edges) == edges)
      }
    }
  }
}

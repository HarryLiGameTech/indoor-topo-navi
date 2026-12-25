package guidance

final case class LinearPathName(value: String)

/** The declaration's position within its graph in one compiled snapshot. */
final case class CorridorId(graphId: String, localId: Int)
final case class CorridorRef(id: CorridorId, name: Option[LinearPathName])

final case class Corridor(
  ref: CorridorRef,
  nodes: Vector[String],
  visionCutoffSeconds: Option[Double]
) {
  require(visionCutoffSeconds.forall(s => s.isFinite && s > 0),
    "A corridor visibility cutoff must be finite and positive when provided")

  // Only corridors used to orient an arrow need this lookup. A reference may occur on both sides.
  private lazy val positions = nodes.indices.groupBy(nodes)
  private[guidance] def positionsOf(node: String): IndexedSeq[Int] =
    positions.getOrElse(node, Vector.empty)
}

/** A traversal from nodes(fromIndex) to nodes(fromIndex + delta) in one corridor. */
final case class Occurrence(id: CorridorId, fromIndex: Int, delta: Int) {
  require(delta == 1 || delta == -1, "A corridor traversal must move by one position")

  def continues(previous: Occurrence): Boolean = this == previous.next

  /** Expected position if the walk continues in this direction. */
  private[guidance] def next: Occurrence = copy(fromIndex = fromIndex + delta)

  private[guidance] def reversed: Occurrence = Occurrence(id, fromIndex + delta, -delta)
}

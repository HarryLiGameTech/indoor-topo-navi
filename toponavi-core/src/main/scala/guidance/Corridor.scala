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
}

/** A traversal from nodes(fromIndex) to nodes(fromIndex + delta) in one corridor. */
final case class Occurrence(id: CorridorId, fromIndex: Int, delta: Int) {
  require(delta == 1 || delta == -1, "A corridor traversal must move by one position")

  def continues(previous: Occurrence): Boolean =
    id == previous.id && delta == previous.delta && fromIndex == previous.fromIndex + previous.delta

  private[guidance] def reversed: Occurrence = Occurrence(id, fromIndex + delta, -delta)
}

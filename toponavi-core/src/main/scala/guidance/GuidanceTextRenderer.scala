package guidance

/** Human-readable endpoint shared by the route text and the step's display label. */
private[guidance] object WalkLabels {
  def continuation(walk: WalkLeg): String = {
    val seconds = walk.edges.iterator.map(WalkLeg.traversalSeconds).sum
    if (seconds == 0) "Continue" else s"Continue for ${seconds.bigDecimal.stripTrailingZeros.toPlainString}s"
  }
}

object GuidanceTextRenderer {
  def render(guidance: NavigationGuidance, totalCost: Double): String = {
    val legs = guidance.legs
    if (legs.isEmpty) return "No movement required."

    val header = s"${legs.size}-step route · ${totalCost.toInt}s (~${(totalCost / 60).toInt} min)"
    val body = legs.iterator.zipWithIndex.map { case (leg, i) => formatLeg(leg, i + 1) }.mkString("\n\n")
    s"$header\n\n$body"
  }

  private def abbreviate(names: Vector[String]): String =
    if (names.size <= 6) names.mkString(" → ")
    else names.take(2).mkString(" → ") + s" ··· (+${names.size - 3} more) ··· " + names.last

  private def formatLeg(leg: GuidanceLeg, step: Int): String = leg match {
    case walk: WalkLeg =>
      val names = walk.waypoints.map(_.localNode.identifier)
      val description =
        if (walk.hiddenEnd) {
          val via = if (walk.hiddenStart) names else names.drop(1)
          WalkLabels.continuation(walk) + (if (via.isEmpty) "" else s" via ${abbreviate(via)}")
        } else if (names.isEmpty)
          s"${walk.edges.head.source.localNode.identifier} → ${walk.edges.last.target.localNode.identifier}"
        else abbreviate(names)
      val turn = walk.turnAtStart.map(h => s"[Turn ${h.direction}] ").getOrElse("")
      val movement =
        if (walk.matchingCorridors.nonEmpty) "Follow the corridor"
        else if (walk.segment.isDefined) "Walk (straight)"
        else "Walk"
      s"Step $step | $turn$movement | ${walk.graphId} | ${walk.costSeconds.toInt}s\n  $description"
    case NonWalkingLeg(edge) =>
      s"Step $step | ${edge.movementDescription} | ${edge.cost.toInt}s"
  }
}

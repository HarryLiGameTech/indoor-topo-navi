package compiler

sealed trait CompilationWarning extends Serializable {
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

  final case class ElevatorEligibilityUnverified(
    transport: String, check: String, missingUserParameters: List[String], missingElevatorParameters: List[String]
  ) extends CompilationWarning {
    def code: String = "ELEVATOR_ELIGIBILITY_UNVERIFIED"

    def unverifiedParts: List[String] = {
      if (check != "cargo_dimensions") Nil
      else if (missingUserParameters.nonEmpty) List("cabin", "doorway")
      else missingElevatorParameters.map {
        case "doorWidth" | "doorHeight" => "doorway"
        case _ => "cabin"
      }.distinct
    }

    def message: String = {
      val subject = check match {
        case "passenger_capacity" => "Passenger capacity"
        case "carrying_load" => "Carrying load"
        case "cargo_dimensions" => unverifiedParts.mkString(" and ").capitalize + " fit"
      }
      s"$subject could not be verified for $transport. Missing " +
        (missingUserParameters ++ missingElevatorParameters).mkString(", ") + "."
    }
  }
}

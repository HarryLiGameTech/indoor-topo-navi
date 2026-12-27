package compiler

import compiler.CompilationWarning.ElevatorEligibilityUnverified
import corelang.{Env, Identifier, Type, Value}
import surfacelang.Params

/** The optional invocation keys have the same contract for HTTP and both compiler entry points. */
object ElevatorConstraints {
  private val item = List("itemLength", "itemWidth", "itemHeight")
  private val cabin = List("length", "width", "height")
  private val door = List("doorWidth", "doorHeight")

  def userType(name: String): Option[String] = name match {
    case "persons" => Some("Int")
    case "aggregatedWeight" => Some("Numeric")
    case _ if item.contains(name) => Some("Numeric")
    case _ => None
  }

  def validRange(name: String, value: Double): Boolean =
    value.isFinite && (if (item.contains(name)) value > 0 else value >= 0)

  def declarationError(name: String, declared: String): Option[String] =
    userType(name).collect {
      case expected if declared != "Int" && !(expected == "Numeric" && declared == "Float") =>
        s"Root parameter '$name' must be $expected, got $declared"
    }

  /** Capture the supplied values before definitions in root or a transport can shadow them. */
  private[compiler] def inputs(params: Map[String, Value], declarations: Params): Map[String, Value] = {
    val declared = declarations.toMap
    for ((name, tpe) <- declarations if userType(name).isDefined) {
      val label = tpe match {
        case Type.IntType => "Int"
        case Type.FloatType => "Float"
        case other => other.toString
      }
      declarationError(name, label).foreach(message => throw new IllegalArgumentException(message))
      require(params.contains(name), s"Missing declared root parameter '$name'")
    }
    for {
      (name, value) <- params
      expected <- userType(name)
    } yield {
      val normalized = (value, declared.get(name)) match {
        case (Value.IntVal(n), Some(Type.FloatType)) if validRange(name, n.toDouble) => Value.FloatVal(n.toDouble)
        case (v @ Value.IntVal(n), _) if validRange(name, n.toDouble) => v
        case (v @ Value.FloatVal(n), tpe) if expected == "Numeric" && !tpe.contains(Type.IntType) && validRange(name, n) => v
        case _ => throw new IllegalArgumentException(s"Invalid user parameter '$name', expected " +
          (if (item.contains(name)) "positive" else "nonnegative") +
          (if (declared.get(name).contains(Type.IntType)) " Int" else s" $expected"))
      }
      name -> normalized
    }
  }

  /** A true requirement means no known violation. Missing operands are reported independently. */
  private[compiler] def elaborate(
    name: String, local: Env, user: Map[String, Value], warn: CompilationWarning => Unit
  ): Value.BoolVal = {
    val fields = local.getValue(Identifier.Symbol("params")) match {
      case Some(Value.RecordVal(values)) => values
      case _ => throw new IllegalArgumentException(s"Elevator '$name' requires a 'params' record")
    }
    for (key <- List("capacity", "duty"); value <- fields.get(key)) {
      require(value match {
        case Value.IntVal(n) => n > 0 && n.isValidInt
        case _ => false
      }, s"Elevator '$name' params.$key must be a positive 32-bit Int")
    }
    for (key <- cabin ++ door; value <- fields.get(key)) {
      require(value match {
        case Value.IntVal(n) => n > 0
        case Value.FloatVal(n) => n.isFinite && n > 0
        case _ => false
      }, s"Elevator '$name' params.$key must be a positive finite number")
    }

    def report(check: String, requested: List[String], limits: List[String]): Unit = {
      val missingUser = requested.filterNot(user.contains)
      val missingLimits = limits.filterNot(fields.contains)
      if (missingUser.nonEmpty || missingLimits.nonEmpty)
        warn(ElevatorEligibilityUnverified(name, check, missingUser, missingLimits))
    }
    val cargo = item.exists(user.contains)
    report("passenger_capacity", List("persons"), List("capacity"))
    report("carrying_load", List("aggregatedWeight"), List("duty"))
    if (cargo) report("cargo_dimensions", item, cabin ++ door)

    // Preserve exact integral values even when a mixed comparison crosses 2^53.
    def within(actual: String, limit: String): Boolean = (user.get(actual), fields.get(limit)) match {
      case (None, _) | (_, None) => true
      case (Some(Value.IntVal(a)), Some(Value.IntVal(b))) => a <= b
      case (Some(Value.FloatVal(a)), Some(Value.FloatVal(b))) => a <= b
      case (Some(Value.IntVal(a)), Some(Value.FloatVal(b))) => BigDecimal(a) <= BigDecimal.exact(b)
      case (Some(Value.FloatVal(a)), Some(Value.IntVal(b))) => BigDecimal.exact(a) <= BigDecimal(b)
      case _ => throw new IllegalStateException("Expected validated elevator measurements")
    }

    // The same side must fit across the opening and the cabin in one upright orientation.
    def fits(depth: String, across: String): Boolean =
      within(depth, "length") && within(across, "width") && within(across, "doorWidth")

    Value.BoolVal(within("persons", "capacity") && within("aggregatedWeight", "duty") &&
      (!cargo || (within("itemHeight", "height") && within("itemHeight", "doorHeight") &&
        (fits("itemLength", "itemWidth") || fits("itemWidth", "itemLength")))))
  }
}

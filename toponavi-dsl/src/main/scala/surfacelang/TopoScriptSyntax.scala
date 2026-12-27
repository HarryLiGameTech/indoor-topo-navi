package surfacelang

import corelang.Value.BoolVal
import corelang.{Env, Environment, Expr, Identifier, Interpreter, Term, Type, TypeOnlyEnvironment, Value}
import cp.util.Graph
import enums.TPCCRelationship

trait SurfaceSyntax

// AST
type Params = List[(String, Type)]
type Data = Expr.Record

trait SyntaxNameSpace {
  def env: Environment[Identifier, Type, Expr]

  final def lookup(name: String): Expr = {
    env.getValue(Identifier.Symbol(name))
      .getOrElse(throw new RuntimeException(s"Term '$name' not found in env"))
  }

  final def synthesisEnv(using topoEnv: TopoEnvironment): Environment[Identifier, Type, Value] = {
    val currentEnv = this.env

    // 1. Start with the incoming environment's type context + local types
    val typeEnvWithLocals = TypeOnlyEnvironment(topoEnv.env.typeEnv.types ++ currentEnv.typeEnv.types)
    
    // 2. Evaluate each definition in the local environment
    val localTerms = currentEnv.values.map { (id, expr) => (id, expr.toTerm(typeEnvWithLocals)) }

    // Collect symbols to determining the evaluation order (topological sort)
    val localSymbolNames = localTerms.keys.collect { case Identifier.Symbol(name) => name }.toSet

    var graph = Graph.directed[String].addVertices(localSymbolNames)

    localTerms.foreach {
      case (Identifier.Symbol(name), term) =>
        term.collectSymbols.foreach { dep =>
           if (localSymbolNames.contains(dep)) {
             // dependency 'dep' must be evaluated before 'name'
             graph = graph.addEdge(dep, name)
           }
        }
      case _ => // Should not happen for definitions in Surface syntax usually
    }

    val sortedNames = graph.topologicalSort.getOrElse(
      throw new RuntimeException("Cycle detected or sorting failed in definitions: " + graph.toString)
    )

    // Evaluate in topological order
    // Accessing `topoEnv.env` gives the base environment (globals/imports)
    // We accumulate local values
    val localValues = sortedNames.foldLeft(Map.empty[Identifier, Value]) { (accValues, name) =>
      val id = Identifier.Symbol(name)
      val term = localTerms(id)

      // Evaluation environment includes base env + currently evaluated local values
      val evalEnv = Environment(
        types = typeEnvWithLocals.types,
        values = topoEnv.env.values ++ accValues
      )

      val value = term.eval(using evalEnv)
      accValues + (id -> value)
    }

    // 3. Create a new Env with these values
    Environment[Identifier, Type, Value](
      types = currentEnv.types,
      values = localValues
    )
  }
}

trait Elaborateable[T] {
  def elaborate(using topoEnv: TopoEnvironment): T
}

trait ConstrainedElaborateable[T] extends Elaborateable[Option[T]] {
  // Each expr is evaluated against topoEnv.env as a Bool.
  // Named constraints (e.g. `requires TenantsOnly`) are simply Expr.Var references
  // that resolve to a BoolVal already registered in topoEnv.env by the enclosing surface body.
  def constraints: Iterable[Expr]
  def constrainedElaborate(using topoEnv: TopoEnvironment): T
  override def elaborate(using topoEnv: TopoEnvironment): Option[T] = {
    val allPass = constraints.forall { expr =>
      Interpreter.eval(expr.toTerm(topoEnv.env))(using topoEnv.env) match {
        case BoolVal(b) => b
        case other => throw new RuntimeException(
          s"Constraint expression must evaluate to Bool, got: $other"
        )
      }
    }
    if allPass then Some(this.constrainedElaborate) else None
  }
}

case class UncertainAccessExpr(
  conditionNames: List[String],
  reason: Option[String]
) extends SurfaceSyntax with Elaborateable[Option[UncertainAccessValue]] {
  override def elaborate(using topoEnv: TopoEnvironment): Option[UncertainAccessValue] = {
    val evaluated = conditionNames.map { name =>
      val satisfied = Interpreter.eval(Expr.Var(name).toTerm(topoEnv.env))(using topoEnv.env) match {
        case BoolVal(value) => value
        case other => throw new RuntimeException(
          s"Subject-to condition must evaluate to Bool, got: $other"
        )
      }
      UncertaintyReasonValue(name, reason, satisfied)
    }
    Option.when(evaluated.nonEmpty)(UncertainAccessValue(evaluated))
  }
}

// Root TopoMap definition
case class RootExpr(
  name: String,
  params: Params = List.empty, // paramName -> type
  env: Environment[Identifier, Type, Expr] = Environment.empty,
  data: List[Data] = List.empty,
  constraints: List[ConstraintExpr] = List.empty
) extends SurfaceSyntax with SyntaxNameSpace with Elaborateable[RootValue] {
  
  override def elaborate(using topoEnv: TopoEnvironment): RootValue = {
    // Evaluate root definitions in dependency order before constraints use them.
    val evaluatedEnv = this.synthesisEnv
    val envWithCore = topoEnv.merge(evaluatedEnv)

    // Evaluate each named constraint and bind its BoolVal result into the core env by name,
    // so that `requires <Name>` in child elements resolves as a plain Expr.Var lookup.
    val envWithConstraints = constraints.foldLeft(envWithCore) { (acc, c) =>
      acc.copy(env = acc.env.addValueVar(Identifier.Symbol(c.name), c.elaborate(using acc)))
    }

    RootValue(
      name = name,
      params = params,
      context = envWithConstraints.env
    )
  }
}

// Submap definition
case class SubTopoMapExpr(
  name: String,
  params: Params = List.empty,
  env: Environment[Identifier, Type, Expr] = Environment.empty,
  data: List[Data] = List.empty,
  nodes: List[TopoNodeExpr] = List.empty,
  paths: List[AtomicPathExpr] = List.empty,
  arrows: List[DirectionalArrowExpr] = List.empty,
  linearPaths: List[LinearPathExpr] = List.empty,
  constraints: List[ConstraintExpr] = List.empty,
  managementDomainOverride: Option[String] = None
) extends SurfaceSyntax with SyntaxNameSpace with Elaborateable[TopoMapValue] {

  override def elaborate(using topoEnv: TopoEnvironment): TopoMapValue = {
    val newEnvValues = this.synthesisEnv

    // Merge local definitions into the topological environment so that nodes and paths
    // can access variables defined in this scope.
    val envWithCore = topoEnv.merge(newEnvValues)

    // Evaluate each named constraint and bind its BoolVal result into the core env by name,
    // so that `requires <Name>` in atomic-paths resolves as a plain Expr.Var lookup.
    val envWithConstraints = constraints.foldLeft(envWithCore) { (acc, c) =>
      acc.copy(env = acc.env.addValueVar(Identifier.Symbol(c.name), c.elaborate(using acc)))
    }

    val elaboratedNodes = nodes.map(_.elaborate(using envWithConstraints))

    // Add nodes to environment so paths can find them
    val envWithNodes = envWithConstraints.copy(
      nodes = envWithConstraints.nodes ++ elaboratedNodes.map(n => n.name -> n)
    )

    TopoMapValue(
      name = name,
      nodes = elaboratedNodes.toSet,
      // Keep source order for otherwise tied parallel traversals, independent of their guidance data.
      paths = paths.flatMap(_.elaborate(using envWithNodes)),
      arrows = arrows.map(_.elaborate(using envWithNodes)).toSet,
      lines = linearPaths.map(_.elaborate(using envWithNodes)),
      context = newEnvValues,
      managementDomainOverride = managementDomainOverride
    )
  }
}

case class StationDef(
  label: String,
  node: TopoNodeRef,
  data: Data,
  constraints: List[Expr] = List.empty,
  departConstraints: List[Expr] = List.empty,
  arriveConstraints: List[Expr] = List.empty,
  uncertainAccess: Option[UncertainAccessExpr] = None,
  departUncertainAccess: Option[UncertainAccessExpr] = None,
  arriveUncertainAccess: Option[UncertainAccessExpr] = None,
  outOfOrder: Boolean = false
)

case class RidePolicyExpr(
  source: String,
  target: String,
  constraints: List[Expr]
) extends SurfaceSyntax

case class TransportDirectionExpr(
  source: String,
  target: String,
  bidirectional: Boolean
) extends SurfaceSyntax {
  def elaborate(stations: List[StationDef], transportName: String)(using TopoEnvironment): Set[(TopoNodeRefValue, TopoNodeRefValue)] = {
    def resolve(label: String): TopoNodeRefValue = stations.filter(_.label == label) match {
      case List(station) => station.node.elaborate
      case Nil => throw new RuntimeException(s"Unknown direction station label '$label' in transport '$transportName'")
      case _ => throw new RuntimeException(s"Duplicate station label '$label' in transport '$transportName'")
    }

    val from = resolve(source)
    val to = resolve(target)
    if (from == to) {
      throw new RuntimeException(s"Direction in transport '$transportName' must connect distinct stations")
    }
    if (bidirectional) Set(from -> to, to -> from) else Set(from -> to)
  }
}

case class TransportExpr(
  name: String,
  surfaceType: String = "Elevator", // e.g., "Elevator", "Escalator", "Stairs"
  stations: List[StationDef],
  env: Environment[Identifier, Type, Expr] = Environment.empty,
  data: Data,
  constraints: List[ConstraintExpr] = List.empty,
  ridePolicies: List[RidePolicyExpr] = List.empty,
  direction: Option[TransportDirectionExpr] = None
) extends SyntaxNameSpace with SurfaceSyntax with Elaborateable[TransportValue] {
  override def elaborate(using topoEnv: TopoEnvironment): TransportValue =
    elaborateWithRequirement(_ => None)

  /** Additional requirements arrive in the same form as an elaborated named constraint. */
  def elaborateWithRequirement(
    additional: Env => Option[(Identifier, Value.BoolVal)]
  )(using topoEnv: TopoEnvironment): TransportValue = {
    val rideDirections = direction.map { declaration =>
      if (surfaceType != "Escalator") {
        throw new RuntimeException(s"direction is only supported for Escalator transports, got '$surfaceType' in '$name'")
      }
      declaration.elaborate(stations, name)
    }

    // Evaluate local definitions (e.g., let bindings inside the transport block)
    val localCtx = this.synthesisEnv
    // Create an environment that includes both global values and local definitions
    val envWithLocals = topoEnv.merge(localCtx)

    // Evaluate each named constraint and bind its BoolVal into the env by name,
    // so that `requires <Name>` on stations resolves as a plain Expr.Var lookup.
    def bind(e: TopoEnvironment, id: Identifier, value: Value.BoolVal): TopoEnvironment =
      e.copy(env = e.env.addValueVar(id, value))

    val authored = constraints.foldLeft(envWithLocals) { (acc, c) =>
      bind(acc, Identifier.Symbol(c.name), c.elaborate(using acc))
    }
    val extra = additional(localCtx)
    val envWithConstraints = extra.foldLeft(authored) { case (acc, (id, value)) => bind(acc, id, value) }
    val refs = extra.toList.map { case (id, _) => Expr.Var(id) }

    def constraintsPass(constraints: List[Expr]): Boolean = constraints.forall { expr =>
      Interpreter.eval(expr.toTerm(envWithConstraints.env))(using envWithConstraints.env) match {
        case Value.BoolVal(b) => b
        case other => throw new RuntimeException(s"Transport constraint must evaluate to Bool, got: $other")
      }
    }

    TransportValue(
      name = name,
      surfaceType = this.surfaceType,
      stations = stations.map { station =>
        // Append last so a failed implicit check cannot hide an invalid authored reference.
        val departAllowed = constraintsPass(station.constraints ++ station.departConstraints ++ refs)
        val arriveAllowed = constraintsPass(station.constraints ++ station.arriveConstraints ++ refs)

        // Strict Validation: Ensure the referenced node exists
        if (topoEnv.resolveNode(station.node.fromMapName, station.node.nodeName).isEmpty) {
          throw new RuntimeException(s"Station refers to unknown node: ${station.node.fromMapName}::${station.node.nodeName}")
        }

        val nodeValue = station.node.elaborate
        val stationDataVal = Interpreter.eval(station.data.toTerm(envWithConstraints.env))(using envWithConstraints.env) match {
          case rv: Value.RecordVal => rv
          case other => throw new RuntimeException(s"Station data must evaluate to RecordVal, got: $other")
        }

        val permission = if (station.outOfOrder) {
          Some("NoAccess")
        } else {
          (arriveAllowed, departAllowed) match {
            case (true, true)   => None
            case (true, false)  => Some("ArriveOnly")
            case (false, true)  => Some("DepartOnly")
            case (false, false) => Some("NoAccess")
          }
        }
        val finalDataVal: Value.RecordVal = permission match {
          case Some(value) => Value.RecordVal(stationDataVal.fields + ("_permission" -> Value.StringVal(value)))
          case None        => stationDataVal
        }
        (nodeValue, finalDataVal)
      },
      stationLabels = stations.map(station => station.node.elaborate -> station.label).toMap,
      rideDirections = rideDirections,
      // Use envWithConstraints to allow transport data to reference local variables
      data = Interpreter.eval(data.toTerm(envWithConstraints.env))(using envWithConstraints.env) match {
        case rv: Value.RecordVal => rv
        case other => throw new RuntimeException(s"Transport data must evaluate to RecordVal, got: $other")
      },
      context = localCtx,
      ridePolicies = ridePolicies.map { policy =>
        RidePolicyValue(
          source = policy.source,
          target = policy.target,
          allowed = constraintsPass(policy.constraints)
        )
      },
      stationUncertainAccess = stations.flatMap { station =>
        val common = station.uncertainAccess.flatMap(_.elaborate(using envWithConstraints))
        val departure = common.orElse(
          station.departUncertainAccess.flatMap(_.elaborate(using envWithConstraints)))
        val arrival = common.orElse(
          station.arriveUncertainAccess.flatMap(_.elaborate(using envWithConstraints)))
        Option.when(departure.nonEmpty || arrival.nonEmpty)(
          station.node.elaborate -> StationUncertainAccessValue(departure, arrival)
        )
      }.toMap
    )
  }
}

// Node definition
case class TopoNodeExpr(
  name: String,
  data: Data
) extends SurfaceSyntax with Elaborateable[TopoNodeValue] {

  override def elaborate(using topoEnv: TopoEnvironment): TopoNodeValue = {
    Interpreter.eval(data.toTerm(topoEnv.env))(using topoEnv.env) match {
      case rv: Value.RecordVal => TopoNodeValue(
        name = name,
        context = topoEnv.env,
        data = rv
      )
      case other => throw new RuntimeException(s"Node data must evaluate to RecordVal, got: $other")
    }
  }
}

// Path definition
case class AtomicPathExpr(
  from: String,
  to: String,
  bidirectional: Boolean,
  data: Data,
  override val constraints: List[Expr],
  uncertainAccess: Option[UncertainAccessExpr] = None
) extends SurfaceSyntax with ConstrainedElaborateable[AtomicPathValue] {
  override def constrainedElaborate(using topoEnv: TopoEnvironment): AtomicPathValue = {
    Interpreter.eval(data.toTerm(topoEnv.env))(using topoEnv.env) match {
      case rv: Value.RecordVal => AtomicPathValue(
        from = topoEnv.nodes.getOrElse(from, throw RuntimeException(s"No such node in topoEnv: $from")),
        to = topoEnv.nodes.getOrElse(to, throw RuntimeException(s"No such node in topoEnv: $to")),
        bidirectional = bidirectional,
        data = rv,
        context = topoEnv.env,
        uncertainAccess = uncertainAccess.flatMap(_.elaborate)
      )
      case other => throw new RuntimeException(s"Path data must evaluate to RecordVal, got: $other")
    }
  }
}

case class DirectionalArrowExpr(
  anchorName: String,
  referenceName: String,
  invertFacing: Boolean,
  targetName: String,
  direction: TPCCRelationship
) extends SurfaceSyntax with Elaborateable[DirectionalArrowValue] {
  override def elaborate(using topoEnv: TopoEnvironment): DirectionalArrowValue = {
    DirectionalArrowValue(
      anchor = topoEnv.nodes.getOrElse(anchorName, throw RuntimeException(s"No such node in topoEnv: $anchorName")),
      reference = topoEnv.nodes.getOrElse(referenceName, throw RuntimeException(s"No such node in topoEnv: $referenceName")),
      invertFacing = invertFacing,
      target = topoEnv.nodes.getOrElse(targetName, throw RuntimeException(s"No such node in topoEnv: $targetName")),
      direction = direction,
      context = topoEnv.env
    )
  }
}

case class LinearPathExpr(
  nodeNames: List[String],
  data: Data = Expr.Record(Map.empty)
) extends SurfaceSyntax with Elaborateable[LinearPathValue] {
  override def elaborate(using topoEnv: TopoEnvironment): LinearPathValue = {
    val nodes = nodeNames.map { name =>
      topoEnv.nodes.getOrElse(name, throw RuntimeException(s"No such node in topoEnv: $name"))
    }
    val fields = Interpreter.eval(data.toTerm(topoEnv.env))(using topoEnv.env) match {
      case Value.RecordVal(values) => values
      case _ => throw new RuntimeException("linear-path attributes must be a record")
    }
    val cutoff = fields.get("vision_cutoff").map { field =>
      val seconds = field match {
        case Value.IntVal(value) => value.toDouble
        case Value.FloatVal(value) => value
        case _ => throw new RuntimeException("linear-path vision_cutoff must be an Int or Float")
      }
      if (!seconds.isFinite || seconds <= 0)
        throw new RuntimeException("linear-path vision_cutoff must be finite and positive")
      seconds
    }
    LinearPathValue(nodes, topoEnv.env, cutoff)
  }
}

case class TopoNodeRef(
  fromMapName: String,
  nodeName: String
) extends SurfaceSyntax with SyntaxNameSpace with Elaborateable[TopoNodeRefValue]{
  val env: Environment[Identifier, Type, Expr] = Environment.empty
  override def elaborate(using topoEnv: TopoEnvironment): TopoNodeRefValue =
    TopoNodeRefValue(fromMapName, nodeName)
}

case class TopoMapRef(
  name: String
) extends SurfaceSyntax with SyntaxNameSpace with Elaborateable[TopoMapRefValue]{
  val env: Environment[Identifier, Type, Expr] = Environment.empty
  override def elaborate(using topoEnv: TopoEnvironment): TopoMapRefValue = TopoMapRefValue(name)
}

case class VehicleRef(
  name: String
) extends SurfaceSyntax with SyntaxNameSpace with Elaborateable[TopoMapValue]{
  val env: Environment[Identifier, Type, Expr] = Environment.empty
  override def elaborate(using topoEnv: TopoEnvironment): TopoMapValue = ??? // TODO
}

case class GlobalConfigExpr(
  submaps: List[TopoMapRef],
  vehicles: List[VehicleRef],
  submapUsages: Map[TopoMapRef, List[String]] = Map.empty,
  orderedSubmapNames: List[String] = List.empty,
  configuredManagementDomains: Map[String, String] = Map.empty
) extends SurfaceSyntax

// Named compile-time constraint: a set of boolean predicates evaluated against invocation params.
// elaborate() returns a BoolVal — true iff ALL predicates hold — so it can be bound
// directly into the core env by name and resolved via a plain Expr.Var lookup.
case class ConstraintExpr(
  name: String,
  predicates: List[Expr]
) extends SurfaceSyntax with Elaborateable[Value.BoolVal] {
  override def elaborate(using topoEnv: TopoEnvironment): Value.BoolVal = {
    val result = predicates.forall { predExpr =>
      Interpreter.eval(predExpr.toTerm(topoEnv.env))(using topoEnv.env) match {
        case Value.BoolVal(b) => b
        case other => throw new RuntimeException(
          s"Constraint '$name': predicate must evaluate to Bool, got: $other"
        )
      }
    }
    Value.BoolVal(result)
  }
}


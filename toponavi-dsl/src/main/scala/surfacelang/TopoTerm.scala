package surfacelang

import corelang.Value.RecordVal
import corelang.{Env, Type, Value}
import enums.TPCCRelationship

type Context = Env

case class RootValue(
  name: String,
  params: List[(String, Type)],
  context: Context,
) {
  
}

case class TransportValue(
  name: String,
  surfaceType: String,
  stations: List[(TopoNodeRefValue, Value.RecordVal)],
  stationLabels: Map[TopoNodeRefValue, String],
  data: Value.RecordVal,
  context: Context,
  ridePolicies: List[RidePolicyValue] = List.empty,
  stationUncertainAccess: Map[TopoNodeRefValue, StationUncertainAccessValue] = Map.empty,
  rideDirections: Option[Set[(TopoNodeRefValue, TopoNodeRefValue)]] = None
)

case class UncertaintyReasonValue(
  conditionType: String,
  reason: Option[String],
  conditionSatisfied: Boolean
)

case class UncertainAccessValue(
  uncertaintyReasons: List[UncertaintyReasonValue]
)

case class StationUncertainAccessValue(
  departure: Option[UncertainAccessValue] = None,
  arrival: Option[UncertainAccessValue] = None
)

case class RidePolicyValue(
  source: String,
  target: String,
  allowed: Boolean
)

case class TopoMapValue(
  name: String,
  nodes: Set[TopoNodeValue],
  paths: List[AtomicPathValue],
  lines: List[LinearPathValue],
  arrows: Set[DirectionalArrowValue],
  context: Context,
  managementDomainOverride: Option[String] = None
)

case class TopoNodeValue(
  name: String,
  context: Context,
  data: Value.RecordVal
) {
  
}

case class AtomicPathValue(
  from: TopoNodeValue,
  to: TopoNodeValue,
  bidirectional: Boolean,
  data: Value.RecordVal,
  context: Context,
  uncertainAccess: Option[UncertainAccessValue] = None
) {
  lazy val normalCost: Double = data.fields.get("cost") match {
    case Some(Value.FloatVal(value)) => value
    case Some(Value.IntVal(value)) => value.toDouble
    case _ => throw new RuntimeException("Must contain a 'cost' field of type int or float in path data")
  }
}

case class LinearPathValue(
  nodes: List[TopoNodeValue],
  context: Context,
  visionCutoffSeconds: Option[Double] = None
)

case class DirectionalArrowValue(
  anchor: TopoNodeValue,
  reference: TopoNodeValue,
  invertFacing: Boolean,
  target: TopoNodeValue,
  direction: TPCCRelationship, // e.g., "LEFT", "RIGHT", "FORWARD", "BACKWARD"
  context: Context
)

case class TopoNodeRefValue(
  fromMapName: String,
  nodeName: String
)

case class TopoMapRefValue(name: String)

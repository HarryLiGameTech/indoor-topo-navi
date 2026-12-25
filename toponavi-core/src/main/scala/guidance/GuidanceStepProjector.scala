package guidance

import data.{GlobalNode, RouteEdge, RouteNodeInfoProjection, TopoNode, UncertainAccess}

import java.util.{LinkedHashMap, List as JList, Map as JMap}
import scala.jdk.CollectionConverters.*

object GuidanceStepProjector {
  /** Each projection owns its Java maps. Only the immutable guidance is shared. */
  def project(guidance: NavigationGuidance): JList[JMap[String, Object]] =
    guidance.legs.zipWithIndex.map { case (leg, i) => projectLeg(leg, i + 1) }.asJava

  private def projectLeg(leg: GuidanceLeg, step: Int): JMap[String, Object] = {
    val result = new LinkedHashMap[String, Object]()
    result.put("step", Int.box(step))
    leg match {
      case walk: WalkLeg =>
        val nodes = walk.waypoints.map(_.localNode)
        val first = walk.edges.head.source.localNode
        val last = walk.edges.last.target.localNode
        result.put("type", if (walk.followsCorridor) "WalkStraight" else "Walk")
        result.put("graph", walk.graphId)
        if (walk.legacyLabels) {
          result.put("from", label(nodes.headOption.getOrElse(first).identifier, first))
          // The legacy display field takes its description from the final edge's source.
          result.put("to", label(nodes.lastOption.getOrElse(last).identifier, walk.edges.last.source.localNode))
        } else {
          result.put("from", if (walk.hiddenStart) "Current position" else label(first.identifier, first))
          result.put("to", if (walk.hiddenEnd) WalkLabels.continuation(walk) else label(last.identifier, last))
        }
        result.put("namedWaypoints", nodes.map(node => label(node.identifier, node)).asJava)
        result.put("waypoints", projectWaypoints(walk.waypoints, walk.hiddenStart, walk.hiddenEnd))
        walk.turnAtStart.foreach { turn =>
          result.put("turnDirection", turn.direction.toString)
          result.put("turnAtNode", turn.atNode)
        }
        if (walk.remarks.nonEmpty) result.put("remarks", walk.remarks.map(projectRemark).asJava)
      case NonWalkingLeg(edge) =>
        result.put("type", edge.category.toString)
        result.put("description", edge.movementDescription)
        result.put("fromGraph", edge.source.owningGraph.identifier)
        result.put("toGraph", edge.target.owningGraph.identifier)
        result.put("waypoints", projectWaypoints(leg.waypoints))
    }
    result.put("costSeconds", Double.box(leg.costSeconds))
    putTraversalMetadata(result, leg.edges)
    putUncertainAccess(result, leg.edges)
    result
  }

  private def label(id: String, node: TopoNode): String =
    s"$id (${node.attributes.getOrElse("description", "{NO-DESCRIPTION-FOUND}")})"

  private def projectRemark(remark: GuidanceRemark): JMap[String, Object] = {
    val result = new LinkedHashMap[String, Object]()
    remark match {
      case GuidanceRemark.AmbiguousTurn => result.put("code", "AMBIGUOUS_TURN")
      case GuidanceRemark.AtomicPathExceedsVisionCutoff(cost, limit) =>
        result.put("code", "ATOMIC_PATH_EXCEEDS_VISION_CUTOFF")
        result.put("atomicCostSeconds", Double.box(cost))
        result.put("limitSeconds", Double.box(limit))
    }
    result
  }

  private def projectWaypoints(
    nodes: Vector[GlobalNode], hiddenStart: Boolean = false, hiddenEnd: Boolean = false
  ): JList[JMap[String, Object]] =
    nodes.zipWithIndex.map { case (node, index) =>
      RouteNodeInfoProjection.project(
        node,
        isIntermediate = (hiddenStart || index > 0) && (hiddenEnd || index < nodes.size - 1),
        isTrivialFallback = RouteNodeInfoProjection.isTrivialNode(node.localNode)
      )
    }.asJava

  private def putTraversalMetadata(target: JMap[String, Object], edges: Vector[RouteEdge]): Unit = {
    val metadata = edges.map(_.traversalMetadata)
    val tags = metadata.flatMap(_.tags).distinct.sorted
    val requiredActions = metadata.flatMap(_.requiredActions).distinct
    val requiredActionEvents = edges.zip(metadata).flatMap { case (edge, traversal) =>
      traversal.requiredActions.map { action =>
        val event = new LinkedHashMap[String, Object]()
        event.put("action", action)
        event.put("from", edge.source.localNode.identifier)
        event.put("to", edge.target.localNode.identifier)
        event.put("graph", edge.source.owningGraph.identifier)
        event
      }
    }
    target.put("tags", tags.asJava)
    target.put("requiredActions", requiredActions.asJava)
    target.put("requiredActionEvents", requiredActionEvents.asJava)
  }

  private def putUncertainAccess(target: JMap[String, Object], edges: Vector[RouteEdge]): Unit = {
    UncertainAccess.combine(edges.map(_.uncertainAccess)).foreach { access =>
      val reasons = access.uncertaintyReasons.map { entry =>
        val item = new LinkedHashMap[String, Object]()
        item.put("type", entry.conditionType)
        item.put("reason", entry.reason.orNull)
        item
      }
      val disclosure = new LinkedHashMap[String, Object]()
      disclosure.put("uncertaintyReasons", reasons.asJava)
      disclosure.put("message", "This segment may require additional access and may not always be available.")
      target.put("uncertainAccess", disclosure)
    }
  }
}

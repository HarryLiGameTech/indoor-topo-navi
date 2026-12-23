import data.{LinearSegment, TurnHint}
import enums.TPCCRelationship.{LEFT, RIGHT}
import guidance.{CorridorId, GuidanceIndex, LinearPathName, Occurrence}
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import scala.util.Using

@RunWith(classOf[JUnitRunner])
class GuidanceIndexTest extends AnyFlatSpec with Matchers {
  private val main = LinearSegment("F1", List("A", "B", "C", "D"), Some(20))
  private val branch = LinearSegment("F1", List("X", "B", "C", "Y"), Some(10))

  "GuidanceIndex" should "apply every covering cutoff even when only one corridor continues" in {
    val junction = LinearSegment("F1", List("P", "B", "Q"), Some(2))
    val unlimited = LinearSegment("F1", List("B", "C", "Z"))
    val lines = Vector(main, branch, junction, unlimited)
    for (order <- lines.permutations) {
      val index = GuidanceIndex.build(order)
      val incoming = index.occurrences("F1", "A", "B").head
      val shared = index.occurrences("F1", "B", "C")
      shared.size shouldBe 3
      shared.filter(_.continues(incoming)).map(_.id) shouldBe Vector(incoming.id)
      index.visionCutoffSeconds("F1", "A", "B") shouldBe Some(20.0)
      index.visionCutoffSeconds("F1", "B", "C") shouldBe Some(10.0)
      index.visionCutoffSeconds("F1", "C", "B") shouldBe Some(10.0)
      index.visionCutoffSeconds("F1", "C", "Z") shouldBe None
      index.visionCutoffSeconds("F1", "A", "C") shouldBe None
    }
  }

  it should "keep graph-local identities independent of missing, duplicate or changed names" in {
    val name = Some(LinearPathName("Gallery"))
    val otherFloor = main.copy(graphId = "F2", visionCutoffSeconds = Some(3))
    val lines = List(main.copy(name = name), otherFloor, branch.copy(name = name))
    val index = GuidanceIndex.build(lines)
    val ids = index.occurrences("F1", "B", "C").map(_.id)
    ids shouldBe Vector(CorridorId("F1", 0), CorridorId("F1", 1))
    ids.map(index.corridor).map(_.ref.name) shouldBe Vector(name, name)
    val upstairs = index.occurrences("F2", "B", "C").head
    upstairs.id shouldBe CorridorId("F2", 0)
    index.corridor(upstairs.id).ref.name shouldBe None
    index.visionCutoffSeconds("F2", "B", "C") shouldBe Some(3.0)
    index.occurrences("F3", "B", "C") shouldBe empty

    val renamed = GuidanceIndex.build(lines.updated(0, main.copy(name = Some(LinearPathName("West")))))
    renamed.occurrences("F1", "C", "B") shouldBe index.occurrences("F1", "C", "B")
    renamed.corridor(ids.head).ref.name shouldBe Some(LinearPathName("West"))
  }

  it should "match a direct ordered scan for both directions, repeated pairs and shortcuts" in {
    val repeated = LinearSegment("F1", List("C", "B", "A", "B", "C", "B"))
    val sparse = LinearSegment("F1", List("A", "C", "E"))
    val lines = Vector(main, branch, repeated, sparse)
    val index = GuidanceIndex.build(lines)
    val nodes = lines.flatMap(_.nodes).distinct
    for (from <- nodes; to <- nodes) {
      val expected = lines.zipWithIndex.flatMap { case (line, id) =>
        val positions = line.nodes.zipWithIndex
        for {
          (a, i) <- positions if a == from
          (b, j) <- positions if b == to && math.abs(j - i) == 1
        } yield Occurrence(CorridorId("F1", id), i, j - i)
      }
      withClue(s"$from → $to: ") {
        index.occurrences("F1", from, to) shouldBe expected
      }
    }
    val incoming = index.occurrences("F1", "D", "C").head
    val reverse = index.occurrences("F1", "C", "B").head
    reverse.continues(incoming) shouldBe true
    index.occurrences("F1", "C", "D").head.continues(incoming) shouldBe false
    index.occurrences("F1", "B", "A").head.continues(incoming) shouldBe false
  }

  it should "skip adjacent duplicate IDs without breaking continuity or dropping later visits" in {
    val line = main.copy(nodes = List("A", "B", "B", "B", "C", "B"))
    val index = GuidanceIndex.build(List(line))
    val incoming = index.occurrences("F1", "A", "B").head
    index.corridor(incoming.id).nodes shouldBe Vector("A", "B", "C", "B")
    index.occurrences("F1", "B", "B") shouldBe empty
    index.occurrences("F1", "B", "C").map(_.continues(incoming)) shouldBe Vector(true, false)
  }

  it should "retain directional turn candidates and corridor lookups across serialization" in {
    val left = TurnHint("F1", "B", "A", true, "C", LEFT)
    val right = TurnHint("F1", "B", "X", true, "C", RIGHT)
    val upstairs = left.copy(graphId = "F2")
    val index = GuidanceIndex.build(List(main, branch), List(left, right, upstairs))
    val bytes = new ByteArrayOutputStream()
    Using.resource(new ObjectOutputStream(bytes))(_.writeObject(index))
    val restored = Using.resource(new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)))(
      _.readObject().asInstanceOf[GuidanceIndex])
    restored.turns("F1", "B", "C") shouldBe Vector(left, right)
    restored.turns("F2", "B", "C") shouldBe Vector(upstairs)
    restored.turns("F1", "C", "B") shouldBe empty
    restored.occurrences("F1", "C", "B") shouldBe index.occurrences("F1", "C", "B")
    restored.visionCutoffSeconds("F1", "B", "C") shouldBe Some(10.0)
  }

  it should "reject invalid explicit cutoff values" in {
    for (value <- List(0.0, -2.0, Double.NaN, Double.PositiveInfinity)) {
      an[IllegalArgumentException] should be thrownBy
        GuidanceIndex.build(List(main.copy(visionCutoffSeconds = Some(value))))
    }
  }
}

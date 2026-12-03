package nebflow.core.todo

import io.circe.*
import io.circe.derivation.{Configuration, ConfiguredCodec}
import io.circe.syntax.*

import java.util.UUID

final case class HumanTodo(
  id: String,
  title: String,
  notes: Option[String] = None,
  listName: String = "默认",
  dueAt: Option[Long] = None,
  completed: Boolean = false,
  completedAt: Option[Long] = None,
  pinned: Boolean = false,
  createdAt: Long,
  updatedAt: Long,
  legacyId: Option[String] = None,
  forwardedToSessionId: Option[String] = None,
  forwardedToLabel: Option[String] = None,
  forwardedAt: Option[Long] = None,
  version: Int = HumanTodo.CurrentVersion
)

object HumanTodo:
  val CurrentVersion: Int = 1

  given Configuration = Configuration.default.withDefaults
  given Codec[HumanTodo] = ConfiguredCodec.derived

  def create(
    title: String,
    notes: Option[String] = None,
    listName: String = "默认",
    dueAt: Option[Long] = None,
    pinned: Boolean = false,
    legacyId: Option[String] = None,
    now: Long = System.currentTimeMillis(),
    id: String = UUID.randomUUID().toString.take(8)
  ): HumanTodo =
    val cleanTitle = title.trim
    val cleanList = listName.trim
    HumanTodo(
      id = id,
      title = if cleanTitle.isEmpty then "未命名待办" else cleanTitle,
      notes = notes.map(_.trim).filter(_.nonEmpty),
      listName = if cleanList.isEmpty then "默认" else cleanList,
      dueAt = dueAt,
      completed = false,
      completedAt = None,
      pinned = pinned,
      createdAt = now,
      updatedAt = now,
      legacyId = legacyId
    )
end HumanTodo

final case class HumanTodoFile(
  version: Int = HumanTodo.CurrentVersion,
  items: List[HumanTodo] = Nil
)

object HumanTodoFile:

  given Encoder[HumanTodoFile] = Encoder.instance { f =>
    Json.obj(
      "version" -> f.version.asJson,
      "items" -> f.items.asJson
    )
  }

  given Decoder[HumanTodoFile] = Decoder.instance { c =>
    c.as[List[HumanTodo]] match
      case Right(legacyList) => Right(HumanTodoFile(HumanTodo.CurrentVersion, legacyList))
      case Left(_) =>
        for
          ver <- c.getOrElse[Int]("version")(HumanTodo.CurrentVersion)
          items <- c.getOrElse[List[HumanTodo]]("items")(Nil)
        yield HumanTodoFile(ver, items)
  }

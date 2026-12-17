package services

import play.api.libs.json.{Json, OFormat}
import utils.Logging
import utils.attempt.{Attempt, ClientFailure, IllegalStateFailure, NotFoundFailure}

import java.time.Instant
import java.util.Locale
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

case class VideoAssignment(
  assignmentId: String,
  bucket: String,
  key: String,
)

object VideoAssignment {
  implicit val format: OFormat[VideoAssignment] = Json.format[VideoAssignment]
}

case class VideoVerificationResponse(
  assignmentId: String,
  categories: List[String],
  isGoodToIncludeInVisual: Boolean,
  notes: String,
)

object VideoVerificationResponse {
  implicit val format: OFormat[VideoVerificationResponse] = Json.format[VideoVerificationResponse]
}

trait VideoVerificationSheets {
  def read(tab: String, lastColumn: String): List[List[String]]
  def appendResponse(row: List[String]): Unit
}

object VideoVerificationService {
  val assignmentHeaders = List("assignmentId", "assignee", "bucket", "key")
  val responseHeaders = List("assignmentId", "userEmail", "bucket", "key", "categories", "isGoodToIncludeInVisual", "notes", "submittedAt")

  private case class InvalidSheet(message: String) extends RuntimeException(message)
  private def email(value: String): String = value.trim.toLowerCase(Locale.ROOT)
}

class VideoVerificationService(sheets: VideoVerificationSheets, configuredCategories: List[String])(implicit ec: ExecutionContext) extends Logging {
  import VideoVerificationService._

  def allowedCategories: List[String] = configuredCategories

  private def readRows(tab: String, lastColumn: String, headers: List[String]): List[List[String]] = {
    val rows = sheets.read(tab, lastColumn)
    if (rows.headOption != Some(headers)) {
      throw InvalidSheet(s"$tab must have these headers in order: ${headers.mkString(", ")}")
    }
    rows.tail.filter(_.exists(_.nonEmpty)).map { row =>
      if (row.length > headers.length || row.headOption.forall(_.trim.isEmpty)) {
        throw InvalidSheet(s"$tab contains an invalid row")
      }
      row.padTo(headers.length, "")
    }
  }

  private def assignments(username: String): List[VideoAssignment] = {
    val rows = readRows("Assignments", "D", assignmentHeaders)
    if (rows.map(_.head).distinct.size != rows.size) {
      throw InvalidSheet("Assignments contains duplicate assignmentId values")
    }
    rows.filter(row => email(row(1)) == email(username)).map { row =>
      val item = VideoAssignment(row.head, row(2), row(3))
      if (item.bucket != "investigations-data-dev" || item.key.isEmpty) {
        throw InvalidSheet("Assignments contains an unsupported bucket or empty key")
      }
      item
    }
  }

  private def responses(username: String): List[List[String]] =
    readRows("Responses", "H", responseHeaders).filter(row => email(row(1)) == email(username))

  private def perform[A](operation: => A): Attempt[A] =
    Attempt.async.catchNonFatal(operation) {
      case InvalidSheet(message) => IllegalStateFailure(message)
      case NonFatal(error) =>
        // Google exceptions can include request/response bodies; don't expose or log those.
        logger.error(s"Video verifier spreadsheet operation failed (${error.getClass.getSimpleName})")
        IllegalStateFailure("Unable to access the video verifier spreadsheet. Please retry or contact Digital Investigations.")
    }

  def getAssignments(username: String): Attempt[List[VideoAssignment]] = perform {
    val items = assignments(username)
    val completedIds = responses(username).map(_.head).toSet
    items.filterNot(item => completedIds.contains(item.assignmentId))
  }

  def saveResponse(username: String, response: VideoVerificationResponse): Attempt[Unit] = {
    if (response.assignmentId.trim.isEmpty ||
      response.categories.distinct.size != response.categories.size ||
      !response.categories.forall(allowedCategories.contains)) {
      Attempt.Left(ClientFailure("Invalid verification response: select categories from the available list"))
    } else perform {
      assignments(username).find(_.assignmentId == response.assignmentId).map { assignment =>
        val row = List(response.assignmentId, email(username), assignment.bucket, assignment.key,
          Json.stringify(Json.toJson(response.categories)), response.isGoodToIncludeInVisual.toString, response.notes)
        responses(username).find(_.head == response.assignmentId) match {
          case Some(existing) if existing.take(row.length) != row =>
            Left(ClientFailure("This assignment already has a different response. Refresh your assignments."))
          case Some(_) => Right(())
          case None =>
            sheets.appendResponse(row :+ Instant.now().toString)
            Right(())
        }
      }.getOrElse(Left(NotFoundFailure("Assignment not found for the current user")))
    }.flatMap(Attempt.fromEither)
  }
}

package services

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import utils.attempt.{ClientFailure, IllegalStateFailure, NotFoundFailure}
import utils.attempt.AttemptAwait._

import scala.concurrent.ExecutionContext.Implicits.global

class VideoVerificationServiceTest extends AnyFunSuite with Matchers {
  import VideoVerificationService._

  private val username = "reader@guardian.co.uk"
  private val configuredCategories = List("Dance", "Mum - daughter/son", "Custom category")
  private def assignment(id: String, assignee: String = username): List[String] =
    List(id, assignee, "investigations-data-dev", "video.mp4")
  private val response = VideoVerificationResponse("one", List("Dance", "Mum - daughter/son"), true, "=literal & notes")

  private class MemorySheets extends VideoVerificationSheets {
    var assigned = List(assignmentHeaders, assignment("one"), assignment("two", "other@guardian.co.uk"))
    var saved = List(responseHeaders)
    var failAfterAppend = false
    override def read(tab: String, lastColumn: String): List[List[String]] =
      if (tab == "Assignments") assigned else saved
    override def appendResponse(row: List[String]): Unit = {
      saved = saved :+ row
      if (failAfterAppend) throw new java.io.IOException("Response lost")
    }
  }

  test("returns only the current user's incomplete assignments, normalizing email case") {
    val sheets = new MemorySheets
    val service = new VideoVerificationService(sheets, configuredCategories)
    service.getAssignments(" READER@guardian.co.uk ").await().map(_.assignmentId) should be(List("one"))
    service.saveResponse(username, response).await()
    service.getAssignments(username).await() should be(empty)
    service.getAssignments("other@guardian.co.uk").await().map(_.assignmentId) should be(List("two"))
  }

  test("saves current fields, authoritative video and user identity, plus a timestamp") {
    val sheets = new MemorySheets
    new VideoVerificationService(sheets, configuredCategories).saveResponse(username, response).await()
    val row = sheets.saved.last
    row.take(7) should be(List("one", username, "investigations-data-dev", "video.mp4",
      """["Dance","Mum - daughter/son"]""", "true", "=literal & notes"))
    java.time.Instant.parse(row.last)
  }

  test("rejects responses for unassigned or missing IDs without writing") {
    val sheets = new MemorySheets
    val service = new VideoVerificationService(sheets, configuredCategories)
    List("two", "missing").foreach { id =>
      service.saveResponse(username, response.copy(assignmentId = id)).awaitEither() should
        be(Left(NotFoundFailure("Assignment not found for the current user")))
    }
    sheets.saved should be(List(responseHeaders))
  }

  test("reconciles a lost append acknowledgement on retry without appending a duplicate") {
    val sheets = new MemorySheets
    val service = new VideoVerificationService(sheets, configuredCategories)
    sheets.failAfterAppend = true
    service.saveResponse(username, response).awaitEither().isLeft should be(true)
    service.saveResponse(username, response).awaitEither() should be(Right(()))
    sheets.saved.size should be(2)
    service.saveResponse(username, response.copy(notes = "different")).awaitEither().left.toOption.get shouldBe a[ClientFailure]
    sheets.saved.size should be(2)
  }

  configuredCategories.foreach { category =>
    test(s"accepts category '$category'") {
      val sheets = new MemorySheets
      new VideoVerificationService(sheets, configuredCategories).saveResponse(username, response.copy(categories = List(category))).await()
      play.api.libs.json.Json.parse(sheets.saved.last(4)).as[List[String]] should be(List(category))
    }
  }

  test("allows an empty category selection") {
    val sheets = new MemorySheets
    new VideoVerificationService(sheets, configuredCategories).saveResponse(username, response.copy(categories = Nil)).await()
    sheets.saved.last(4) should be("[]")
  }

  test("rejects invalid input before making any spreadsheet calls") {
    val sheets = new VideoVerificationSheets {
      override def read(tab: String, lastColumn: String): List[List[String]] = fail("Unexpected read")
      override def appendResponse(row: List[String]): Unit = fail("Unexpected append")
    }
    val service = new VideoVerificationService(sheets, configuredCategories)
    List(
      response.copy(assignmentId = ""),
      response.copy(categories = List("Kitchen")),
      response.copy(categories = List("Dance", "Dance"))
    ).foreach { invalid =>
      service.saveResponse(username, invalid).awaitEither().left.toOption.get shouldBe a[ClientFailure]
    }
  }

  test("reports malformed sheet layouts, duplicate IDs and disallowed buckets explicitly") {
    List(
      List(List("wrong header")),
      List(assignmentHeaders, assignment("one"), assignment("one")),
      List(assignmentHeaders, assignment("one").updated(2, "other-bucket")),
      List(assignmentHeaders, assignment("one").updated(3, ""))
    ).foreach { rows =>
      val sheets = new MemorySheets
      sheets.assigned = rows
      new VideoVerificationService(sheets, configuredCategories).getAssignments(username).awaitEither().left.toOption.get shouldBe a[IllegalStateFailure]
    }
  }
}

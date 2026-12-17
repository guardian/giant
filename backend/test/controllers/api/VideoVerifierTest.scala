package controllers.api

import org.scalamock.scalatest.MockFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import play.api.test.FakeRequest
import services.{VideoAssignment, VideoVerificationResponse, VideoVerificationService}
import services.users.UserManagement
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import test.PlayHelpers._
import test.integration.Helpers.stubControllerComponentsAsUser
import utils.attempt.Attempt

import scala.concurrent.ExecutionContext.Implicits.global

class VideoVerifierTest extends AnyFunSuite with Matchers with MockFactory {
  private val username = "reader@guardian.co.uk"
  private val response = VideoVerificationResponse("one", List("Dance"), false, "notes")
  private def controller(service: Option[VideoVerificationService], presigner: S3Presigner = mock[S3Presigner]): VideoVerifier =
    new VideoVerifier(stubControllerComponentsAsUser(username, mock[UserManagement]), presigner, () => Attempt.Right(service))

  test("assignments are looked up using authenticated identity, not query parameters") {
    val service = mock[VideoVerificationService]
    val assignment = VideoAssignment("one", "investigations-data-dev", "clip.mp4")
    (service.getAssignments _).expects(username).returning(Attempt.Right(List(assignment)))
    (() => service.allowedCategories).expects().returning(List("Custom category", "Dance"))
    val result = controller(Some(service)).getAssignments().apply(FakeRequest("GET", "/?user=someone-else"))
    status(result) should be(OK)
    (contentAsJson(result) \ "assignments").as[List[VideoAssignment]] should be(List(assignment))
    (contentAsJson(result) \ "categories").as[List[String]] should be(List("Custom category", "Dance"))
  }

  test("response submissions use authenticated identity and acknowledge a successful save") {
    val service = mock[VideoVerificationService]
    (service.saveResponse _).expects(username, response).returning(Attempt.Right(()))
    val result = controller(Some(service)).postResponse().apply(FakeRequest().withBody(response))
    status(result) should be(NO_CONTENT)
  }

  test("missing spreadsheet configuration returns service unavailable for both endpoints") {
    val api = controller(None)
    status(api.getAssignments().apply(FakeRequest())) should be(SERVICE_UNAVAILABLE)
    status(api.postResponse().apply(FakeRequest().withBody(response))) should be(SERVICE_UNAVAILABLE)
  }

  test("configuration is loaded only when a Sheets endpoint is requested") {
    var loads = 0
    val api = new VideoVerifier(stubControllerComponentsAsUser(username, mock[UserManagement]), mock[S3Presigner], () => {
      loads += 1
      Attempt.Right(None)
    })
    loads should be(0)
    status(api.fetchVideosToVerify().apply(FakeRequest().withBody(List.empty[InputItem]))) should be(OK)
    loads should be(0)
    status(api.getAssignments().apply(FakeRequest())) should be(SERVICE_UNAVAILABLE)
    loads should be(1)
  }

  test("the existing signer still rejects mixed-bucket batches before signing anything") {
    val presigner = mock[S3Presigner]
    (presigner.presignGetObject(_: GetObjectPresignRequest)).expects(*).never()
    val result = controller(None, presigner).fetchVideosToVerify().apply(FakeRequest().withBody(List(
      InputItem("investigations-data-dev", "clip.mp4"),
      InputItem("another-bucket", "clip.mp4")
    )))
    status(result) should be(FORBIDDEN)
  }
}

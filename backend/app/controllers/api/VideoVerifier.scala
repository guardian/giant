package controllers.api

import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import play.api.libs.json._
import play.api.mvc.{Action, AnyContent, Result}
import services.{VideoVerificationResponse, VideoVerificationService}
import utils.attempt.{Attempt, MissingPermissionFailure}
import utils.controller.{AuthApiController, AuthControllerComponents}

import java.time.Duration

case class InputItem(
  bucket: String,
  key: String,
)

class VideoVerifier(
  override val controllerComponents: AuthControllerComponents,
  presigner: S3Presigner,
  verificationService: () => Attempt[Option[VideoVerificationService]]
) extends AuthApiController {

  private implicit val format: Format[InputItem] = Json.format[InputItem]

  private def withVerificationService(f: VideoVerificationService => Attempt[Result]): Attempt[Result] =
    verificationService().flatMap { service =>
      service.fold[Attempt[Result]](
        Attempt.Right(ServiceUnavailable(Json.obj("error" -> "Video verifier spreadsheet is not configured")))
      )(f)
    }

  def getAssignments(): Action[AnyContent] = ApiAction.attempt { req =>
    withVerificationService { service =>
      service.getAssignments(req.user.username).map { items =>
        Ok(Json.obj("assignments" -> items, "categories" -> service.allowedCategories))
      }
    }
  }

  def postResponse(): Action[VideoVerificationResponse] = ApiAction.attempt(parse.json[VideoVerificationResponse]) { req =>
    withVerificationService(_.saveResponse(req.user.username, req.body).map(_ => NoContent))
  }

  def fetchVideosToVerify(): Action[List[InputItem]] = ApiAction.attempt(parse.json[List[InputItem]]) { req =>
    if (req.body.exists(_.bucket != "investigations-data-dev")) {
      Attempt.Left(MissingPermissionFailure("Video verifier only supports the investigations-data-dev bucket"))
    } else {
      Attempt.catchNonFatalBlasé {
        Ok(
          Json.toJson(
            req.body.map {
              case InputItem(bucket, key) =>
                val getObjectRequest = GetObjectRequest.builder()
                  .bucket(bucket)
                  .key(key)
                  .build()

                val presignRequest = GetObjectPresignRequest.builder()
                  .signatureDuration(Duration.ofHours(1))
                  .getObjectRequest(getObjectRequest)
                  .build()

                val presignedRequest = presigner.presignGetObject(presignRequest)
                s"$bucket/$key" -> presignedRequest.url().toString
            }.toMap
          )
        )
      }
    }
  }
}

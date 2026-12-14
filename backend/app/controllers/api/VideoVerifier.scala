package controllers.api

import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import play.api.libs.json._
import play.api.mvc.Action
import utils.attempt.{Attempt, MissingPermissionFailure}
import utils.controller.{AuthApiController, AuthControllerComponents}

import java.time.Duration

case class InputItem(
  bucket: String,
  key: String,
  ageRangeMin: Int,
  ageRangeMax: Int,
)

class VideoVerifier(
  override val controllerComponents: AuthControllerComponents,
  presigner: S3Presigner
) extends AuthApiController {

  private implicit val format: Format[InputItem] = Json.format[InputItem]

  def fetchVideosToVerify(): Action[List[InputItem]] = ApiAction.attempt(parse.json[List[InputItem]]) { req =>
    if (req.body.exists(_.bucket != "investigations-data-dev")) {
      Attempt.Left(MissingPermissionFailure("Video verifier only supports the investigations-data-dev bucket"))
    } else {
      Attempt.catchNonFatalBlasé {
        Ok(
          Json.toJson(
            req.body.map {
              case InputItem(bucket, key, _, _) =>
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
        ).withHeaders("X-UserEmail" -> req.user.username)
      }
    }
  }
}

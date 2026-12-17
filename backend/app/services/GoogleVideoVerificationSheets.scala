package services

import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.sheets.v4.{Sheets, SheetsScopes}
import com.google.api.services.sheets.v4.model.ValueRange
import com.google.auth.http.HttpCredentialsAdapter
import com.google.auth.oauth2.ServiceAccountCredentials

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Collections
import scala.jdk.CollectionConverters._
import scala.util.Using

object GoogleVideoVerificationSheets {
  def apply(config: VideoVerifierConfig): GoogleVideoVerificationSheets =
    new GoogleVideoVerificationSheets(config.spreadsheetId, buildClient(config))

  private def buildClient(config: VideoVerifierConfig): Sheets = {
    val credentials = Using.resource(new ByteArrayInputStream(config.serviceAccountJson.getBytes(UTF_8))) { stream =>
      ServiceAccountCredentials.fromStream(stream).createScoped(Collections.singleton(SheetsScopes.SPREADSHEETS))
    }
    val authentication = new HttpCredentialsAdapter(credentials)
    new Sheets.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance,
      request => {
        authentication.initialize(request)
        request.setConnectTimeout(10000)
        request.setReadTimeout(30000)
        // Appends are not idempotent; reconcile against Responses before any retry.
        request.setNumberOfRetries(0)
      }).setApplicationName("Giant video verifier").build()
  }
}

class GoogleVideoVerificationSheets(spreadsheetId: String, buildClient: => Sheets) extends VideoVerificationSheets {
  require(spreadsheetId.matches("[a-zA-Z0-9_-]+"), "Invalid video verifier spreadsheet ID")
  private lazy val client = buildClient

  override def read(tab: String, lastColumn: String): List[List[String]] = {
    val result = client.spreadsheets().values()
      .get(spreadsheetId, s"'$tab'!A:$lastColumn")
      .setValueRenderOption("UNFORMATTED_VALUE")
      .execute()
    Option(result.getValues).toList.flatMap(_.asScala).map { row =>
      row.asScala.map(value => Option(value).fold("")(_.toString)).toList
    }
  }

  override def appendResponse(row: List[String]): Unit = {
    val values = new ValueRange().setValues(List(row.map(value => value: Object).asJava).asJava)
    val result = client.spreadsheets().values()
      .append(spreadsheetId, "'Responses'!A:H", values)
      .setValueInputOption("RAW")
      .setInsertDataOption("INSERT_ROWS")
      .execute()
    if (Option(result.getUpdates).flatMap(update => Option(update.getUpdatedRows)).forall(_.intValue() != 1)) {
      throw new IllegalStateException("Google Sheets did not confirm saving one response")
    }
  }
}

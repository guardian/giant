package services

import com.google.api.client.http.{HttpResponseException, HttpTransport, LowLevelHttpRequest, LowLevelHttpResponse}
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.sheets.v4.Sheets
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import play.api.libs.json.Json

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.GZIPInputStream

class GoogleVideoVerificationSheetsTest extends AnyFunSuite with Matchers {
  private class RecordingTransport(response: String, status: Int = 200) extends HttpTransport {
    var requestMethod = ""
    var requestUrl = ""
    var requestBody = ""
    var calls = 0

    override def buildRequest(method: String, url: String): LowLevelHttpRequest = {
      requestMethod = method
      requestUrl = url
      new LowLevelHttpRequest {
        override def addHeader(name: String, value: String): Unit = ()
        override def execute(): LowLevelHttpResponse = {
          calls += 1
          Option(getStreamingContent).foreach { content =>
            val output = new ByteArrayOutputStream()
            content.writeTo(output)
            val input = new ByteArrayInputStream(output.toByteArray)
            val decoded = if (getContentEncoding == "gzip") new GZIPInputStream(input) else input
            requestBody = new String(decoded.readAllBytes(), UTF_8)
            decoded.close()
          }
          new LowLevelHttpResponse {
            override def getContent: InputStream = new ByteArrayInputStream(response.getBytes(UTF_8))
            override def getContentEncoding: String = null
            override def getContentLength: Long = response.getBytes(UTF_8).length.toLong
            override def getContentType: String = "application/json; charset=UTF-8"
            override def getStatusLine: String = s"HTTP/1.1 $status"
            override def getStatusCode: Int = status
            override def getReasonPhrase: String = "Test response"
            override def getHeaderCount: Int = 0
            override def getHeaderName(index: Int): String = throw new IndexOutOfBoundsException()
            override def getHeaderValue(index: Int): String = throw new IndexOutOfBoundsException()
          }
        }
      }
    }
  }

  private def sheets(transport: RecordingTransport): GoogleVideoVerificationSheets =
    new GoogleVideoVerificationSheets("sheet-id",
      new Sheets.Builder(transport, GsonFactory.getDefaultInstance, request => request.setNumberOfRetries(0))
        .setApplicationName("test").build())

  test("reads unformatted sheet values and tolerates omitted trailing cells") {
    val transport = new RecordingTransport("""{"values":[["id","age"],["one",18.0],["two"]]}""")
    val rows = sheets(transport).read("Assignments", "I")
    rows.head should be(List("id", "age"))
    BigDecimal(rows(1)(1)) should be(BigDecimal(18))
    rows.last should be(List("two"))
    transport.requestMethod should be("GET")
    transport.requestUrl should include("valueRenderOption=UNFORMATTED_VALUE")
  }

  test("appends a single RAW row, preserving formula-like notes as literal strings") {
    val transport = new RecordingTransport("""{"updates":{"updatedRows":1}}""")
    val row = List("one", "reader@guardian.co.uk", "investigations-data-dev", "clip.mp4",
      """["Dance","Kitchen"]""", "true", "=SUM(A1:A2) & notes", "2026-12-14T00:00:00Z")
    sheets(transport).appendResponse(row)
    transport.requestMethod should be("POST")
    transport.requestUrl should include("valueInputOption=RAW")
    transport.requestUrl should include("insertDataOption=INSERT_ROWS")
    (Json.parse(transport.requestBody) \ "values").as[List[List[String]]] should be(List(row))
  }

  test("does not treat an unconfirmed or failed write as success") {
    List("{}", """{"updates":{"updatedRows":0}}""").foreach { response =>
      intercept[IllegalStateException] {
        sheets(new RecordingTransport(response)).appendResponse(List("one"))
      }
    }
    val transport = new RecordingTransport("""{"error":{"code":403,"message":"Denied"}}""", 403)
    intercept[HttpResponseException] {
      sheets(transport).appendResponse(List("one"))
    }
    transport.calls should be(1)
  }
}

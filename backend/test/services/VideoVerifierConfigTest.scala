package services

import org.scalamock.scalatest.MockFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import software.amazon.awssdk.services.ssm.SsmClient
import software.amazon.awssdk.services.ssm.model.{GetParameterRequest, GetParameterResponse, Parameter, ParameterNotFoundException, SsmException}
import utils.AwsDiscovery

class VideoVerifierConfigTest extends AnyFunSuite with Matchers with MockFactory {
  private def request(name: String): GetParameterRequest = GetParameterRequest.builder()
    .name(s"/pfi/pfi-playground/CODE/videoVerifier/$name")
    .withDecryption(true)
    .build()

  private def response(value: String): GetParameterResponse = GetParameterResponse.builder()
    .parameter(Parameter.builder().value(value).build()).build()

  test("local configuration reads CODE settings and ordered categories from a StringList") {
    val client = mock[SsmClient]
    (client.getParameter(_: GetParameterRequest)).expects(request("spreadsheetId")).returning(response("sheet-id"))
    (client.getParameter(_: GetParameterRequest)).expects(request("serviceAccountJson")).returning(response("{}"))
    (client.getParameter(_: GetParameterRequest)).expects(request("categories"))
      .returning(response(" Dance , Mum - daughter/son, Custom category "))
    AwsDiscovery.readLocalVideoVerifierConfig(client) should be(Some(VideoVerifierConfig(
      "sheet-id", "{}", List("Dance", "Mum - daughter/son", "Custom category")
    )))
  }

  test("an absent spreadsheet ID leaves the verifier unconfigured") {
    val client = mock[SsmClient]
    (client.getParameter(_: GetParameterRequest)).expects(request("spreadsheetId"))
      .throwing(ParameterNotFoundException.builder().message("Missing").build())
    AwsDiscovery.readLocalVideoVerifierConfig(client) should be(None)
  }

  test("missing credentials are not treated as a disabled verifier") {
    val client = mock[SsmClient]
    (client.getParameter(_: GetParameterRequest)).expects(request("spreadsheetId")).returning(response("sheet-id"))
    (client.getParameter(_: GetParameterRequest)).expects(request("serviceAccountJson"))
      .throwing(ParameterNotFoundException.builder().message("Missing").build())
    intercept[ParameterNotFoundException] {
      AwsDiscovery.readLocalVideoVerifierConfig(client)
    }
  }

  test("AWS access failures are surfaced rather than silently disabling the verifier") {
    val client = mock[SsmClient]
    (client.getParameter(_: GetParameterRequest)).expects(request("spreadsheetId"))
      .throwing(SsmException.builder().message("Denied").statusCode(403).build())
    intercept[SsmException] {
      AwsDiscovery.readLocalVideoVerifierConfig(client)
    }
  }

  test("missing categories fail explicitly instead of falling back to hard-coded options") {
    val client = mock[SsmClient]
    (client.getParameter(_: GetParameterRequest)).expects(request("spreadsheetId")).returning(response("sheet-id"))
    (client.getParameter(_: GetParameterRequest)).expects(request("serviceAccountJson")).returning(response("{}"))
    (client.getParameter(_: GetParameterRequest)).expects(request("categories"))
      .throwing(ParameterNotFoundException.builder().message("Missing").build())
    intercept[ParameterNotFoundException] {
      AwsDiscovery.readLocalVideoVerifierConfig(client)
    }
  }

  List("", " ", "Dance, Dance ", "Dance,,Kitchen", ",Dance", "Dance,").foreach { categories =>
    test(s"rejects empty or duplicate category configuration: ${categories.replaceAll("\\s", "_")}") {
      val client = mock[SsmClient]
      (client.getParameter(_: GetParameterRequest)).expects(request("spreadsheetId")).returning(response("sheet-id"))
      (client.getParameter(_: GetParameterRequest)).expects(request("serviceAccountJson")).returning(response("{}"))
      (client.getParameter(_: GetParameterRequest)).expects(request("categories")).returning(response(categories))
      intercept[IllegalArgumentException] {
        AwsDiscovery.readLocalVideoVerifierConfig(client)
      }
    }
  }
}

/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.rasapi.connectors

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.http.Fault
import com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.{any, eq as eqTo}
import org.mockito.Mockito.{atLeastOnce, reset, verify}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.mockito.MockitoSugar
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.{Application, Logger}
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.libs.json.{JsValue, Json, OFormat}
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import uk.gov.hmrc.http.*
import uk.gov.hmrc.play.bootstrap.config.ServicesConfig
import uk.gov.hmrc.play.bootstrap.http.HttpClientV2Provider
import uk.gov.hmrc.play.bootstrap.tools.LogCapturing
import uk.gov.hmrc.rasapi.config.AppContext
import uk.gov.hmrc.rasapi.models.*
import uk.gov.hmrc.rasapi.services.AuditService
import uk.gov.hmrc.rasapi.utils.{CorrelationIdGenerator, WireMockHelper}

import java.net.ServerSocket
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters.*
import scala.util.Using

class HipConnectorSpec
    extends AnyWordSpecLike
    with Matchers
    with GuiceOneAppPerSuite
    with MockitoSugar
    with WireMockHelper
    with Eventually
    with BeforeAndAfterEach
    with LogCapturing {

  override def fakeApplication(): Application =
    new GuiceApplicationBuilder()
      .configure(
        "play.ws.timeout.request" -> "1s",
        "play.ws.timeout.idle"    -> "1s"
      )
      .build()

  override def beforeEach(): Unit = {
    super.beforeEach()
    reset(mockAuditService)
  }

  given hc: HeaderCarrier = HeaderCarrier()

  given successFormat: OFormat[ResidencyStatusSuccess] = ResidencyStatusFormats.successFormats
  given failureFormat: OFormat[ResidencyStatusFailure] = ResidencyStatusFormats.failureFormats

  val mockAuditService: AuditService = mock[AuditService]

  val servicesConfig: ServicesConfig      = app.injector.instanceOf[ServicesConfig]
  val appContext: AppContext              = app.injector.instanceOf[AppContext]
  lazy val realHttp: HttpClientV2Provider = app.injector.instanceOf[HttpClientV2Provider]

  val uuid = "123e4567-e89b-42d3-a456-556642440000"
  val userId = "A123456"
  val hipUrl = "/paye/person/regional-residency-status"

  val formatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

  val fixedCorrelationIdGenerator: CorrelationIdGenerator = new CorrelationIdGenerator {
    override def generateNewUUID: String = uuid
  }
  
  lazy val hipConnector: HipConnector = createHipConnector()
  lazy val hipLogger: Logger              = Logger(hipConnector.getClass)
  
  def createHipConnector(
    allowNoNextYearStatusEnabled: Boolean = true,
    retryEnabled: Boolean = true,
    bulkRetryEnabled: Boolean = false,
    baseUrl: String = s"http://localhost:${server.port()}"
  ): HipConnector =
    new HipConnector(realHttp, mockAuditService, appContext, fixedCorrelationIdGenerator)(using
      ExecutionContext.global
    ) {
      override lazy val hipBaseUrl: String             = baseUrl
      override lazy val allowNoNextYearStatus: Boolean = allowNoNextYearStatusEnabled
      override lazy val retryLimit: Int = 3
      override lazy val retryDelay: Int = 500
      override lazy val isRetryEnabled: Boolean     = retryEnabled
      override lazy val isBulkRetryEnabled: Boolean = bulkRetryEnabled
    }
  
  val member = IndividualDetails("AB123456C", "JOHN", "Lewis", LocalDate.parse("1990-02-21", formatter))

  val residencyStatus: ResidencyStatus =
    ResidencyStatus(currentYearResidencyStatus = "scotResident", nextYearForecastResidencyStatus = Some("scotResident"))

  val residencyStatusFailure: ResidencyStatusFailure = ResidencyStatusFailure("500", "HODS NOT AVAILABLE")

  val residencyStatusJson: JsValue = Json.parse(
    """{
         "currentYearResidencyStatus" : "scotResident",
         "nextYearForecastResidencyStatus" : "scotResident"
        }
    """.stripMargin
  )

  def createJsonPayload(individualDetails: IndividualDetails): JsValue = Json.parse(
    s"""
       |{
       |  "identifier": "${individualDetails.nino}",
       |  "firstForename": "${individualDetails.firstName}",
       |  "surname": "${individualDetails.lastName}",
       |  "dateOfBirth": "${individualDetails.dateOfBirth.format(formatter)}",
       |  "pensionSchemeOrganisationID": "$userId"
       |}
      """.stripMargin
  )

  def verifyHipPost(
    member: IndividualDetails,
    expectedCount: Int = 1
  ): Unit = {

    lazy val hipOriginator: String = appContext.hipOriginator

    server.verify(
      expectedCount,
      postRequestedFor(urlEqualTo(hipUrl))
        .withHeader("Authorization", matching("Basic .+"))
        .withHeader("Content-Type", containing("application/json"))
        .withHeader("correlationId", equalTo(uuid))
        .withHeader("gov-uk-originator-id", equalTo(hipOriginator))
        .withHeader("X-Receipt-Date", matching(".+"))
        .withHeader("X-Transmitting-System", equalTo("HIP"))
        .withRequestBody(
          equalToJson(createJsonPayload(member).toString())
        )
    )
  }

  def stubHipResponse(
    status: Int,
    body: String = ""
  ): Unit =
    server.stubFor(
      post(urlEqualTo(hipUrl))
        .willReturn(
          aResponse()
            .withStatus(status)
            .withHeader("Content-Type", "application/json")
            .withBody(body)
        )
    )

  def stubEither(stubbedEither: Either[(Int, String), () => Unit]): Unit =
    if (stubbedEither.isLeft)
      stubbedEither.swap.foreach((responseStatus, stubbedJson) => stubHipResponse(responseStatus, stubbedJson))
    else
      stubbedEither.foreach(stubbingFunc => stubbingFunc())

  def testAndVerifyFailureResponse(
                                    connector: HipConnector,
                                    expectedErrorResponse: ResidencyStatusFailure,
                                    individualDetails: IndividualDetails = member,
                                    isBulkRequest: Boolean = false,
                                    expectedCount: Int = 1
  )(stubbedHipResponse: Either[(Int, String), () => Unit]): Unit = {

    stubEither(stubbedHipResponse)

    val result = await(connector.getResidencyStatus(individualDetails, userId, isBulkRequest))
    result.isLeft                  shouldBe false
    result.getOrElse("Get Failed") shouldBe expectedErrorResponse
    verifyHipPost(individualDetails, expectedCount)
  }

  def testAndVerifySuccessResponse(
    connector: HipConnector,
    individualDetails: IndividualDetails,
    successResponse: ResidencyStatusSuccess,
    expectedResult: ResidencyStatus,
    isBulkRequest: Boolean = false,
    expectedCount: Int = 1
  )(stubbedHipResponse: () => Unit = () => stubHipResponse(200, Json.toJson(successResponse).toString())): Unit = {

    stubbedHipResponse()
    val result = await(connector.getResidencyStatus(individualDetails, userId, isBulkRequest))
    result.isLeft                       shouldBe true
    result.left.getOrElse("Get Failed") shouldBe expectedResult
    verifyHipPost(individualDetails, expectedCount)
  }

  def hipAudits(): List[Map[String, String]] = {
    val captor: ArgumentCaptor[Map[String, String]] = ArgumentCaptor.forClass(classOf[Map[String, String]])

    verify(mockAuditService, atLeastOnce())
      .audit(eqTo(hipConnector.HIP_AUDIT_TYPE), any[String], captor.capture())(using any[HeaderCarrier])

    captor.getAllValues.asScala.toList
  }

  def baseAuditFields(attempt: Int, outcome: String, requestSource: String = "API"): Map[String, String] = Map(
    "downstreamService" -> "DES",
    "userIdentifier" -> userId,
    "nino" -> member.nino,
    "correlationId" -> uuid,
    "requestSource" -> requestSource,
    "attempt" -> attempt.toString,
    "outcome" -> outcome
  )

  def assertSingleFailureAudit(audits: List[Map[String, String]], fields: (String, String)*): Unit = {
    audits should have size 1
    audits.head should contain allElementsOf baseAuditFields(attempt = 1, outcome = "FAILURE") ++ fields
  }

  def assertFailureAuditPerAttempt(
                                    audits: List[Map[String, String]],
                                    attempts: Int,
                                    fields: (String, String)*
                                  ): Unit = {
    audits.map(_("attempt")) shouldBe (1 to attempts).map(_.toString).toList
    audits.foreach(_ should contain allElementsOf Map("outcome" -> "FAILURE", "correlationId" -> uuid) ++ fields)
  }

  def messages(logs: List[ILoggingEvent]): List[String] = logs.map(_.getFormattedMessage)

  def messagesAt(level: Level, logs: List[ILoggingEvent]): List[String] =
    logs.filter(_.getLevel == level).map(_.getFormattedMessage)

  val tag = "[DesConnector][getResidencyStatus]"

  "HIP Connector getResidencyStatus with matching" should {

    "handle 200 successful response" when {

      "CY and CYPlusOne is present for a Scottish resident moving elsewhere in UK" in {
        val successResponse = ResidencyStatusSuccess(
          nino = "AB123456C",
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = Some(false),
          currentYearResidencyStatus = "Uk",
          nextYearResidencyStatus = Some("Scottish"),
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )

        val individualDetails =
          IndividualDetails("AB123456C", "JOHN", "SMITH", LocalDate.parse("1990-02-21", formatter))
        val expectedResult    = ResidencyStatus("otherUKResident", Some("scotResident"))

        withCaptureOfLoggingFrom(hipLogger) { logs =>
          testAndVerifySuccessResponse(hipConnector, individualDetails, successResponse, expectedResult)

          val audits = hipAudits()
          audits should have size 1
          audits.head should contain allElementsOf baseAuditFields(attempt = 1, outcome = "SUCCESS") +
            ("httpStatus" -> "200")

          // success is visible through the audit only, to keep bulk-file log volume down
          logs shouldBe empty
        }
      }

      "CY and CYPlusOne is present for a Welsh resident" in {
        val successResponse   = ResidencyStatusSuccess(
          nino = "AA246255",
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = Some(false),
          currentYearResidencyStatus = "Welsh",
          nextYearResidencyStatus = Some("Welsh"),
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )
        val individualDetails =
          IndividualDetails("AB123456C", "JACK", "OSCAR", LocalDate.parse("1962-07-07", formatter))
        val expectedResult    = ResidencyStatus("welshResident", Some("welshResident"))

        testAndVerifySuccessResponse(hipConnector, individualDetails, successResponse, expectedResult)
      }

      "CY and CYPlusOne is present for a Scottish resident moving in Wales" in {

        val successResponse = ResidencyStatusSuccess(
          nino = "SG123480",
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = Some(false),
          currentYearResidencyStatus = "Welsh",
          nextYearResidencyStatus = Some("Scottish"),
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )

        val individualDetails =
          IndividualDetails("SG123480", "HELEN", "SMITH", LocalDate.parse("1975-02-18", formatter))
        val expectedResult    = ResidencyStatus("welshResident", Some("scotResident"))

        testAndVerifySuccessResponse(hipConnector, individualDetails, successResponse, expectedResult)
      }

      "Only CY is present and feature toggle is turned on" in {

        val successResponse = ResidencyStatusSuccess(
          nino = "AB123456C",
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = None,
          currentYearResidencyStatus = "Uk",
          nextYearResidencyStatus = None,
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )

        val individualDetails =
          IndividualDetails("AB123456C", "JOHN", "SMITH", LocalDate.parse("1990-02-21", formatter))
        val expectedResult    = ResidencyStatus("otherUKResident", None)

        testAndVerifySuccessResponse(hipConnector, individualDetails, successResponse, expectedResult)
      }

      "429 is returned from HipConnector the first time around and CY and " +
        "CYPlusOne is present and bulk retry is true and retry enabled is false" in {

          val successResponse = ResidencyStatusSuccess(
            nino = "AB123456C",
            deathDate = Some(""),
            deathDateStatus = Some(""),
            deseasedIndicator = Some(false),
            currentYearResidencyStatus = "Uk",
            nextYearResidencyStatus = Some("Scottish"),
            statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
          )

          val individualDetails: IndividualDetails =
            IndividualDetails("LE241131B", "Joe", "Bloggs", LocalDate.parse("1990-12-03", formatter))
          val expectedResult                       = ResidencyStatus("otherUKResident", Some("scotResident"))
          testAndVerifySuccessResponse(
            hipConnector,
            individualDetails,
            successResponse,
            expectedResult,
            isBulkRequest = true,
            expectedCount = 2
          ) { () =>
            given formatF: OFormat[ResidencyStatusFailure] = ResidencyStatusFormats.failureFormats

            val scenarioName  = "bulk-retry-429-then-success"
            val errorResponse = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")

            server.stubFor(
              post(urlEqualTo(hipUrl))
                .inScenario(scenarioName)
                .whenScenarioStateIs(STARTED)
                .willReturn(
                  aResponse()
                    .withStatus(429)
                    .withHeader("Content-Type", "application/json")
                    .withBody(Json.toJson(errorResponse).toString())
                )
                .willSetStateTo("Second Request")
            )

            server.stubFor(
              post(urlEqualTo(hipUrl))
                .inScenario(scenarioName)
                .whenScenarioStateIs("Second Request")
                .willReturn(
                  aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(Json.toJson(successResponse).toString())
                )
            )
          }
        }

      "Only CY is present and no next year status toggle is turned off" in {

        val errorResponse =
          ResidencyStatusFailure(hipConnector.error_InternalServerError, "Internal server error.")

        val stubbedSuccessResponse = ResidencyStatusSuccess(
          nino = "AB123456C",
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = Some(false),
          currentYearResidencyStatus = "Uk",
          nextYearResidencyStatus = None,
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )

        val connector = createHipConnector(allowNoNextYearStatusEnabled = false)
        testAndVerifyFailureResponse(connector, errorResponse)(
          Left(200, Json.toJson(stubbedSuccessResponse).toString())
        )
      }

      "The person is deceased" in {
        val stubbedSuccessResponse = ResidencyStatusSuccess(
          nino = "AB123456C",
          deathDate = Some("2017-12-25"),
          deathDateStatus = None,
          deseasedIndicator = Some(true),
          currentYearResidencyStatus = "Uk",
          nextYearResidencyStatus = Some("Uk"),
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )

        val expectedResult =
          ResidencyStatusFailure("DECEASED", "Cannot provide a residency status for this pension scheme member.")
        testAndVerifyFailureResponse(hipConnector, expectedResult)(
          Left((200, Json.toJson(stubbedSuccessResponse).toString()))
        )
      }
    }

    "handle 400 bad request from HipConnector" when {

      val expectedErrorResponse = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")

      "HIP failure Response" in {
        val stubbedErrorResponse = HipHoDFailureResponse(
          "HIP",
          Right(HipFailure(Seq(HipFailureResource("DO_NOT_RE_PROCESS", "Internal server error."))))
        )
        testAndVerifyFailureResponse(hipConnector, expectedErrorResponse)(
          Left(400, Json.toJson(stubbedErrorResponse).toString())
        )
      }
      "HoD failure Response" in {
        val stubbedErrorResponse = HipHoDFailureResponse(
          "HoD",
          Left(HoDFailure(Seq(HipErrorResource("DO_NOT_RE_PROCESS", "Internal server error."))))
        )
        testAndVerifyFailureResponse(hipConnector, expectedErrorResponse)(
          Left(400, Json.toJson(stubbedErrorResponse).toString())
        )
      }
      "Incorrect HIP Origin" in {
        val stubbedErrorResponse = HipHoDFailureResponse(
          "HoD",
          Left(HoDFailure(Seq(HipErrorResource("DO_NOT_RE_PROCESS", "Internal server error."))))
        )
        testAndVerifyFailureResponse(hipConnector, expectedErrorResponse, isBulkRequest = false, 3)(
          Left(400, Json.toJson(stubbedErrorResponse).toString().replace("HoD", "HIP"))
        )
      }
      "Incorrect HoD Origin" in {
        val stubbedErrorResponse = HipHoDFailureResponse(
          "HIP",
          Right(HipFailure(Seq(HipFailureResource("DO_NOT_RE_PROCESS", "Internal server error."))))
        )
        testAndVerifyFailureResponse(hipConnector, expectedErrorResponse, isBulkRequest = false, 3)(
          Left(400, Json.toJson(stubbedErrorResponse).toString().replace("HIP", "HoD"))
        )
      }

      "Incorrect neither HIP or Hod Origin" in {
        val stubbedErrorResponse = HipHoDFailureResponse(
          "HIP",
          Right(HipFailure(Seq(HipFailureResource("DO_NOT_RE_PROCESS", "Internal server error."))))
        )
        testAndVerifyFailureResponse(hipConnector, expectedErrorResponse, isBulkRequest = false, 3)(
          Left(400, Json.toJson(stubbedErrorResponse).toString().replace("HIP", "ABC"))
        )
      }
    }

    "handle 403 forbidden response from HipConnector" in {
      val errorResponse =
        ResidencyStatusFailure(
          appContext.matchingFailedStatus,
          "Cannot provide a residency status for this pension scheme member."
        )

      val stubbedErrorResponse = HipErrorResponse(
        Seq(
          HipErrorResource(
            appContext.matchingFailedStatus,
            "Cannot provide a residency status for this pension scheme member."
          )
        )
      )
      testAndVerifyFailureResponse(hipConnector, errorResponse)(Left(403, Json.toJson(stubbedErrorResponse).toString()))
    }

    "handle failure response (no match) from HipConnector" in {
      val errorResponse =
        ResidencyStatusFailure(
          "STATUS_UNAVAILABLE",
          "Cannot provide a residency status for this pension scheme member."
        )

      val stubbedErrorResponse = HipErrorResponse(
        Seq(HipErrorResource("STATUS_UNAVAILABLE", "Cannot provide a residency status for this pension scheme member."))
      )
      testAndVerifyFailureResponse(hipConnector, errorResponse)(Left(422, Json.toJson(stubbedErrorResponse).toString()))
    }

    "handle unsuccessful response for bulk request when 429 is returned from HipConnector the first time around and CY and " +
      "CYPlusOne is present and bulk retry is false and retry enabled is false" in {

        val errorResponse = ResidencyStatusFailure("TOO_MANY_REQUESTS", "Too Many Requests.")
        val connector     = createHipConnector(retryEnabled = false)
        testAndVerifyFailureResponse(connector, errorResponse, isBulkRequest = true)(
          Left(429, Json.toJson(errorResponse).toString())
        )
      }

    "handle 500 unexpected responses from HipConnector" in {
      val errorResponse = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")
      testAndVerifyFailureResponse(hipConnector, errorResponse, expectedCount = 3)(
        Left(500, Json.toJson(errorResponse).toString())
      )
    }

    "handle 503 Service Unavailable response from HipConnector" when {

      val errorResponse        = ResidencyStatusFailure("SERVICE_UNAVAILABLE", "Service unavailable")
      val stubbedErrorResponse =
        HipFailureResponse("HIP", HipFailure(Seq(HipFailureResource("DO_NOT_RE_PROCESS", "Internal server error."))))

      "HIP failure Response" in
        testAndVerifyFailureResponse(hipConnector, errorResponse, expectedCount = 3)(
          Left(503, Json.toJson(stubbedErrorResponse).toString())
        )
      "Incorrect HIP Origin" in {
        val expectedErrorResponse = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")
        testAndVerifyFailureResponse(hipConnector, expectedErrorResponse, expectedCount = 3)(
          Left(503, Json.toJson(stubbedErrorResponse).toString().replace("HIP", "ABC"))
        )
      }
    }

    s"handle GatewayTimeoutException when HIP request times out" in {

      server.stubFor(
        post(urlEqualTo(hipUrl))
          .willReturn(
            aResponse()
              .withStatus(200)
              .withFixedDelay(4000)
          )
      )

      val individualDetails = IndividualDetails("AB123456C", "JOHN", "Lewis", LocalDate.parse("1990-02-21", formatter))
      val result            = await(hipConnector.getResidencyStatus(individualDetails, userId))

      result shouldBe Right(ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error."))

      eventually(
        timeout(Span(8, Seconds)),
        interval(Span(200, Millis))
      ) {
        verifyHipPost(individualDetails)
      }
    }

    s"handle unexpected connection failure from HIP" in {
      val connector = createHipConnector(retryEnabled = false)
      testAndVerifyFailureResponse(
        connector,
        ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")
      )(
        Right(() =>
          server.stubFor(
            post(urlEqualTo(hipUrl))
              .willReturn(
                aResponse()
                  .withFault(Fault.CONNECTION_RESET_BY_PEER)
              )
          )
        )
      )
    }

    s"handle invalid JSON" when {
      val errorResponse = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")
      for (responseStatus <- Seq(200, 400, 403, 409, 422, 503))
        s"$responseStatus HIP response" in
          testAndVerifyFailureResponse(hipConnector, errorResponse, expectedCount = 3)(
            Left(responseStatus, "invalid json")
          )
    }

    "Handle requests" when {
      "it cannot be processed the first time round" in {

        given formatF: OFormat[ResidencyStatusFailure] = ResidencyStatusFormats.failureFormats
        val errorResponse                              = ResidencyStatusFailure("TOO_MANY_REQUESTS", "Too Many Requests.")
        val successResponse                            = ResidencyStatusSuccess(
          nino = "AB123456C",
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = Some(false),
          currentYearResidencyStatus = "Uk",
          nextYearResidencyStatus = None,
          statusCheckTimeStamp = Some("2027-08-24T14:15:22Z")
        )

        val individualDetails =
          IndividualDetails("AB123456C", "JOHN", "Lewis", LocalDate.parse("1990-02-21", formatter))

        val scenarioName = "retry-429-then-success"

        server.stubFor(
          post(urlEqualTo(hipUrl))
            .inScenario(scenarioName)
            .whenScenarioStateIs(STARTED)
            .willReturn(
              aResponse()
                .withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody(Json.toJson(errorResponse).toString())
            )
            .willSetStateTo("Second Request")
        )

        server.stubFor(
          post(urlEqualTo(hipUrl))
            .inScenario(scenarioName)
            .whenScenarioStateIs("Second Request")
            .willReturn(
              aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(Json.toJson(successResponse).toString())
            )
        )

        val result = await(hipConnector.getResidencyStatus(individualDetails, userId))

        result.left.getOrElse("Get Failed") shouldBe ResidencyStatus("otherUKResident")
        result.isRight                      shouldBe false

        verifyHipPost(individualDetails, expectedCount = 2)
      }

      "429 (Too Many Requests) has been returned 3 times" in {

        val errorResponse = ResidencyStatusFailure("TOO_MANY_REQUESTS", "Too Many Requests.")

        val individualDetails =
          IndividualDetails("AB123456C", "JOHN", "Lewis", LocalDate.parse("1990-02-21", formatter))

        stubHipResponse(429)

        val result = await(hipConnector.getResidencyStatus(individualDetails, userId))
        result.isLeft                  shouldBe false
        result.getOrElse("Get Failed") shouldBe errorResponse

        verifyHipPost(individualDetails, expectedCount = 3)
      }
    }

    "having an http response with mismatched status or future" should {
      "handle failure JSON returned with HTTP 200 as an Internal Server Error" in {

        given formatF: OFormat[ResidencyStatusFailure] =
          ResidencyStatusFormats.failureFormats

        val individualDetails =
          IndividualDetails("AB123456C", "JOHN", "SMITH", LocalDate.parse("1990-02-21", formatter))

        val failureResponse =
          ResidencyStatusFailure(
            "STATUS_UNAVAILABLE",
            "Cannot provide a residency status for this pension scheme member."
          )

        val errorResponse = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")

        stubHipResponse(200, Json.toJson(failureResponse).toString())

        val result = await(hipConnector.getResidencyStatus(individualDetails, userId))

        result shouldBe Right(errorResponse)
        verifyHipPost(individualDetails, expectedCount = 3)
      }
    }
  }

}

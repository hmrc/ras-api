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
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder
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
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.libs.json.{JsValue, Json, OFormat}
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import play.api.{Application, Logger}
import uk.gov.hmrc.http.*
import uk.gov.hmrc.play.bootstrap.config.ServicesConfig
import uk.gov.hmrc.play.bootstrap.http.HttpClientV2Provider
import uk.gov.hmrc.play.bootstrap.tools.LogCapturing
import uk.gov.hmrc.rasapi.config.AppContext
import uk.gov.hmrc.rasapi.connectors.IntegrationPlatformConnector.{DES_AUDIT_TYPE, HIP_AUDIT_TYPE}
import uk.gov.hmrc.rasapi.models.*
import uk.gov.hmrc.rasapi.services.AuditService
import uk.gov.hmrc.rasapi.utils.{CorrelationIdGenerator, WireMockHelper}

import java.net.ServerSocket
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters.*
import scala.util.Using

trait IntegrationPlatformConnectorSpec
    extends AnyWordSpecLike
    with Matchers
    with GuiceOneAppPerSuite
    with MockitoSugar
    with WireMockHelper
    with Eventually
    with BeforeAndAfterEach
    with LogCapturing {

  def applicationBuilder(): GuiceApplicationBuilder = GuiceApplicationBuilder()
    .configure(
      "play.ws.timeout.request" -> "1s",
      "play.ws.timeout.idle"    -> "1s"
    )

  override def fakeApplication(): Application =
    applicationBuilder()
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

  val uuid   = "123e4567-e89b-42d3-a456-556642440000"
  val userId = "A123456"
  val ipUrl  = "/individuals/residency-status/"

  val formatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

  val fixedCorrelationIdGenerator: CorrelationIdGenerator = new CorrelationIdGenerator {
    override def generateNewUUID: String = uuid
  }

  lazy val defaultConnector: IntegrationPlatformConnector = createIpConnector()
  lazy val ipLogger: Logger                               = Logger(defaultConnector.getClass)

  def ipName: String

  def ipAuditType: String

  def createIpConnector(
    allowNoNextYearStatusEnabled: Boolean = true,
    retryEnabled: Boolean = true,
    bulkRetryEnabled: Boolean = false,
    baseUrl: String = s"http://localhost:${server.port()}"
  ): IntegrationPlatformConnector =
    new IntegrationPlatformConnector(realHttp, mockAuditService, appContext, fixedCorrelationIdGenerator)(using
      ExecutionContext.global
    ) {
      override lazy val ipBaseUrl: String              = baseUrl
      override lazy val allowNoNextYearStatus: Boolean = allowNoNextYearStatusEnabled
      override lazy val retryLimit: Int                = 3
      override lazy val retryDelay: Int                = 500
      override lazy val desUrlHeaderEnv: String        = "DES HEADER"
      override lazy val desAuthToken: String           = "DES AUTH TOKEN"
      override lazy val hipAuthToken: String           = "HIP AUTH TOKEN"
      override lazy val hipReceiptDate: String         = "HIP X RECEIPT DATE"
      override lazy val isRetryEnabled: Boolean        = retryEnabled
      override lazy val isBulkRetryEnabled: Boolean    = bulkRetryEnabled
    }

  val member: IndividualDetails =
    IndividualDetails("AB123456C", "JOHN", "SMITH", LocalDate.parse("1990-02-21", formatter))

  val noStatusReason = "Cannot provide a residency status for this pension scheme member."

  val internalServerError: ResidencyStatusFailure =
    ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "Internal server error.")

  def successBody(
    current: String = "Uk",
    nextYear: Option[String] = Some("Scottish"),
    deceased: Option[Boolean] = Some(false)
  ): String =
    Json
      .toJson(
        ResidencyStatusSuccess(
          nino = member.nino,
          deathDate = Some(""),
          deathDateStatus = Some(""),
          deseasedIndicator = deceased,
          currentYearResidencyStatus = current,
          nextYearResidencyStatus = nextYear
        )
      )
      .toString()

  def failureBody(failure: ResidencyStatusFailure): String = Json.toJson(failure).toString()

  def stubIpResponse(status: Int, body: String = ""): Unit =
    server.stubFor(
      post(urlEqualTo(ipUrl))
        .willReturn(
          aResponse()
            .withStatus(status)
            .withHeader("Content-Type", "application/json")
            .withBody(body)
        )
    )

  // first call returns 429, every subsequent call returns 200 with the given body
  def stubIp429ThenSuccess(scenarioName: String, body: String): Unit = {
    server.stubFor(
      post(urlEqualTo(ipUrl))
        .inScenario(scenarioName)
        .whenScenarioStateIs(STARTED)
        .willReturn(aResponse().withStatus(429).withHeader("Content-Type", "application/json"))
        .willSetStateTo("Second Request")
    )
    server.stubFor(
      post(urlEqualTo(ipUrl))
        .inScenario(scenarioName)
        .whenScenarioStateIs("Second Request")
        .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body))
    )
  }

  def stubHeaders(requestPatternBuilder: RequestPatternBuilder): RequestPatternBuilder =
    if (appContext.hip6xxxEnabled)
      requestPatternBuilder
        .withHeader("Authorization", equalTo("Basic HIP AUTH TOKEN"))
        .withHeader("Content-Type", containing("application/json"))
        .withHeader("CorrelationId", equalTo(uuid))
        .withHeader("gov-uk-originator-id", equalTo("HIP_ORIGIN"))
        .withHeader("X-Receipt-Date", equalTo("HIP X RECEIPT DATE"))
        .withHeader("X-Transmitting-System", equalTo("HIP"))
    else
      requestPatternBuilder
        .withHeader("Environment", equalTo("DES HEADER"))
        .withHeader("OriginatorId", equalTo("DA_RAS"))
        .withHeader("Authorization", equalTo("Bearer DES AUTH TOKEN"))
        .withHeader("Content-Type", containing("application/json"))
        .withHeader("CorrelationId", equalTo(uuid))

  def verifyIpPost(expectedCount: Int = 1): Unit = {
    val expectedIpPayload: JsValue = Json.obj(
      "nino"                        -> member.nino,
      "firstName"                   -> member.firstName,
      "lastName"                    -> member.lastName,
      "dob"                         -> member.dateOfBirth.format(formatter),
      "pensionSchemeOrganisationID" -> userId
    )

    server.verify(
      expectedCount,
      stubHeaders(postRequestedFor(urlEqualTo(ipUrl)))
        .withRequestBody(equalToJson(expectedIpPayload.toString()))
    )
  }

  def ipAudits(): List[Map[String, String]] = {
    val captor: ArgumentCaptor[Map[String, String]] = ArgumentCaptor.forClass(classOf[Map[String, String]])

    verify(mockAuditService, atLeastOnce())
      .audit(eqTo(defaultConnector.ipAuditType), any[String], captor.capture())(using any[HeaderCarrier])

    captor.getAllValues.asScala.toList
  }

  def baseAuditFields(attempt: Int, outcome: String, requestSource: String = "API"): Map[String, String] = Map(
    "downstreamService" -> ipName,
    "userIdentifier"    -> userId,
    "nino"              -> member.nino,
    "correlationId"     -> uuid,
    "requestSource"     -> requestSource,
    "attempt"           -> attempt.toString,
    "outcome"           -> outcome
  )

  def assertSingleFailureAudit(audits: List[Map[String, String]], fields: (String, String)*): Unit = {
    audits      should have size 1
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

  val tag = s"[${ipName}Connector][getResidencyStatus]"

  s"${ipName}Connector getResidencyStatus" should {

    s"return the residency status, and audit SUCCESS with the $ipName status, when 200 is returned with CY and CYPlusOne" in
      withCaptureOfLoggingFrom(ipLogger) { logs =>
        stubIpResponse(200, successBody())

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
          Right(ResidencyStatus("otherUKResident", Some("scotResident")))

        verifyIpPost()

        val audits = ipAudits()
        audits      should have size 1
        audits.head should contain allElementsOf baseAuditFields(attempt = 1, outcome = "SUCCESS") +
          ("httpStatus" -> "200")

        // success is visible through the audit only, to keep bulk-file log volume down
        logs shouldBe empty
      }

    s"audit the request JSON payload sent to $ipName alongside the outcome" in {
      stubIpResponse(200, successBody())

      await(defaultConnector.getResidencyStatus(member, userId))

      val expectedPayload = Json.obj(
        "nino"                        -> member.nino,
        "firstName"                   -> member.firstName,
        "lastName"                    -> member.lastName,
        "dob"                         -> member.dateOfBirth.format(formatter),
        "pensionSchemeOrganisationID" -> userId
      )

      val audits = ipAudits()
      audits                                   should have size 1
      Json.parse(audits.head("requestJson")) shouldBe expectedPayload
    }

    "When the requested API version is V2.0" should {

      "map a Welsh resident for CY and CYPlusOne" in {
        stubIpResponse(200, successBody(current = "Welsh", nextYear = Some("Welsh")))

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
          Right(ResidencyStatus("welshResident", Some("welshResident")))

        verifyIpPost()
      }

      "map a Welsh resident moving to Scotland" in {
        stubIpResponse(200, successBody(current = "Welsh", nextYear = Some("Scottish")))

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
          Right(ResidencyStatus("welshResident", Some("scotResident")))

        verifyIpPost()
      }
    }

    "return only CY when CYPlusOne is missing and the no-next-year-status toggle is on" in {
      stubIpResponse(200, successBody(nextYear = None, deceased = None))

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
        Right(ResidencyStatus("otherUKResident", None))

      verifyIpPost()
    }

    "return internal server error, and audit MISSING_NEXT_YEAR_STATUS, when CYPlusOne is missing and the toggle is off" in {
      val connector = createIpConnector(allowNoNextYearStatusEnabled = false)
      stubIpResponse(200, successBody(nextYear = None))

      await(connector.getResidencyStatus(member, userId)) shouldBe
        Left(ResidencyStatusFailure(connector.error_InternalServerError, "Internal server error."))

      verifyIpPost()

      val audits       = ipAudits()
      assertSingleFailureAudit(
        audits,
        "reason"       -> "MISSING_NEXT_YEAR_STATUS",
        "httpStatus"   -> "200",
        "responseCode" -> "DO_NOT_RE_PROCESS"
      )
    }

    s"return matching failed, and audit MATCHING_FAILED with status 404, when $ipName returns 404" in {
      stubIpResponse(404, failureBody(ResidencyStatusFailure("STATUS_UNAVAILABLE", noStatusReason)))

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
        Left(ResidencyStatusFailure(appContext.matchingFailedStatus, noStatusReason))

      verifyIpPost()

      val audits       = ipAudits()
      assertSingleFailureAudit(
        audits,
        "reason"       -> "MATCHING_FAILED",
        "httpStatus"   -> "404",
        "responseCode" -> appContext.matchingFailedStatus
      )
    }

    s"return matching failed, and audit MATCHING_FAILED with status 403, when $ipName returns 403" in {
      stubIpResponse(403, """{"code":"STATUS_UNAVAILABLE"}""")

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
        Left(ResidencyStatusFailure(appContext.matchingFailedStatus, noStatusReason))

      verifyIpPost()

      val audits       = ipAudits()
      assertSingleFailureAudit(
        audits,
        "reason"       -> "MATCHING_FAILED",
        "httpStatus"   -> "403",
        "responseCode" -> appContext.matchingFailedStatus
      )
    }

    s"put the correlationId and requestId in the MDC of $ipName log lines, so logback can emit them as fields" in
      withCaptureOfLoggingFrom(ipLogger) { logs =>
        val requestId                        = "govuk-tax-abc-123"
        given hcWithRequestId: HeaderCarrier = HeaderCarrier(requestId = Some(RequestId(requestId)))

        stubIpResponse(404, failureBody(ResidencyStatusFailure("STATUS_UNAVAILABLE", noStatusReason)))

        await(defaultConnector.getResidencyStatus(member, userId))

        val failureLogs = logs.filter(_.getFormattedMessage.contains("outcome=FAILURE"))
        failureLogs should not be empty
        failureLogs.foreach { event =>
          event.getMDCPropertyMap.get(defaultConnector.correlationIdMdcKey) shouldBe uuid
          event.getMDCPropertyMap.get("X-Request-ID")                       shouldBe requestId
        }
      }

    s"return deceased, and audit DECEASED, when $ipName flags the member as deceased" in
      withCaptureOfLoggingFrom(ipLogger) { logs =>
        stubIpResponse(200, successBody(nextYear = Some("Uk"), deceased = Some(true)))

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
          Left(ResidencyStatusFailure("DECEASED", noStatusReason))

        verifyIpPost()

        val audits       = ipAudits()
        assertSingleFailureAudit(
          audits,
          "reason"       -> "DECEASED",
          "httpStatus"   -> "200",
          "responseCode" -> "DECEASED"
        )

        logs.map(event => event.getLevel -> event.getFormattedMessage) shouldBe List(
          Level.INFO ->
            (s"$tag outcome=FAILURE reason=DECEASED userId=$userId corrId=$uuid " +
              "attempt=1 responseCode=DECEASED status=200")
        )
      }

    s"return internal server error, and audit BAD_REQUEST, when $ipName returns 400" in {
      stubIpResponse(400, failureBody(ResidencyStatusFailure("DO_NOT_RE_PROCESS", "Internal server error.")))

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

      verifyIpPost()

      val audits = ipAudits()

      assertSingleFailureAudit(
        audits,
        "reason"       -> "BAD_REQUEST",
        "httpStatus"   -> "400",
        "responseCode" -> "DO_NOT_RE_PROCESS"
      )
    }

    s"retry, then return internal server error and audit each attempt, when $ipName returns 500" in
      withCaptureOfLoggingFrom(ipLogger) { logs =>
        stubIpResponse(500, failureBody(internalServerError))

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

        verifyIpPost(expectedCount = 3)

        val audits     = ipAudits()
        assertFailureAuditPerAttempt(
          audits,
          attempts = 3,
          "reason"     -> "INTERNAL_SERVER_ERROR",
          "httpStatus" -> "500"
        )

        // unexpected failures log at ERROR, once per attempt
        val errorLogs = messagesAt(Level.ERROR, logs)

        errorLogs should have size 3

        errorLogs.zipWithIndex.foreach { (line, i) =>
          line should include("outcome=FAILURE reason=INTERNAL_SERVER_ERROR")
          line should include(s"attempt=${i + 1}")
          line should include("status=500")
        }
      }

    s"retry, then return service unavailable and audit each attempt, when $ipName returns 503" in {
      stubIpResponse(503)

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
        Left(ResidencyStatusFailure("SERVICE_UNAVAILABLE", "Service unavailable"))

      verifyIpPost(expectedCount = 3)

      val audits     = ipAudits()
      assertFailureAuditPerAttempt(
        audits,
        attempts = 3,
        "reason"     -> "SERVICE_UNAVAILABLE",
        "httpStatus" -> "503"
      )
    }

    s"retry, then return internal server error and audit UNEXPECTED_STATUS, when $ipName returns a status we don't handle" in {
      stubIpResponse(502)

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

      verifyIpPost(expectedCount = 3)

      val audits = ipAudits()

      assertFailureAuditPerAttempt(
        audits,
        attempts = 3,
        "reason"       -> "UNEXPECTED_STATUS",
        "httpStatus"   -> "502",
        "responseCode" -> "INTERNAL_SERVER_ERROR"
      )
    }

    s"return internal server error, and audit TIMEOUT with no HTTP status, when the $ipName request times out" in {
      server.stubFor(
        post(urlEqualTo(ipUrl)).willReturn(aResponse().withStatus(200).withFixedDelay(4000))
      )

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

      eventually(timeout(Span(8, Seconds)), interval(Span(200, Millis))) {
        verifyIpPost()
      }

      val audits = ipAudits()

      assertSingleFailureAudit(
        audits,
        "reason"       -> "TIMEOUT",
        "cause"        -> "GatewayTimeoutException",
        "responseCode" -> "DO_NOT_RE_PROCESS"
      )
      audits.head.keySet should not contain "httpStatus"
    }

    s"return internal server error, and audit the failure, when $ipName resets the connection" in {
      val connector = createIpConnector(retryEnabled = false)
      server.stubFor(
        post(urlEqualTo(ipUrl)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
      )

      await(connector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

      verifyIpPost()

      val audits = ipAudits()

      assertSingleFailureAudit(
        audits,
        "reason"       -> "INTERNAL_SERVER_ERROR",
        "responseCode" -> "INTERNAL_SERVER_ERROR"
      )
      audits.head.keySet should contain("cause")
    }

    s"return internal server error, and audit CONNECTION_FAILURE, when $ipName refuses the connection" in {

      // a local port with nothing listening, so connecting to it is refused
      val unusedPort: Int = Using.resource(new ServerSocket(0))(_.getLocalPort)

      val connector = createIpConnector(retryEnabled = false, baseUrl = s"http://localhost:$unusedPort")

      await(connector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

      val audits = ipAudits()

      assertSingleFailureAudit(
        audits,
        "reason"       -> "CONNECTION_FAILURE",
        "cause"        -> "BadGatewayException",
        "responseCode" -> "INTERNAL_SERVER_ERROR"
      )

      audits.head.keySet should not contain "httpStatus"
    }

    s"retry, then return internal server error and audit PARSE_ERROR without parse paths, when $ipName returns non-JSON" in
      withCaptureOfLoggingFrom(ipLogger) { logs =>
        stubIpResponse(200, s"<html>${member.nino}</html>")

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

        verifyIpPost(expectedCount = 3)

        val audits = ipAudits()
        assertFailureAuditPerAttempt(audits, attempts = 3, "reason" -> "PARSE_ERROR", "httpStatus" -> "200")
        audits.foreach { audit =>
          audit.keySet should contain("cause")
          audit.keySet should not contain "parseErrors"
        }

        // the parser's message quotes the body; logs carry only the exception type
        val errorLogs = messagesAt(Level.ERROR, logs)

        errorLogs should have size 3
        errorLogs.foreach(_ should include("outcome=FAILURE reason=PARSE_ERROR"))
        errorLogs.foreach(_ should include("cause="))
        messages(logs).foreach(_ should not include member.nino)
        messages(logs).foreach(_ should not include "<html>")
      }

    "retry, then return internal server error and audit INVALID_RESPONSE with the failing JSON paths, " +
      s"when $ipName returns JSON of the wrong shape" in
      withCaptureOfLoggingFrom(ipLogger) { logs =>
        stubIpResponse(200, s"""{"nino":"${member.nino}","unexpected":"shape"}""")

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(internalServerError)

        verifyIpPost(expectedCount = 3)

        val audits = ipAudits()
        assertFailureAuditPerAttempt(audits, attempts = 3, "reason" -> "INVALID_RESPONSE", "httpStatus" -> "200")
        audits.foreach(_("parseErrors") should include("/currentYearResidencyStatus"))

        // logs name the failing JSON paths, never values in the body
        val errorLogs = messagesAt(Level.ERROR, logs)

        errorLogs should have size 3
        errorLogs.foreach(_ should include("outcome=FAILURE reason=INVALID_RESPONSE"))
        errorLogs.foreach(_ should include("parseErrors=/currentYearResidencyStatus"))
        messages(logs).foreach(_ should not include member.nino)
      }

    s"pass $ipName's failure body through, and audit ${ipName}_FAILURE_RESPONSE, when $ipName returns a failure body with 200" in {
      val ipFailure = ResidencyStatusFailure("STATUS_UNAVAILABLE", noStatusReason)
      stubIpResponse(200, failureBody(ipFailure))

      await(defaultConnector.getResidencyStatus(member, userId)) shouldBe Left(ipFailure)

      verifyIpPost()

      val audits = ipAudits()

      assertSingleFailureAudit(
        audits,
        "reason"       -> s"${ipName}_FAILURE_RESPONSE",
        "httpStatus"   -> "200",
        "responseCode" -> "STATUS_UNAVAILABLE"
      )
    }

    "for a bulk request" should {

      "retry a 429 when bulk retry is on but retry is off, auditing both attempts as FE_BULK" in {
        val connector = createIpConnector(retryEnabled = false, bulkRetryEnabled = true)
        stubIp429ThenSuccess("bulk-retry-429-then-success", successBody())

        await(connector.getResidencyStatus(member, userId, isBulkRequest = true)) shouldBe
          Right(ResidencyStatus("otherUKResident", Some("scotResident")))

        verifyIpPost(expectedCount = 2)

        val audits = ipAudits()
        audits should have size 2

        audits.head should contain allElementsOf baseAuditFields(1, "FAILURE", "FE_BULK") ++ Map(
          "reason"     -> "TOO_MANY_REQUESTS",
          "httpStatus" -> "429"
        )

        audits(1) should contain allElementsOf baseAuditFields(2, "SUCCESS", "FE_BULK") + ("httpStatus" -> "200")
      }

      "not retry a 429 when both bulk retry and retry are off" in {
        val connector = createIpConnector(retryEnabled = false, bulkRetryEnabled = false)
        stubIpResponse(429)

        await(connector.getResidencyStatus(member, userId, isBulkRequest = true)) shouldBe
          Left(ResidencyStatusFailure("TOO_MANY_REQUESTS", "Too Many Requests."))

        verifyIpPost()

        val audits = ipAudits()
        audits should have size 1

        audits.head should contain allElementsOf baseAuditFields(
          1,
          "FAILURE",
          "FE_BULK"
        ) + ("reason" -> "TOO_MANY_REQUESTS")
      }
    }

    "retrying" should {

      "succeed on the second attempt after a 429, auditing a FAILURE then a SUCCESS under one correlation id" in {
        stubIp429ThenSuccess("retry-429-then-success", successBody(nextYear = None))

        await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
          Right(ResidencyStatus("otherUKResident"))

        verifyIpPost(expectedCount = 2)

        val audits = ipAudits()
        audits.map(a => a("attempt") -> a("outcome")) shouldBe List("1" -> "FAILURE", "2" -> "SUCCESS")
        audits.map(_("correlationId")).distinct       shouldBe List(uuid)
      }

      s"give up after 3 attempts when $ipName keeps returning 429, auditing every attempt" in
        withCaptureOfLoggingFrom(ipLogger) { logs =>
          stubIpResponse(429)

          await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
            Left(ResidencyStatusFailure("TOO_MANY_REQUESTS", "Too Many Requests."))

          verifyIpPost(expectedCount = 3)

          val audits       = ipAudits()
          assertFailureAuditPerAttempt(
            audits,
            attempts = 3,
            "reason"       -> "TOO_MANY_REQUESTS",
            "httpStatus"   -> "429",
            "responseCode" -> "TOO_MANY_REQUESTS"
          )

          // throttling logs at WARN - a failure line per attempt, and a retry line before attempts 2 and 3
          val warningLogs = messagesAt(Level.WARN, logs)
          warningLogs.filter(_.contains("outcome=FAILURE reason=TOO_MANY_REQUESTS")) should have size 3

          warningLogs.filter(_.contains(s"Retrying $ipName call")) shouldBe List(
            s"$tag Retrying $ipName call userId=$userId corrId=$uuid attempt=2",
            s"$tag Retrying $ipName call userId=$userId corrId=$uuid attempt=3"
          )

          messagesAt(Level.ERROR, logs) shouldBe empty
        }

      "log and audit the incoming requestId alongside the correlationId on every attempt" in
        withCaptureOfLoggingFrom(ipLogger) { logs =>
          val requestId                        = "govuk-tax-4e9f-aabb-1234"
          given hcWithRequestId: HeaderCarrier = HeaderCarrier(requestId = Some(RequestId(requestId)))

          stubIpResponse(429)

          await(defaultConnector.getResidencyStatus(member, userId)) shouldBe
            Left(ResidencyStatusFailure("TOO_MANY_REQUESTS", "Too Many Requests."))

          verifyIpPost(expectedCount = 3)

          // the requestId sits beside the correlationId in every audit event
          val audits = ipAudits()
          audits should have size 3
          audits.foreach(_ should contain allElementsOf Map("correlationId" -> uuid, "requestId" -> requestId))

          // and beside the correlationId in the retry log line
          messagesAt(Level.WARN, logs).filter(_.contains(s"Retrying $ipName call")) shouldBe List(
            s"$tag Retrying $ipName call userId=$userId corrId=$uuid attempt=2 requestId=$requestId",
            s"$tag Retrying $ipName call userId=$userId corrId=$uuid attempt=3 requestId=$requestId"
          )
        }
    }
  }

}

class DesConnectorSpec extends IntegrationPlatformConnectorSpec {
  override def ipName              = "DES"
  override def ipAuditType: String = DES_AUDIT_TYPE

  override def fakeApplication(): Application =
    applicationBuilder()
      .configure("toggle-feature.hip.api-6xxx" -> false)
      .build()

}

class HipConnectorSpec extends IntegrationPlatformConnectorSpec {
  override def ipName              = "HIP"
  override def ipAuditType: String = HIP_AUDIT_TYPE

  override def fakeApplication(): Application =
    applicationBuilder()
      .configure("toggle-feature.hip.api-6xxx" -> true)
      .build()

}

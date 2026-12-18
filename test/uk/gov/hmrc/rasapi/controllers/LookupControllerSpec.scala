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

package uk.gov.hmrc.rasapi.controllers

import ch.qos.logback.classic.Level
import org.mockito.ArgumentMatchers.{eq as Meq, *}
import org.mockito.Mockito.*
import org.scalatest.BeforeAndAfter
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.mockito.MockitoSugar
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.{Application, Logger}
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.libs.functional.syntax.*
import play.api.libs.json.{JsPath, Json, Writes}
import play.api.mvc.{BodyParsers, ControllerComponents}
import play.api.test.Helpers.*
import play.api.test.{FakeRequest, Helpers}
import play.api.{Application, Logger}
import play.mvc.Http.HeaderNames
import uk.gov.hmrc.auth.core.*
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.play.bootstrap.tools.LogCapturing
import uk.gov.hmrc.rasapi.config.AppContext
import uk.gov.hmrc.rasapi.connectors.IntegrationPlatformRouter
import uk.gov.hmrc.rasapi.controllers.lookupController.LookupController
import uk.gov.hmrc.rasapi.helpers.ResidencyYearResolver
import uk.gov.hmrc.rasapi.metrics.Metrics
import uk.gov.hmrc.rasapi.models.{Nino, *}
import uk.gov.hmrc.rasapi.services.AuditService
import uk.gov.hmrc.rasapi.utils.ErrorConverter

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{ExecutionContext, Future}

class LookupControllerSpec
    extends AnyWordSpecLike
      with Matchers
      with MockitoSugar
      with GuiceOneAppPerSuite
      with BeforeAndAfter
      with LogCapturing {

  implicit override lazy val app: Application = new GuiceApplicationBuilder()
    .build()

  given hc: HeaderCarrier = HeaderCarrier()

  val acceptHeader: (String, String)   = (HeaderNames.ACCEPT, "application/vnd.hmrc.2.0+json")
  val acceptHeaderV1: (String, String) = (HeaderNames.ACCEPT, "application/vnd.hmrc.1.0+json")

  val mockIntegrationPlatformRouter: IntegrationPlatformRouter = mock[IntegrationPlatformRouter]
  val mockAuditService: AuditService                           = mock[AuditService]
  val mockAuthConnector: AuthConnector                         = mock[AuthConnector]
  val mockResidencyYearResolver: ResidencyYearResolver         = mock[ResidencyYearResolver]
  val mockMetrics: Metrics                                     = app.injector.instanceOf[Metrics]
  val appContext: AppContext                                   = app.injector.instanceOf[AppContext]
  val errorConverer: ErrorConverter                            = app.injector.instanceOf[ErrorConverter]
  val mockCC: ControllerComponents                             = stubControllerComponents()
  val mockParser: BodyParsers.Default                          = app.injector.instanceOf[BodyParsers.Default]

  val expectedNino: Nino = uk.gov.hmrc.rasapi.models.Nino("LE241131B")

  private val enrolmentIdentifier1 = EnrolmentIdentifier("PSAID", "A123456")

  private val enrolment1 =
    Enrolment(key = "HMRC-PSA-ORG", identifiers = List(enrolmentIdentifier1), state = "Activated", None)

  private val enrolmentIdentifier2 = EnrolmentIdentifier("PPID", "A123456")

  private val enrolment2 =
    Enrolment(key = "HMRC-PP-ORG", identifiers = List(enrolmentIdentifier2), state = "Activated", None)

  private val enrolmentIdentifier3 = EnrolmentIdentifier("PSAID", "A123456")

  private val enrolment3 =
    new Enrolment(key = "HMRC-PODS-ORG", identifiers = List(enrolmentIdentifier3), state = "Activated", None)

  private val enrolmentIdentifier4 = EnrolmentIdentifier("PSPID", "A123456")

  private val enrolment4 =
    new Enrolment(key = "HMRC-PODSPP-ORG", identifiers = List(enrolmentIdentifier4), state = "Activated", None)

  private val enrolments = Enrolments(Set(enrolment1, enrolment2, enrolment3, enrolment4))

  val successfulRetrieval: Future[Enrolments] = Future.successful(enrolments)

  val individualDetails: IndividualDetails = IndividualDetails(
    "LE241131B",
    "Joe",
    "Bloggs",
    LocalDate.parse("1990-12-03", DateTimeFormatter.ofPattern("yyyy-MM-dd"))
  )

  val STATUS_DECEASED: String              = "DECEASED"
  val STATUS_MATCHING_FAILED: String       = "STATUS_UNAVAILABLE"
  val STATUS_INTERNAL_SERVER_ERROR: String = "INTERNAL_SERVER_ERROR"
  val STATUS_TOO_MANY_REQUESTS: String     = "TOO_MANY_REQUESTS"
  val STATUS_SERVICE_UNAVAILABLE: String   = "SERVICE_UNAVAILABLE"

  given individualDetailssWrites: Writes[IndividualDetails] = (
    (JsPath \ "nino").write[String] and
      (JsPath \ "firstName").write[String] and
      (JsPath \ "lastName").write[String] and
      (JsPath \ "dateOfBirth").write[String].contramap[LocalDate](_.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
  ) { d =>
    (d.nino, d.firstName, d.lastName, d.dateOfBirth)
  }

  object TestLookupController
      extends LookupController(
        mockIntegrationPlatformRouter,
        mockMetrics,
        mockAuditService,
        mockAuthConnector,
        mockResidencyYearResolver,
        appContext,
        errorConverer,
        mockCC,
        mockParser
      ) {

    override def getCurrentDate: LocalDate = LocalDate.of(2018, 7, 6)

    override lazy val allowDefaultRUK: Boolean           = false
    override lazy val STATUS_DECEASED: String            = "DECEASED"
    override lazy val STATUS_MATCHING_FAILED: String     = "STATUS_UNAVAILABLE"
    override lazy val STATUS_TOO_MANY_REQUESTS: String   = "TOO_MANY_REQUESTS"
    override lazy val STATUS_SERVICE_UNAVAILABLE: String = "SERVICE_UNAVAILABLE"

    // The `Logging` trait names the logger after this anonymous subclass, so expose it for LogCapturing.
    def loggerForTest: Logger = logger
  }

  object TestLookupControllerFeb18
      extends LookupController(
        mockIntegrationPlatformRouter,
        mockMetrics,
        mockAuditService,
        mockAuthConnector,
        mockResidencyYearResolver,
        appContext,
        errorConverer,
        mockCC,
        mockParser
      ) {
    override def getCurrentDate: LocalDate = LocalDate.of(2018, 2, 15)

    override lazy val allowDefaultRUK: Boolean           = true
    override lazy val STATUS_DECEASED: String            = "DECEASED"
    override lazy val STATUS_MATCHING_FAILED: String     = "STATUS_UNAVAILABLE"
    override lazy val STATUS_TOO_MANY_REQUESTS: String   = "TOO_MANY_REQUESTS"
    override lazy val STATUS_SERVICE_UNAVAILABLE: String = "SERVICE_UNAVAILABLE"
  }

  object TestLookupControllerFeb19
      extends LookupController(
        mockIntegrationPlatformRouter,
        mockMetrics,
        mockAuditService,
        mockAuthConnector,
        mockResidencyYearResolver,
        appContext,
        errorConverer,
        mockCC,
        mockParser
      ) {
    override def getCurrentDate: LocalDate = LocalDate.of(2019, 2, 15)

    override lazy val allowDefaultRUK: Boolean           = false
    override lazy val STATUS_DECEASED: String            = "DECEASED"
    override lazy val STATUS_MATCHING_FAILED: String     = "STATUS_UNAVAILABLE"
    override lazy val STATUS_SERVICE_UNAVAILABLE: String = "SERVICE_UNAVAILABLE"
    override lazy val STATUS_TOO_MANY_REQUESTS: String   = "TOO_MANY_REQUESTS"
  }

  object TestLookupControllerVersion1
      extends LookupController(
        mockIntegrationPlatformRouter,
        mockMetrics,
        mockAuditService,
        mockAuthConnector,
        mockResidencyYearResolver,
        appContext,
        errorConverer,
        mockCC,
        mockParser
      ) {
    override def getCurrentDate: LocalDate = LocalDate.of(2019, 1, 1)

    override lazy val allowDefaultRUK: Boolean           = false
    override lazy val STATUS_DECEASED: String            = "DECEASED"
    override lazy val STATUS_MATCHING_FAILED: String     = "STATUS_UNAVAILABLE"
    override lazy val STATUS_TOO_MANY_REQUESTS: String   = "TOO_MANY_REQUESTS"
    override lazy val STATUS_SERVICE_UNAVAILABLE: String = "SERVICE_UNAVAILABLE"
  }

  before {
    reset(mockAuditService)
    reset(mockIntegrationPlatformRouter)
    when(mockIntegrationPlatformRouter.otherUk).thenReturn("otherUKResident")
    when(mockIntegrationPlatformRouter.scotRes).thenReturn("scotResident")
  }

  "The lookup controller endpoint" should {

    "audit a successful lookup response" when {
      "a valid request has been submitted and the date is between january and april 2018" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(true)

        val residencyStatus = ResidencyStatus("scotResident", Some("otherUKResident"))

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Right(residencyStatus)))

        await(
          TestLookupControllerFeb18.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, s"/residency-status")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )
        )

        verify(mockAuditService).audit(
          auditType = Meq("ReliefAtSourceResidency"),
          path = Meq(s"/residency-status"),
          auditData = Meq(
            Map(
              "successfulLookup" -> "true",
              "CYStatus"         -> "otherUKResident",
              "NextCYStatus"     -> "otherUKResident",
              "nino"             -> "LE241131B",
              "userIdentifier"   -> "A123456",
              "requestSource"    -> "API",
              "rasApiVersion"    -> "v2"
            )
          )
        )(using any())
      }

      "a valid request has been submitted and the date is between january and april 2019" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(true)

        val residencyStatus = ResidencyStatus("scotResident", Some("otherUKResident"))

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Right(residencyStatus)))

        await(
          TestLookupControllerFeb19.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, s"/residency-status")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )
        )

        verify(mockAuditService).audit(
          auditType = Meq("ReliefAtSourceResidency"),
          path = Meq(s"/residency-status"),
          auditData = Meq(
            Map(
              "successfulLookup" -> "true",
              "CYStatus"         -> "scotResident",
              "NextCYStatus"     -> "otherUKResident",
              "nino"             -> "LE241131B",
              "userIdentifier"   -> "A123456",
              "requestSource"    -> "API",
              "rasApiVersion"    -> "v2"
            )
          )
        )(using any())
      }

      "a valid request has been submitted and the date is between april and december" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(false)

        val residencyStatus = ResidencyStatus("otherUKResident", Some("otherUKResident"))

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Right(residencyStatus)))

        await(
          TestLookupController.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, s"/residency-status")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )
        )

        verify(mockAuditService).audit(
          auditType = Meq("ReliefAtSourceResidency"),
          path = Meq(s"/residency-status"),
          auditData = Meq(
            Map(
              "successfulLookup" -> "true",
              "CYStatus"         -> "otherUKResident",
              "nino"             -> "LE241131B",
              "userIdentifier"   -> "A123456",
              "requestSource"    -> "API",
              "rasApiVersion"    -> "v2"
            )
          )
        )(using any())
      }

      "a valid request has been submitted and the date is between april and december and the individual is deceased" in {
        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(false)

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(ResidencyStatusFailure(STATUS_DECEASED, "Individual is deceased"))))

        await(
          TestLookupController.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, s"/residency-status")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )
        )

        verify(mockAuditService).audit(
          auditType = Meq("ReliefAtSourceResidency"),
          path = Meq(s"/residency-status"),
          auditData = Meq(
            Map(
              "successfulLookup" -> "false",
              "reason"           -> STATUS_DECEASED,
              "nino"             -> "LE241131B",
              "userIdentifier"   -> "A123456",
              "requestSource"    -> "API",
              "rasApiVersion"    -> "v2"
            )
          )
        )(using any())
      }
    }

    "audit a unsuccessful lookup response" when {

      "a no match is returned" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val residencyStatusFailure = ResidencyStatusFailure("STATUS_UNAVAILABLE", "")

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(residencyStatusFailure)))

        await(
          TestLookupController.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, s"/residency-status")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )
        )

        verify(mockAuditService).audit(
          auditType = Meq("ReliefAtSourceResidency"),
          path = Meq(s"/residency-status"),
          auditData = Meq(
            Map(
              "nino"             -> "LE241131B",
              "successfulLookup" -> "false",
              "reason"           -> "MATCHING_FAILED",
              "userIdentifier"   -> "A123456",
              "requestSource"    -> "API",
              "rasApiVersion"    -> "v2"
            )
          )
        )(using any())
      }

      "a problem has occurred in the Head of Duty (HoD) system" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val residencyStatusFailure = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "")

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(residencyStatusFailure)))

        await(
          TestLookupController.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, s"/residency-status")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )
        )

        verify(mockAuditService).audit(
          auditType = Meq("ReliefAtSourceResidency"),
          path = Meq(s"/residency-status"),
          auditData = Meq(
            Map(
              "nino"             -> "LE241131B",
              "successfulLookup" -> "false",
              "reason"           -> s"$STATUS_INTERNAL_SERVER_ERROR",
              "userIdentifier"   -> "A123456",
              "requestSource"    -> "API",
              "rasApiVersion"    -> "v2"
            )
          )
        )(using any())
      }
    }
  }

  "LookupController" when {

    "a version 1.0 request payload is given" should {
      "return status 406 with NOT_ACCEPTABLE response" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(true)

        val residencyStatus = ResidencyStatus("scotResident", Some("otherUKResident"))

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Right(residencyStatus)))

        val result = TestLookupControllerVersion1.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeaderV1)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe NOT_ACCEPTABLE
        contentAsJson(result) shouldBe ApiErrorResponse.acceptHeaderInvalid.toJson
      }
    }
    "a version 2.0 request payload is given" should {
      "return status 200 with correct residency status json" when {
        "a valid request payload is given and the date of the request is between january and april 2018" in {

          when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

          when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(true)

          val residencyStatus = ResidencyStatus("scotResident", Some("otherUKResident"))

          val expectedJsonResult = Json.parse("""
                        {
                          "currentYearResidencyStatus" : "otherUKResident",
                          "nextYearForecastResidencyStatus" : "otherUKResident"
                        }
                      """.stripMargin)

          when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
            .thenReturn(Future.successful(Right(residencyStatus)))

          val result = TestLookupControllerFeb18.getResidencyStatus
            .apply(
              FakeRequest(Helpers.GET, "/")
                .withHeaders(acceptHeader)
                .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
            )

          status(result)        shouldBe OK
          contentAsJson(result) shouldBe expectedJsonResult
        }
      }
    }

    "return status 400" when {
      "an invalid payload is provided" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val invalidPayload = Json.parse(
          """
            |{
            |   "firstName": "Joe",
            |   "nino": "AA123243E",
            |   "dob": ""
            |}
            """.stripMargin
        )

        val expectedJsonResult = Json.parse("""
            |{
            |  "code": "BAD_REQUEST",
            |  "message": "Bad Request",
            |  "errors": [
            |     {
            |       "code": "MISSING_FIELD",
            |       "message": "This field is required",
            |       "path": "/lastName"
            |     },
            |     {
            |       "code": "MISSING_FIELD",
            |       "message": "This field is required",
            |       "path": "/dateOfBirth"
            |     },
            |     {
            |       "code": "INVALID_FORMAT",
            |       "message": "Invalid format has been used",
            |       "path": "/nino"
            |     }
            |  ]
            |}
            """.stripMargin)

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader)
              .withJsonBody(invalidPayload)
          )

        status(result)        shouldBe BAD_REQUEST
        contentAsJson(result) shouldBe expectedJsonResult
      }
    }

    "return status 401 (Unauthorised)" when {
      "a valid lookup request has been submitted with no PSA or PP enrolments" in {

        when(mockAuthConnector.authorise[Option[String]](any(), any())(any(), any()))
          .thenReturn(Future.failed(new InsufficientEnrolments))

        val authorisationHeader: (String, String) = (HeaderNames.AUTHORIZATION, "Bearer ABC")

        val expectedJsonResult = Json.parse("""
            |{
            |  "code": "UNAUTHORIZED",
            |  "message": "Supplied OAuth token not authorised to access data for given tax identifier(s)"
            |}
            """.stripMargin)

        val result = TestLookupController.getResidencyStatus
          .apply(FakeRequest(Helpers.GET, "/").withHeaders(acceptHeader, authorisationHeader))

        status(result)        shouldBe UNAUTHORIZED
        contentAsJson(result) shouldBe expectedJsonResult
      }

      "a valid lookup request has been submitted with no authorization header present" in {

        when(mockAuthConnector.authorise[Option[String]](any(), any())(any(), any()))
          .thenReturn(Future.failed(new MissingBearerToken))

        val expectedJsonResult = Json.parse("""
            |{
            |  "code": "INVALID_CREDENTIALS",
            |  "message": "Invalid OAuth token supplied for user-restricted or application-restricted resource (including expired token)"
            |}
            """.stripMargin)

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe UNAUTHORIZED
        contentAsJson(result) shouldBe expectedJsonResult
      }

      "a valid lookup request has been submitted with no value declared in the authorization header" in {

        when(mockAuthConnector.authorise[Option[String]](any(), any())(any(), any()))
          .thenReturn(Future.failed(new InvalidBearerToken))

        val authorisationHeader: (String, String) = (HeaderNames.AUTHORIZATION, "")

        val expectedJsonResult = Json.parse("""
            |{
            |  "code": "INVALID_CREDENTIALS",
            |  "message": "Invalid OAuth token supplied for user-restricted or application-restricted resource (including expired token)"
            |}
            """.stripMargin)

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader, authorisationHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe UNAUTHORIZED
        contentAsJson(result) shouldBe expectedJsonResult
      }

      "a valid lookup request has been submitted with an expired bearer token in the authorization header" in {
        // The bearer token used in this test is not valid but for purposes of testing is being treated as a valid bearer token.

        when(mockAuthConnector.authorise[Option[String]](any(), any())(any(), any()))
          .thenReturn(Future.failed(new BearerTokenExpired))

        val authorisationHeader: (String, String) = (HeaderNames.AUTHORIZATION, "")

        val expectedJsonResult = Json.parse("""
            |{
            |  "code": "INVALID_CREDENTIALS",
            |  "message": "Invalid OAuth token supplied for user-restricted or application-restricted resource (including expired token)"
            |}
            """.stripMargin)

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader, authorisationHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe UNAUTHORIZED
        contentAsJson(result) shouldBe expectedJsonResult
      }

      "a valid match request has been submitted with an invalid bearer token in the authorization header" in {

        when(mockAuthConnector.authorise[Option[String]](any(), any())(any(), any()))
          .thenReturn(Future.failed(new SessionRecordNotFound))

        val authorisationHeader: (String, String) = (HeaderNames.AUTHORIZATION, "Bearer ABC")

        val expectedJsonResult = Json.parse("""
            |{
            |  "code": "INVALID_CREDENTIALS",
            |  "message": "Invalid OAuth token supplied for user-restricted or application-restricted resource (including expired token)"
            |}
            """.stripMargin)

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader, authorisationHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe UNAUTHORIZED
        contentAsJson(result) shouldBe expectedJsonResult
      }
    }

    "return status 403" when {
      "MATCHING_FAILED is returned from the connector" in {
        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val expectedJsonResult = Json.parse(s"""
             |{
             |  "code": "$STATUS_MATCHING_FAILED",
             |  "message": "Cannot provide a residency status for this pension scheme member."
             |}
             """.stripMargin)

        val residencyStatusFailure = ResidencyStatusFailure("STATUS_UNAVAILABLE", "")

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(residencyStatusFailure)))

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe FORBIDDEN
        contentAsJson(result) shouldBe expectedJsonResult
      }
    }

    "return status 429" when {

      "when residency status is not returned from the response handler service" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val residencyStatusFailure = ResidencyStatusFailure("TOO_MANY_REQUESTS", "")

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(residencyStatusFailure)))

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result) shouldBe TOO_MANY_REQUESTS
      }
    }

    "return status 500" when {

      "when residency status is not returned from the response handler service" in {

        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val expectedJsonResult = Json.parse(s"""
             |{
             |  "code": "$STATUS_INTERNAL_SERVER_ERROR",
             |  "message": "Internal server error"
             |}
             """.stripMargin)

        val residencyStatusFailure = ResidencyStatusFailure("INTERNAL_SERVER_ERROR", "")

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(residencyStatusFailure)))

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe INTERNAL_SERVER_ERROR
        contentAsJson(result) shouldBe expectedJsonResult
      }
    }

    "return status 503" when {
      "DES returns a service unavailable response" in {
        when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)

        val expectedJsonResult = Json.parse(s"""
             |{
             |  "code": "SERVER_ERROR",
             |  "message": "Service unavailable"
             |}
             """.stripMargin)

        val residencyStatusFailure = ResidencyStatusFailure("SERVICE_UNAVAILABLE", "")

        when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any()))
          .thenReturn(Future.successful(Left(residencyStatusFailure)))

        val result = TestLookupController.getResidencyStatus
          .apply(
            FakeRequest(Helpers.GET, "/")
              .withHeaders(acceptHeader)
              .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))
          )

        status(result)        shouldBe SERVICE_UNAVAILABLE
        contentAsJson(result) shouldBe expectedJsonResult
      }
    }
  }

  "LookupController.getVersion" should {
    import TestLookupController.getVersion

    "return None when the Accept header requests version 1.0" in {
      FakeRequest(Helpers.GET, "/").withHeaders(acceptHeaderV1).getVersion shouldBe None
    }

    "return Some(V2_0) when the Accept header requests version 2.0" in {
      FakeRequest(Helpers.GET, "/").withHeaders(acceptHeader).getVersion shouldBe Some(V2_0)
    }

    "return None when the Accept header is invalid" in {
      FakeRequest(Helpers.GET, "/")
        .withHeaders(HeaderNames.ACCEPT -> "application/vnd.hmrc.9.9+json")
        .getVersion shouldBe None
    }

    "return None when the Accept header is missing" in {
      FakeRequest(Helpers.GET, "/").getVersion shouldBe None
    }
  }

  "LookupController logging" should {

    def validRequest =
      FakeRequest(Helpers.GET, "/residency-status")
        .withHeaders(acceptHeader)
        .withJsonBody(Json.toJson(individualDetails)(individualDetailssWrites))

    def stubDesResult(result: Either[ResidencyStatusFailure, ResidencyStatus]): Unit =
      when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any())(using any[HeaderCarrier]))
        .thenReturn(Future.successful(result))

    "log at INFO level when a residency status is returned successfully" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      when(mockResidencyYearResolver.isBetweenJanAndApril).thenReturn(false)
      stubDesResult(Right(ResidencyStatus("otherUKResident", Some("otherUKResident"))))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.INFO -> "[LookupController][getResidencyStatus] Residency status returned successfully for userId (A123456)."
        )
      }
    }

    "log at INFO level when the individual is deceased" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      stubDesResult(Left(ResidencyStatusFailure(STATUS_DECEASED, "Individual is deceased")))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.INFO -> "[LookupController][getResidencyStatus] Individual is deceased for userId (A123456)."
        )
      }
    }

    "log at WARN level when the individual is not matched" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      stubDesResult(Left(ResidencyStatusFailure(STATUS_MATCHING_FAILED, "")))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.WARN -> "[LookupController][getResidencyStatus] Individual not matched for userId (A123456)."
        )
      }
    }

    "log at WARN level including the error code when DES returns an unexpected error" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      stubDesResult(Left(ResidencyStatusFailure(STATUS_INTERNAL_SERVER_ERROR, "")))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.WARN -> s"[LookupController][getResidencyStatus] Error returned from DES, error code: $STATUS_INTERNAL_SERVER_ERROR for userId (A123456)."
        )
      }
    }

    "log at ERROR level when DES reports too many requests" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      stubDesResult(Left(ResidencyStatusFailure(STATUS_TOO_MANY_REQUESTS, "")))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.ERROR -> "[LookupController][getResidencyStatus] Too Many Requests for userId (A123456)."
        )
      }
    }

    "log at ERROR level when DES is unavailable" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      stubDesResult(Left(ResidencyStatusFailure(STATUS_SERVICE_UNAVAILABLE, "")))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.ERROR -> "[LookupController][getResidencyStatus] Service unavailable for userId (A123456)."
        )
      }
    }

    "log at ERROR level including the exception message when the DES call fails" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any())).thenReturn(successfulRetrieval)
      when(mockIntegrationPlatformRouter.getResidencyStatus(any(), any(), any())(using any[HeaderCarrier]))
        .thenReturn(Future.failed(new RuntimeException("DES exploded")))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.ERROR -> "[LookupController][getResidencyStatus] Error occurred for userId (A123456), Exception message: DES exploded"
        )
      }
    }

    "log at WARN level when the user has insufficient privileges" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any()))
        .thenReturn(Future.failed(new InsufficientEnrolments))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.WARN -> "[LookupController][getResidencyStatus] Insufficient privileges"
        )
      }
    }

    "log at WARN level when there is no active session" in {
      when(mockAuthConnector.authorise[Enrolments](any(), any())(any(), any()))
        .thenReturn(Future.failed(new MissingBearerToken))

      withCaptureOfLoggingFrom(TestLookupController.loggerForTest) { logs =>
        await(TestLookupController.getResidencyStatus.apply(validRequest))

        logs.map(event => event.getLevel -> event.getMessage) should contain(
          Level.WARN -> "[LookupController][getResidencyStatus] Inactive session"
        )
      }
    }
  }

}


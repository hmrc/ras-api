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

import play.api.Logging
import play.api.libs.json.{JsError, JsValue, JsSuccess, Json, Reads}
import play.api.libs.ws.JsonBodyWritables.writeableOf_JsValue
import uk.gov.hmrc.http.*
import uk.gov.hmrc.play.bootstrap.http.HttpClientV2Provider
import uk.gov.hmrc.rasapi.config.AppContext
import uk.gov.hmrc.rasapi.models.*
import uk.gov.hmrc.rasapi.models.FailureReason.*
import uk.gov.hmrc.rasapi.services.AuditService
import uk.gov.hmrc.rasapi.utils.{CorrelationIdGenerator, LogHelper}
import uk.gov.hmrc.rasapi.utils.LogHelper.failureText

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID.randomUUID
import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

class HipConnector @Inject() (
  httpPost: HttpClientV2Provider,
  val auditService: AuditService,
  val appContext: AppContext,
  correlationIdGenerator: CorrelationIdGenerator
)(using ec: ExecutionContext)
    extends Logging {

  val uk       = "Uk"
  val scot     = "Scottish"
  val scotRes  = "scotResident"
  val welsh    = "Welsh"
  val welshRes = "welshResident"
  val otherUk  = "otherUKResident"

  protected[connectors] val HIP_AUDIT_TYPE: String = "ReliefAtSourceAudit_DES_Response"

  private val tag = "[HipConnector][getResidencyStatus]"

  lazy val hipBaseUrl: String                = appContext.servicesConfig.baseUrl("hip")
  lazy val error_InternalServerError: String = appContext.internalServerErrorStatus
  lazy val error_Deceased: String            = appContext.deceasedStatus
  lazy val error_MatchingFailed: String      = appContext.matchingFailedStatus
  lazy val error_DoNotReProcess: String      = appContext.doNotReProcessStatus
  lazy val error_ServiceUnavailable: String  = appContext.serviceUnavailableStatus
  lazy val allowNoNextYearStatus: Boolean    = appContext.allowNoNextYearStatus
  lazy val retryLimit: Int                   = appContext.requestRetryLimit
  lazy val retryDelay: Int                   = appContext.retryDelay
  lazy val isRetryEnabled: Boolean           = appContext.retryEnabled
  lazy val isBulkRetryEnabled: Boolean       = appContext.bulkRetryEnabled
  lazy val error_TooManyRequests: String     = appContext.tooManyRequestsStatus

  lazy val nonRetryableErrors: Seq[String] = List(error_MatchingFailed, error_Deceased, error_DoNotReProcess)

  def canRetryRequest(isBulkRequest: Boolean): Boolean = isRetryEnabled || (isBulkRetryEnabled && isBulkRequest)

  def isCodeRetryable(code: String, isBulkRequest: Boolean): Boolean =
    canRetryRequest(isBulkRequest) && !nonRetryableErrors.contains(code)

  def getResidencyStatus(
    member: IndividualDetails,
    userId: String,
    isBulkRequest: Boolean = false
  )(using hc: HeaderCarrier): Future[Either[ResidencyStatusFailure, ResidencyStatus]] = {

    lazy val hipUri: String = s"$hipBaseUrl/paye/person/regional-residency-status"
    val corrId    = correlationIdGenerator.correlationId
    val requestId = hc.requestId.map(_.value)

    lazy val hipHeaders = Seq(
      "Authorization"         -> s"Basic ${appContext.hipAuthToken}",
      "Content-Type"          -> "application/json",
      "correlationId"         -> corrId,
      "gov-uk-originator-id"  -> appContext.hipOriginator,
      "X-Receipt-Date"        -> DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(ChronoUnit.SECONDS)),
      "X-Transmitting-System" -> "HIP"
    )

    def getResultAndProcess(retryCount: Int = 1): Future[Either[ResidencyStatusFailure, ResidencyStatus]] = {
      val requestData = DesRequestData(userId, member.nino, corrId, requestId, retryCount, isBulkRequest)

      if (retryCount > 1) {
        logger.warn(
          s"$tag Retrying HIP call userId=$userId corrId=$corrId attempt=$retryCount ${LogHelper.requestId(hc)}".trim
        )
      }

      sendResidencyStatusRequest(hipUri, member, hipHeaders, requestData) flatMap {
        case Right(result)                                                                          => Future.successful(Right(result))
        case Left(result) if retryCount < retryLimit && isCodeRetryable(result.code, isBulkRequest) =>
          Thread.sleep(retryDelay) // Delay before sending to HoD to try to avoid transactions per second(tps) clash
          getResultAndProcess(retryCount + 1)
        case Left(result)                                                                           =>
          Future.successful(
            Left(result.copy(code = result.code.replace(error_DoNotReProcess, error_InternalServerError)))
          )
      }
    }

    getResultAndProcess()
  }

  private def sendResidencyStatusRequest(
    uri: String,
    member: IndividualDetails,
    hipHeaders: Seq[(String, String)],
    call: DesRequestData
  )(using hc: HeaderCarrier): Future[Either[ResidencyStatusFailure, ResidencyStatus]] = {

    val payload = {
      import member.*
      val hipPayload = HipPayload(nino, firstName, lastName, dateOfBirth = dateOfBirth.toString, pensionSchemeOrganisationID = call.userId)
      Json.toJson[HipPayload](hipPayload)
    }

    val hipHc = HeaderCarrier(requestId = hc.requestId, sessionId = hc.sessionId)

    httpPost
      .get()
      .post(url"$uri")(using hipHc)
      .setHeader(hipHeaders *)
      .withBody(payload)
      .execute[HttpResponse]
      .map(resolveResponse)
      .recover { case e => Left(handleException(e)) }
      .map(recordRequestAndTransformResult(_, call, uri, Json.stringify(payload)))
  }
 
  private def resolveResponse(httpResponse: HttpResponse): Either[ConnectorFailure, (ResidencyStatus, Int)] = {
    val respStatus = httpResponse.status
    httpResponse.json.validate[ResidencyStatusSuccess](ResidencyStatusFormats.successFormats) match {      
      case JsSuccess(rsSuccess,_) if rsSuccess.deseasedIndicator.contains (true) =>
        Left(ConnectorFailure(DECEASED, Some(respStatus)))
      
      case JsSuccess(rsSuccess, _) if rsSuccess.nextYearResidencyStatus.isEmpty && !allowNoNextYearStatus =>
        Left(ConnectorFailure(MISSING_NEXT_YEAR_STATUS, Some(respStatus)))

      case JsSuccess(rsSuccess,_) =>
        Right(ResidencyStatus(convertResidencyStatus(rsSuccess.currentYearResidencyStatus),
                                    rsSuccess.nextYearResidencyStatus.map(convertResidencyStatus) ) -> respStatus )

      case JsError(errors) => Left(ConnectorFailure.invalidResponse(respStatus, errors))
    }
  }

  private def handleException(e: Throwable): ConnectorFailure = e match {
    case _: BadRequestException                 => validateFailureResponseJson[Hip400Response](e, BAD_REQUEST, 400)      
    case _: NotFoundException                   => ConnectorFailure(MATCHING_FAILED, Some(404))
    case UpstreamErrorResponse(_, 403, _, _)    => validateFailureResponseJson[Hip403Response](e, MATCHING_FAILED, 403)   
    case UpstreamErrorResponse(_, 409, _, _)    => validateFailureResponseJson[Hip409Response](e, MATCHING_FAILED, 409)
    case UpstreamErrorResponse(_, 422, _, _)    => validateFailureResponseJson[Hip409Response](e, MATCHING_FAILED, 422)
    case UpstreamErrorResponse(_, 429, _, _)    => ConnectorFailure(TOO_MANY_REQUESTS, Some(429))
    case UpstreamErrorResponse(_, 500, _, _)    => ConnectorFailure(INTERNAL_SERVER_ERROR, Some(500))
    case UpstreamErrorResponse(_, 503, _, _)    => validateFailureResponseJson[Hip503Response](e, SERVICE_UNAVAILABLE, 503)
    case UpstreamErrorResponse(_, status, _, _) => ConnectorFailure(UNEXPECTED_STATUS, Some(status))
    case _: GatewayTimeoutException             => ConnectorFailure(TIMEOUT, cause = Some(e))
    case _: BadGatewayException                 => ConnectorFailure(CONNECTION_FAILURE, cause = Some(e))
    case _                                      => ConnectorFailure(INTERNAL_SERVER_ERROR, cause = Some(e))
  }

  private def validateFailureResponseJson[A](t: Throwable, reason: FailureReason, respStatus: Int)(
    implicit reads: Reads[A]) = {

    val internalServerFailure = (t: Throwable) => ConnectorFailure(INTERNAL_SERVER_ERROR, cause = Some(t))

    val responseBodyRegX = """.*Response body.*'(\{.*})'""".r
    t.getMessage match {
      case responseBodyRegX(jsonBody) =>
        Json.parse(jsonBody).validate[A](reads) match {
          case JsSuccess(data,_) =>
            ConnectorFailure(reason, Some(respStatus))
          case JsError(errors)   => ConnectorFailure.invalidResponse(respStatus, errors)
        }
      case _  => internalServerFailure(t)
    }
  }

  private def toResidencyStatusFailure(failure: ConnectorFailure): ResidencyStatusFailure = {
    val noStatus = "Cannot provide a residency status for this pension scheme member."
    val internalError = "Internal server error."

    // if DES sent its own failure body pass it through unchanged, otherwise map our reason to a code
    failure.upstreamFailure.getOrElse {
      failure.reason match {
        case MATCHING_FAILED => ResidencyStatusFailure(error_MatchingFailed, noStatus)
        case DECEASED => ResidencyStatusFailure(error_Deceased, noStatus)
        case TOO_MANY_REQUESTS => ResidencyStatusFailure(error_TooManyRequests, "Too Many Requests.")
        case SERVICE_UNAVAILABLE => ResidencyStatusFailure(error_ServiceUnavailable, "Service unavailable")
        case BAD_REQUEST | TIMEOUT | MISSING_NEXT_YEAR_STATUS => ResidencyStatusFailure(error_DoNotReProcess, internalError)
        case _ => ResidencyStatusFailure(error_InternalServerError, internalError)
      }
    }
  }

  private def recordRequestAndTransformResult(
    result: Either[ConnectorFailure, (ResidencyStatus, Int)],
    requestData: DesRequestData,
    uri: String,
    requestJson: String
  )(using
    hc: HeaderCarrier
  ): Either[ResidencyStatusFailure, ResidencyStatus] =
    result match {
      case Right((residencyStatus, httpStatus)) =>
        auditService.audit(HIP_AUDIT_TYPE, uri, requestData.successAudit(httpStatus, requestJson))
        Right(residencyStatus)

      case Left(failure) =>
        val response = toResidencyStatusFailure(failure)

        val context = Seq(
          "corrId"       -> requestData.corrId,
          "attempt"      -> requestData.number.toString,
          "responseCode" -> response.code
        )

        val line = failureText(tag, requestData.userId, failure, context = context)

        failure.reason match {
          case MATCHING_FAILED | DECEASED                                     => logger.info(line)
          case TOO_MANY_REQUESTS | SERVICE_UNAVAILABLE | HIP_FAILURE_RESPONSE => logger.warn(line)
          case _                                                              => logger.error(line)
        }

        auditService.audit(HIP_AUDIT_TYPE, uri, requestData.failureAudit(failure, response.code, requestJson))
        Left(response)
    }
  private def convertResidencyStatus(residencyStatus: String): String =
    residencyStatus.replace(uk, otherUk).replace(scot, scotRes).replace(welsh, welshRes)
}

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

package uk.gov.hmrc.rasapi.services

import uk.gov.hmrc.rasapi.models.{ConnectorFailure, NINO}

object IpAuditData {

  private def baseMap(
    userId: String,
    nino: NINO,
    corrId: String,
    requestId: Option[String],
    attempt: Int,
    isBulkRequest: Boolean,
    outcome: String,
    requestJson: String,
    ipName: String
  ): Map[String, String] =
    Map(
      "downstreamService" -> ipName,
      "userIdentifier"    -> userId,
      "nino"              -> nino,
      "correlationId"     -> corrId,
      "attempt"           -> attempt.toString,
      "requestSource"     -> (if (isBulkRequest) "FE_BULK" else "API"),
      "outcome"           -> outcome,
      "requestJson"       -> requestJson
    ) ++ requestId.map("requestId" -> _)

  def success(
    userId: String,
    nino: NINO,
    corrId: String,
    requestId: Option[String],
    attempt: Int,
    isBulkRequest: Boolean,
    ipName: String,
    httpStatus: Int,
    requestJson: String
  ): Map[String, String] =
    baseMap(userId, nino, corrId, requestId, attempt, isBulkRequest, "SUCCESS", requestJson, ipName) +
      ("httpStatus" -> httpStatus.toString)

  def failure(
    userId: String,
    nino: NINO,
    corrId: String,
    requestId: Option[String],
    attempt: Int,
    isBulkRequest: Boolean,
    ipName: String,
    failure: ConnectorFailure,
    responseCode: String, // the code returned to the caller for this attempt, e.g. DO_NOT_RE_PROCESS
    requestJson: String
  ): Map[String, String] = {
    val status      = failure.status.map(s => "httpStatus" -> s.toString)
    val parseErrors = failure.parseErrors.map(e => "parseErrors" -> e)
    val cause       = failure.cause.map(c => "cause" -> c.getClass.getSimpleName)
    val errorDetail = failure.cause.flatMap(c => Option(c.getMessage)).map("errorDetail" -> _)

    baseMap(userId, nino, corrId, requestId, attempt, isBulkRequest, "FAILURE", requestJson, ipName) ++
      Map("reason" -> failure.reason.toString, "responseCode" -> responseCode) ++
      status ++ parseErrors ++ cause ++ errorDetail
  }

}

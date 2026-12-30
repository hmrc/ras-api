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

package uk.gov.hmrc.rasapi.models

import uk.gov.hmrc.rasapi.services.IpAuditData

case class IpRequestData(
  userId: String,
  nino: NINO,
  corrId: String,
  requestId: Option[String],
  number: Int,
  isBulkRequest: Boolean,
  ipName: String
) {

  def successAudit(httpStatus: Int, requestJson: String): Map[String, String] =
    IpAuditData.success(userId, nino, corrId, requestId, number, isBulkRequest, ipName, httpStatus, requestJson)

  def failureAudit(failure: ConnectorFailure, responseCode: String, requestJson: String): Map[String, String] =
    IpAuditData.failure(
      userId,
      nino,
      corrId,
      requestId,
      number,
      isBulkRequest,
      ipName,
      failure,
      responseCode,
      requestJson
    )

}

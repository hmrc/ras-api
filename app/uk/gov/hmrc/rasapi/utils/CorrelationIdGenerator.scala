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

package uk.gov.hmrc.rasapi.utils

import uk.gov.hmrc.http.HeaderCarrier

import java.util.UUID.randomUUID
import javax.inject.Inject

class CorrelationIdGenerator @Inject() () {

  // Header used by RAS-Frontend to pass the correlation ID
  val correlationIdHeader: String = "CorrelationId"

  // The expected shape of a correlation ID: a standard 8-4-4-4-12 hex UUID (the shape DES requires downstream)
  private val UuidRegex = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$".r

  // Generates a new UUID
  def generateNewUUID: String = randomUUID.toString

  // Gets the correlation ID from the incoming request headers
  private def incomingCorrelationId(using hc: HeaderCarrier): Option[String] =
    hc.otherHeaders.collectFirst { case (name, value) if name.equalsIgnoreCase(correlationIdHeader) => value }

  // Reuses the ras-frontend correlation ID if it is a valid UUID; otherwise, generates a new one.
  def correlationId(using hc: HeaderCarrier): String =
    incomingCorrelationId.filter(isValid).getOrElse(generateNewUUID)

  private def isValid(id: String): Boolean = UuidRegex.matches(id)

}
